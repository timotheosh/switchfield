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

(def ^:private forwarded
  "Flags the UI server passes on to a child run: {flag [canonical takes-value? path?]}."
  {"--config" ["--config" true] "-c" ["--config" true]
   "--spec" ["--spec" true] "-s" ["--spec" true]
   "--allow-dirty" ["--allow-dirty" false]})

(defn child-args
  "The server's own args a child run gets: --config, --spec (as --opt v or
  --opt=v; relative paths made absolute against cwd, since the child runs in
  the git root) and --allow-dirty. Everything else is dropped."
  [args cwd]
  (let [abs #(let [f (io/file %)] (str (if (.isAbsolute f) f (io/file cwd %))))]
    (loop [[a & more] args out []]
      (if-not a
        out
        (let [[flag v] (str/split a #"=" 2)
              [canon value?] (forwarded flag)]
          (cond (not canon) (recur more out)
                (not value?) (recur more (if v out (conj out canon)))
                v (recur more (conj out canon (abs v)))
                (seq more) (recur (rest more) (conj out canon (abs (first more))))
                :else (recur more out)))))))

(defn start-run!
  "Launch a detached child running the pipeline; {:pid long :argv [...] :process
  Process :log path}. The child ignores SIGINT/SIGHUP (sh traps them, java keeps
  them ignored), so stopping the server from its terminal leaves it running.
  Its output goes to <dir>/logs/ui-run.log. :java replaces the java binary
  (tests pass a stub); it is still launched."
  [{:keys [root dir args pipeline restart? worktree? java]}]
  (let [argv (vec (concat
                   ["sh" "-c" "trap '' INT HUP; exec \"$@\"" "sh"
                    (or java (-> (java.lang.ProcessHandle/current) .info .command (.orElse "java")))
                    "-cp" (System/getProperty "java.class.path")
                    "--add-opens=java.base/java.nio=ALL-UNNAMED"
                    "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
                    "clojure.main" "-m" "selfdidactic.switchfield"]
                   (child-args args (System/getProperty "user.dir"))
                   ["--pipeline" (name pipeline)]
                   (when restart? ["--restart"])
                   (case worktree? true ["--worktree"] false ["--no-worktree"] nil)
                   ["--headless"]))
        log  (io/file dir "logs" "ui-run.log")]
    (io/make-parents log)
    (let [p (-> (ProcessBuilder. ^java.util.List argv)
                (.directory (io/file root))
                (.redirectErrorStream true)
                (.redirectInput (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null")))
                (.redirectOutput (java.lang.ProcessBuilder$Redirect/appendTo log))
                .start)]
      {:pid (.pid p) :argv argv :process p :log (str log)})))

(defn read-log
  "Contents of a step log; throws {:kind :forbidden} outside <dir>/logs."
  [dir rel]
  (let [base (.getCanonicalFile (io/file dir "logs"))
        f    (.getCanonicalFile (let [r (io/file rel)] (if (.isAbsolute r) r (io/file base rel))))]
    (if (and (seq rel) (loop [p f] (cond (nil? p) false (= p base) true :else (recur (.getParentFile p)))))
      (slurp f)
      (throw (ex-info "log outside logs dir" {:kind :forbidden :path rel})))))
