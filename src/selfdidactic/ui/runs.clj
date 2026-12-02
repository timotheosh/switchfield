(ns selfdidactic.ui.runs
  "Reads the runner's on-disk run record and lock, and starts runs. Never
  changes runner behavior."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [selfdidactic.pipeline :as pipeline]
            [selfdidactic.runner :as runner]))

(defn lock-state
  "{:state :none|:running|:stale :lock map}. An unreadable lock is :running."
  [dir]
  (let [f (io/file dir "lock")]
    (if-not (.exists f)
      {:state :none}
      (let [lock (try (edn/read-string (slurp f)) (catch Exception _ ::unreadable))]
        (if (not (map? lock))
          {:state :running}
          (let [p (pipeline/lock-problem
                   lock (runner/hostname) (boolean (and (:pid lock) (runner/pid-alive? (:pid lock)))))]
            {:state (if (= :stale-lock (:problem p)) :stale :running) :lock lock}))))))

(defn latest-record
  "{:file f :entries [...]} for the newest file in <dir>/runs, or nil. Lines
  that do not parse (a truncated tail) are dropped."
  [dir]
  (when-let [f (last (sort-by #(.getName ^java.io.File %)
                              (filter #(str/ends-with? (.getName ^java.io.File %) ".edn")
                                      (.listFiles (io/file dir "runs")))))]
    {:file (str f)
     :entries (vec (keep #(try (edn/read-string %) (catch Exception _ nil))
                         (str/split-lines (slurp f))))}))

(defn- strip-ui [args]
  (loop [[a & more :as args] args out []]
    (cond (empty? args) out
          (= a "--ui-port") (recur (rest more) out)
          (= a "--ui") (recur more out)
          :else (recur more (conj out a)))))

(defn start-run!
  "Launch a detached child running the pipeline; {:pid long :argv [...]}.
  :java replaces the java binary (tests pass a stub); it is still launched."
  [{:keys [root dir args pipeline restart? worktree? java]}]
  (let [argv (vec (concat
                   [(or java (-> (java.lang.ProcessHandle/current) .info .command (.orElse "java")))
                    "-cp" (System/getProperty "java.class.path")
                    "--add-opens=java.base/java.nio=ALL-UNNAMED"
                    "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
                    "clojure.main" "-m" "selfdidactic.switchfield"]
                   (strip-ui args)
                   ["--pipeline" (name pipeline)]
                   (when restart? ["--restart"])
                   (case worktree? true ["--worktree"] false ["--no-worktree"] nil)
                   ["--headless"]))
        log  (io/file dir "ui-run.log")]
    (io/make-parents log)
    (let [p (-> (ProcessBuilder. ^java.util.List argv)
                (.directory (io/file root))
                (.redirectErrorStream true)
                (.redirectInput (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null")))
                (.redirectOutput (java.lang.ProcessBuilder$Redirect/appendTo log))
                .start)]
      {:pid (.pid p) :argv argv})))

(defn read-log
  "Contents of a step log; throws {:kind :forbidden} outside <dir>/logs."
  [dir rel]
  (let [base (.getCanonicalFile (io/file dir "logs"))
        f    (.getCanonicalFile (let [r (io/file rel)] (if (.isAbsolute r) r (io/file base rel))))]
    (if (and (seq rel) (loop [p f] (cond (nil? p) false (= p base) true :else (recur (.getParentFile p)))))
      (slurp f)
      (throw (ex-info "log outside logs dir" {:kind :forbidden :path rel})))))
