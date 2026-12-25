(ns selfdidactic.ui.runs-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.runner :as runner]
            [selfdidactic.ui.runs :as runs]))

(defn- tmp [] (str (java.nio.file.Files/createTempDirectory
                    "runs" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- state [lock-text]
  (let [d (tmp)]
    (when lock-text (spit (io/file d "lock") lock-text))
    (:state (runs/lock-state d))))

(def me (.pid (java.lang.ProcessHandle/current)))

(deftest lock-states
  (is (= :none (state nil)))
  (is (= :running (state (pr-str {:pid me :host (runner/hostname) :since "x"}))))
  (is (= :stale (state (pr-str {:pid 2147483646 :host (runner/hostname) :since "x"}))))
  (is (= :running (state (pr-str {:pid 2147483646 :host "elsewhere" :since "x"}))))
  (is (= :running (state "{not edn"))))

(deftest latest-record-drops-truncated-tail
  (let [d (tmp)]
    (is (nil? (runs/latest-record d)))
    (.mkdirs (io/file d "runs"))
    (spit (io/file d "runs" "20260101-a.edn") "{:entry :header}\n")
    (spit (io/file d "runs" "20260102-b.edn") "{:entry :header}\n{:entry :attempt :step 0}\n{:entry :atte")
    (let [r (runs/latest-record d)]
      (is (= "20260102-b.edn" (.getName (io/file (:file r)))))
      (is (= [:header :attempt] (map :entry (:entries r)))))))

(deftest read-log-stays-under-logs
  (let [d (tmp)]
    (.mkdirs (io/file d "logs" "r"))
    (spit (io/file d "logs" "r" "step-0.log") "hello")
    (spit (io/file d "secret") "no")
    (is (= "hello" (runs/read-log d "r/step-0.log")))
    (is (= "hello" (runs/read-log d (str d "/logs/r/step-0.log"))))
    (doseq [bad ["" "../../x" "../secret" (str d "/secret")]]
      (is (= :forbidden (:kind (try (runs/read-log d bad) (catch Exception e (ex-data e)))))))))

(deftest start-run-builds-argv
  (let [d (tmp) root (tmp)
        stub (io/file d "stub.sh")
        _ (spit stub "#!/bin/sh\nfor a in \"$@\"; do echo \"$a\"; done > args.txt\n")
        _ (.setExecutable stub true)
        cwd (System/getProperty "user.dir")
        {:keys [pid argv process log]} (runs/start-run! {:root root :dir d :java (str stub)
                                                         :args ["--headless" "--port" "8080" "--config" "c.edn"]
                                                         :pipeline :dev :restart? true :worktree? false})]
    (is (pos? pid))
    (is (= ["sh" "-c" "trap '' INT HUP; exec \"$@\"" "sh" (str stub) "-cp"] (take 6 argv)))
    (is (= ["--add-opens=java.base/java.nio=ALL-UNNAMED" "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
            "clojure.main" "-m" "selfdidactic.switchfield" "--config" (str (io/file cwd "c.edn"))
            "--pipeline" "dev" "--restart" "--no-worktree" "--no-progress"]
           (drop 7 argv)))
    (is (instance? Process process))
    (is (= (str (io/file d "logs" "ui-run.log")) log))
    (testing "child runs in root, with the stub (not sh) as the program"
      (loop [n 0] (when (and (< n 50) (not (.exists (io/file root "args.txt")))) (Thread/sleep 100) (recur (inc n))))
      (Thread/sleep 200)
      (is (= "-cp" (first (str/split-lines (slurp (io/file root "args.txt")))))))
    (is (.exists (io/file d "logs" "ui-run.log")))))

(deftest child-args-allowlist
  (is (= ["--config" "/abs/c.edn" "--spec" "/srv/s.md" "--spec" "/srv/t.md" "--allow-dirty"
          "--config" "/srv/rel/c.toml"]
         (runs/child-args ["--headless" "--port" "8080" "--port=9" "-c" "/abs/c.edn" "--spec=s.md"
                           "-s" "t.md" "--allow-dirty" "--no-progress" "--restart" "--force-unlock"
                           "--pipeline" "x" "--validate" "--config=rel/c.toml"]
                          "/srv"))))

(deftest packaged-classpath-survives-changing-projects
  (let [cwd (tmp)
        absolute (str (io/file (tmp) "other.jar"))
        separator java.io.File/pathSeparator]
    (is (= (str/join separator [(str (io/file cwd "switchfield.jar")) absolute cwd])
           (runs/absolute-classpath (str/join separator ["switchfield.jar" absolute ""]) cwd)))))

(deftest windows-start-run-does-not-require-a-unix-shell
  ;; Simulate Windows command construction with an executable test stub on Unix.
  (let [d (tmp) root (tmp)
        stub (io/file d "stub.sh")]
    (spit stub "#!/bin/sh\ncat >/dev/null\nprintf '%s\\n' \"$@\"\n")
    (.setExecutable stub true)
    (let [{:keys [argv process log]}
          (with-redefs-fn {#'runs/windows? (constantly true)}
            #(runs/start-run! {:root root :dir d :java (str stub) :pipeline :dev}))]
      (is (= [(str stub) "-cp"] (take 2 argv)))
      (is (.waitFor process 5 java.util.concurrent.TimeUnit/SECONDS))
      (when (.isAlive process) (.destroyForcibly process))
      (is (= "-cp" (first (str/split-lines (slurp log))))))))

(deftest each-run-starts-a-fresh-log
  (let [d (tmp) root (tmp)
        stub (io/file d "stub.sh")
        log (io/file d "logs" "ui-run.log")]
    (spit stub "#!/bin/sh\necho new\n")
    (.setExecutable stub true)
    (io/make-parents log)
    (spit log "stale error from an earlier run\n")
    (.waitFor ^Process (:process (runs/start-run! {:root root :dir d :java (str stub) :pipeline :dev})))
    (is (= "new\n" (slurp log)))))

(deftest read-chunk-returns-whole-lines
  (let [d (tmp) f (io/file d "logs" "a.out")
        put (fn [^String s] (io/make-parents f) (spit f s :encoding "UTF-8"))]
    (put "a\nb")
    (is (= {:text "a\n" :offset 2} (runs/read-chunk d "a.out" 0 false)))
    (is (= {:text "a\nb" :offset 3} (runs/read-chunk d "a.out" 0 true)))
    (is (= {:text "" :offset 9} (runs/read-chunk d "a.out" 9 true)))
    (with-open [o (io/output-stream f)] (.write o (byte-array [97 10 -61])))
    (is (= {:text "a\n" :offset 2} (runs/read-chunk d (str f) 0 false)) "half a character stays unread")
    (put (str "x" (apply str (repeat 150000 "\u00e9"))))
    (let [{:keys [text offset]} (runs/read-chunk d "a.out" 0 false)]
      (is (= 262143 offset) "cut at a character boundary")
      (is (not (str/includes? text "\ufffd"))))
    (with-open [o (io/output-stream f)] (.write o (byte-array 300000 (byte -128))))
    (is (= 262144 (:offset (runs/read-chunk d "a.out" 0 false))) "no boundary at all still advances")
    (spit (io/file d "secret") "no")
    (is (= :forbidden (:kind (try (runs/read-chunk d "../secret" 0 true) (catch Exception e (ex-data e))))))))
