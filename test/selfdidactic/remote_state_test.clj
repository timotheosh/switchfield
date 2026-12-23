(ns selfdidactic.remote-state-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datalevin.core :as d]
            [selfdidactic.git-test :as gt]
            [selfdidactic.native-free-classpath :as native-free]
            [selfdidactic.runner :as runner]
            [selfdidactic.state :as state])
  (:import [java.net InetAddress ServerSocket]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *uri* nil)

(defn- temp-dir []
  (str (Files/createTempDirectory "switchfield-remote-" (make-array FileAttribute 0))))

(defn- with-server [f]
  (let [root (temp-dir)
        port (with-open [socket (ServerSocket. 0 1 (InetAddress/getByName "127.0.0.1"))]
               (.getLocalPort socket))
        create (requiring-resolve 'datalevin.server/create)
        start (requiring-resolve 'datalevin.server/start)
        stop (requiring-resolve 'datalevin.server/stop)
        server (create {:host "127.0.0.1" :port port :root root :verbose false
                        :worker-threads 2 :transaction-threads 2
                        :background-threads 2 :migration-threads 1})]
    (try
      (start server)
      (binding [*uri* (str "dtlv://datalevin:datalevin@127.0.0.1:" port "/switchfield")]
        (f))
      (finally
        (stop server)
        (doseq [file (reverse (file-seq (io/file root)))] (.delete file))))))

(use-fixtures :once with-server)

(defn- remote [] {:uri *uri* :scope (str (random-uuid))})

(defn- begin! [store]
  (state/begin-run! store {:run-id "remote-run" :generation 0
                           :worktree? false :baseline-tree "tree-0"}))

(deftest remote-history-is-scoped-and-does-not-depend-on-local-db-directories
  (let [a (remote) b (remote)]
    (is (= [] (state/runs a)))
    (is (nil? (state/unfinished-run a)))
    (let [eid (begin! a)]
      (is (= "remote-run" (:run-id (state/unfinished-run a))))
      (begin! b)
      (state/finish-run! b (:eid (state/unfinished-run b)) :success)
      (is (= eid (:eid (state/unfinished-run a))))
      (is (= 1 (count (state/runs a))))
      (is (= 1 (count (state/runs b))))
      (state/finish-run! a eid :success)
      (is (nil? (state/unfinished-run a)))
      (is (= [:success] (mapv :status (state/runs a)))))))

(deftest remote-stage-and-cursor-remain-one-transaction
  (let [store (remote) eid (begin! store)
        stage {:group 0 :fingerprint "fingerprint" :entering {:g 0} :after-tree "tree-1"}]
    (state/record-stage! store eid stage {:g 1})
    (is (= [stage] (:stages (state/unfinished-run store))))
    (is (thrown? Exception
                 (state/record-stage! store eid (assoc stage :group "invalid") {:g 2})))
    (let [run (state/unfinished-run store)]
      (is (= [stage] (:stages run)))
      (is (= {:g 1} (:cursor run))))))

(deftest remote-feedback-survives-failure-and-is-acknowledged-on-success
  (let [store (remote) eid (begin! store)
        steps [{:agent :impl} {:agent :review :redirect {:agent :impl}}]
        review (state/open-interval! store eid 1)]
    (state/complete-interval! store eid steps
                              (assoc review :step 1 :step-status :redirect :verdict ["fix this"]))
    (let [pending (state/pending-findings store eid)
          failed (state/open-interval! store eid 0)]
      (is (= pending (:findings failed)))
      (state/complete-interval! store eid steps (assoc failed :step 0 :step-status :step-failed))
      (is (= pending (state/pending-findings store eid)))
      (let [retry (state/open-interval! store eid 0)]
        (state/complete-interval! store eid steps (assoc retry :step 0 :step-status :ok))
        (is (= [] (state/pending-findings store eid)))
        (state/restore-feedback! store eid pending)
        (is (= pending (state/pending-findings store eid)))
        (is (= [:succeeded :failed :succeeded]
               (mapv :interval/status (:intervals (state/unfinished-run store)))))))))

(deftest runner-resumes-remote-history-and-keeps-local-records
  (let [root (gt/make-repo)
        dir (str (io/file root ".switchfield" "main"))
        marker (io/file (temp-dir) "ready")
        ctx {:config {:datalevin {:uri *uri*}}
             :timetable {:pipelines {:dev {:steps [{:command {:args ["true"]}}
                                                   {:command {:args ["test" "-f" (str marker)]}}]}}}
             :pipeline-name :dev :spec {:path "s.md" :contents "SPEC"}
             :root root :branch "main" :dir dir}
        store {:uri *uri* :scope (pr-str [(runner/hostname) (.getCanonicalPath (io/file dir))])}]
    (.delete (io/file dir "lock"))
    (is (= :step-failed (:status (runner/run-pipeline! ctx))))
    (spit marker "ready")
    (let [result (runner/run-pipeline! ctx)
          runs (state/runs store)]
      (is (= :success (:status result)))
      (is (= 1 (count runs)))
      (is (= 3 (count (:intervals (first runs)))) "the completed first stage was not rerun")
      (is (.isFile (io/file (:record result))))
      (is (not (.exists (io/file dir "db")))))))

(deftest remote-errors-do-not-leak-credentials-or-fall-back
  (let [store {:uri "dtlv://runner:secret@localhost/db" :scope "scope"}
        result (with-redefs [d/get-conn (fn [& _] (throw (ex-info (:uri store) {})))]
                 (try (state/runs store) (catch Exception e e)))]
    (is (instance? clojure.lang.ExceptionInfo result))
    (is (= :remote-state-unavailable (:kind (ex-data result))))
    (is (not (str/includes? (.getMessage result) "secret")))
    (is (nil? (ex-cause result)))))

(deftest cli-remote-run-needs-no-third-party-native-libraries
  (let [scratch (temp-dir)
        root (gt/make-repo)
        dir (io/file root ".switchfield" "main")
        config (io/file scratch "remote.toml")
        spec (io/file scratch "spec.md")
        log (io/file scratch "native.log")
        output (io/file scratch "cli.log")
        _ (spit spec "SPEC")
        _ (spit config (str "spec = " (pr-str (str spec)) "\n[datalevin]\nuri = " (pr-str *uri*) "\n"))
        _ (.delete (io/file dir "lock"))
        _ (gt/put! root ".switchfield/main/pipeline.edn"
                   "{:pipelines {:dev {:steps [{:command {:args [\"true\"]}}]}}}")
        classpath (native-free/without-natives! scratch (System/getProperty "java.class.path"))
        java (str (io/file (System/getProperty "java.home") "bin" "java"))
        argv [java "--add-opens=java.base/java.nio=ALL-UNNAMED"
              "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
              (str "-Dorg.bytedeco.javacpp.cachedir=" scratch "/empty-cache")
              (str "-Djava.library.path=" scratch "/empty-lib")
              (str "-Xlog:library=debug:file=" log)
              "-cp" classpath "clojure.main" "-m" "selfdidactic.switchfield"
              "--config" (str config) "--pipeline" "dev" "--no-worktree" "--no-progress"]
        process (-> (ProcessBuilder. ^java.util.List argv)
                    (.directory (io/file root))
                    (.redirectErrorStream true)
                    (.redirectOutput output)
                    (.start))]
    (try
      (is (.waitFor process 90 java.util.concurrent.TimeUnit/SECONDS) "CLI finishes")
      (when (.isAlive process) (.destroyForcibly process) (.waitFor process))
      (is (= 0 (.exitValue process)) (slurp output))
      (is (not (.exists (io/file dir "db"))))
      (let [store {:uri *uri* :scope (pr-str [(runner/hostname) (.getCanonicalPath dir)])}]
        (is (= [:success] (mapv :status (state/runs store)))))
      (let [libraries (keep #(second (re-find #"Loaded library (.*?), handle" %))
                            (str/split-lines (slurp log)))]
        (is (seq libraries) "the native-load audit was enabled")
        (is (every? #(or (= "libjsvml.so" %)
                         (str/starts-with? % (System/getProperty "java.home"))) libraries)
            (pr-str libraries)))
      (finally
        (when (.isAlive process) (.destroyForcibly process) (.waitFor process))))))
