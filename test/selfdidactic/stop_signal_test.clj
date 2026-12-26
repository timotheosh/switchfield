(ns selfdidactic.stop-signal-test
  "SIGTERM and SIGINT to a real switchfield process, which a test cannot send to itself."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.git-test :as gt]
            [selfdidactic.ui.runs :as runs])
  (:import [java.lang ProcessBuilder$Redirect]
           [java.util.concurrent TimeUnit]))

(def ^:private slow-agent
  "cat >/dev/null; (sleep 3; touch src/late) & touch src/started; wait")

(defn- project [script]
  (let [root (gt/make-repo)
        put! #(gt/put! root (str ".switchfield/" %1) %2)]
    (.delete (io/file root ".switchfield/main/lock"))
    (gt/put! root "switchfield.toml" "plugin = \"fake\"\nspec = \"s.md\"\n")
    (gt/put! root "s.md" "SPEC")
    (put! "p.md" "PROMPT")
    (put! "t.edn" (pr-str {:harnesses {:fake {:command "sh"}}
                           :agents {:impl {:harness :fake :prompt :p :writes ["src/"]
                                           :model script}}
                           :prompts {:p {:path "p.md"}}
                           :pipelines {:dev {:steps [{:agent :impl}]}}}))
    root))

(defn- launch [root]
  (let [argv [(-> (java.lang.ProcessHandle/current) .info .command (.orElse "java"))
              "-cp" (runs/absolute-classpath (System/getProperty "java.class.path") (System/getProperty "user.dir"))
              "--add-opens=java.base/java.nio=ALL-UNNAMED" "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
              "clojure.main" "-m" "selfdidactic.switchfield"
              "-c" "switchfield.toml" "--pipeline" "dev" "--no-worktree" "--no-progress"]]
    (-> (ProcessBuilder. ^java.util.List argv)
        (.directory (io/file root))
        (.redirectErrorStream true)
        (.redirectOutput (ProcessBuilder$Redirect/to (io/file (str root ".log"))))
        .start)))

(defn- await-file [f ^Process p]
  (loop [n 0]
    (cond (.exists (io/file f)) true
          (or (> n 1200) (not (.isAlive p))) false
          :else (do (Thread/sleep 100) (recur (inc n))))))

(deftest a-signal-stops-the-run-cleanly
  (doseq [signal ["TERM" "INT"]]
    (testing signal
      (let [root (project slow-agent)
            p    (launch root)]
        (try
          (is (await-file (str root "/src/started") p) (slurp (str root ".log")))
          (.waitFor (.start (ProcessBuilder. ["kill" (str "-" signal) (str (.pid p))])))
          (is (.waitFor p 15 TimeUnit/SECONDS))
          (Thread/sleep 4000)
          (is (not (.exists (io/file root ".switchfield/main/lock"))))
          (is (not (.exists (io/file root "src/late"))))
          (is (not-any? #(= :attempt (:entry %))
                        (for [f (.listFiles (io/file root ".switchfield/main/runs"))
                              line (str/split-lines (slurp f))]
                          (edn/read-string line))))
          (finally (.destroyForcibly p)))))))

(defn- entries [root]
  (for [f (.listFiles (io/file root ".switchfield/main/runs"))
        line (str/split-lines (slurp f))]
    (edn/read-string line)))

(deftest an-agent-that-exits-cleanly-on-ctrl-c-is-not-recorded
  ;; the agent signals the runner, its parent, and exits 0 at once
  (let [root (project "cat >/dev/null; touch src/started; kill -INT $PPID")
        p    (launch root)]
    (try
      (is (.waitFor p 90 TimeUnit/SECONDS))
      (is (not-any? #(= :attempt (:entry %)) (entries root)))
      (finally (.destroyForcibly p)))))

(deftest a-successful-run-exits-promptly
  (let [root (project "cat >/dev/null; touch src/started")
        p    (launch root)]
    (try
      (is (await-file (str root "/src/started") p) (slurp (str root ".log")))
      (is (.waitFor p 30 TimeUnit/SECONDS) "nothing may keep the JVM alive after the run")
      (finally (.destroyForcibly p)))))
