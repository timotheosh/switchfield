(ns selfdidactic.ui.runs-test
  (:require [clojure.java.io :as io]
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
        {:keys [pid argv]} (runs/start-run! {:root root :dir d :java (str stub)
                                             :args ["--ui" "--ui-port" "8080" "--config" "c.edn"]
                                             :pipeline :dev :restart? true :worktree? false})]
    (is (pos? pid))
    (is (= [(str stub) "-cp"] (take 2 argv)))
    (is (= ["--add-opens=java.base/java.nio=ALL-UNNAMED" "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
            "clojure.main" "-m" "selfdidactic.switchfield" "--config" "c.edn" "--pipeline" "dev" "--restart"
            "--no-worktree" "--headless"]
           (drop 3 argv)))
    (testing "child runs in root"
      (loop [n 0] (when (and (< n 50) (not (.exists (io/file root "args.txt")))) (Thread/sleep 100) (recur (inc n))))
      (is (.exists (io/file root "args.txt"))))))
