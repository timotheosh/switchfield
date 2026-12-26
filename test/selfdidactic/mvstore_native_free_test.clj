(ns selfdidactic.mvstore-native-free-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [selfdidactic.git-test :as gt]
            [selfdidactic.native-free-classpath :as native-free]
            [selfdidactic.state :as state])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent TimeUnit]))

(deftest cli-mvstore-resumes-without-application-native-libraries
  (let [scratch (.toFile (Files/createTempDirectory "switchfield-mvstore-cli-"
                                                    (make-array FileAttribute 0)))
        root (gt/make-repo)
        dir (io/file root ".switchfield/main")
        config (io/file scratch "mvstore.toml")
        spec (io/file scratch "spec.md")
        ready (io/file scratch "ready")
        classpath (native-free/without-natives! scratch (System/getProperty "java.class.path"))
        java (str (io/file (System/getProperty "java.home") "bin/java"))
        invoke! (fn [n]
                  (let [log (io/file scratch (str n "-native.log"))
                        output (io/file scratch (str n "-cli.log"))
                        argv [java "--add-opens=java.base/java.nio=ALL-UNNAMED"
                              "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
                              (str "-Dorg.bytedeco.javacpp.cachedir=" scratch "/cache-" n)
                              (str "-Djava.library.path=" scratch "/empty-lib")
                              (str "-Xlog:library=debug:file=" log)
                              "-cp" classpath "clojure.main" "-m" "selfdidactic.switchfield"
                              "--config" (str config) "--pipeline" "dev" "--no-worktree" "--no-progress"]
                        builder (-> (ProcessBuilder. ^java.util.List argv)
                                    (.directory (io/file root))
                                    (.redirectErrorStream true)
                                    (.redirectOutput output))
                        _ (doseq [key ["LD_LIBRARY_PATH" "LD_PRELOAD" "JAVA_TOOL_OPTIONS"
                                      "_JAVA_OPTIONS" "JDK_JAVA_OPTIONS"]]
                            (.remove (.environment builder) key))
                        process (.start builder)]
                    (try
                      (is (.waitFor process 120 TimeUnit/SECONDS) "CLI finishes")
                      (when (.isAlive process) (.destroyForcibly process) (.waitFor process))
                      (let [libraries (keep #(second (re-find #"Loaded library (.*?), handle" %))
                                            (str/split-lines (slurp log)))]
                        (is (seq libraries) "library-load audit is enabled")
                        (is (every? #(or (= "libjsvml.so" %)
                                        (str/starts-with? % (str (System/getProperty "java.home") "/")))
                                    libraries)
                            (pr-str libraries)))
                      {:exit (.exitValue process) :output (slurp output)}
                      (finally
                        (when (.isAlive process) (.destroyForcibly process) (.waitFor process))))))]
    (.mkdirs (io/file scratch "empty-lib"))
    (spit spec "SPEC")
    (spit config (str "spec = " (pr-str (str spec)) "\n[storage]\nbackend = \"mvstore\"\n"))
    (.delete (io/file dir "lock"))
    (gt/put! root ".switchfield/main/pipeline.edn"
             (pr-str {:pipelines {:dev {:steps [{:command {:args ["true"]}}
                                                {:command {:args ["test" "-e" (str ready)]}}]}}}))
    (let [first-run (invoke! 1)
          store (state/local-store "mvstore" (str dir))
          saved (state/unfinished-run store)]
      (is (= 3 (:exit first-run)) (:output first-run))
      (is (= [0] (mapv :group (:stages saved))))
      (spit ready "ready")
      (let [resumed (invoke! 2)
            runs (state/runs store)
            headers (->> (.listFiles (io/file dir "runs"))
                         (mapcat #(str/split-lines (slurp %)))
                         (map edn/read-string)
                         (filter #(= :header (:entry %))))]
        (is (= 0 (:exit resumed)) (:output resumed))
        (is (= 1 (count runs)))
        (is (= (:run-id saved) (:run-id (first runs))))
        (is (= :success (:status (first runs))))
        (is (= [0 1] (mapv :group (:stages (first runs)))))
        (is (= [0] (:skipped-stages (last headers))))
        (is (.isFile (io/file dir "db/state.mv.db")))))))
