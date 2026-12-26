(ns selfdidactic.ui.runs
  "Reads the runner's on-disk run record and lock, starts runs and asks them to
  stop."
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

(defn request-stop!
  "Ask the branch's run to stop; false when none is running."
  [dir]
  (if (= :running (:state (lock-state dir)))
    (let [f (runner/stop-file dir)]
      (io/make-parents f)
      (spit f "")
      true)
    false))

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

(defn spec-supplied?
  "True when the server's own args already name a spec or a config file."
  [args]
  (boolean (some #{"--spec" "--config"} (child-args args "."))))

(defn spec-title
  "The first non-blank line of a spec, without heading marks, at most 80 characters."
  [text]
  (let [line  (->> (str/split-lines text) (map str/trim) (remove str/blank?) first)
        title (str/replace (or line "") #"^[#*\s]+" "")]
    (if (str/blank? title) "(untitled)" (subs title 0 (min 80 (count title))))))

(defn spec-file-name
  "A new spec's immutable file name: <yyyyMMdd-HHmmssSSS>-<slug of its title>.md."
  [text ^java.time.LocalDateTime now]
  (let [slug (-> (spec-title text) str/lower-case (str/replace #"[^a-z0-9]+" "-")
                 (str/replace #"^-+|-+$" ""))]
    (str (.format now (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmssSSS"))
         "-" (subs slug 0 (min 40 (count slug))) ".md")))

(defn specs-dir [root] (io/file root ".switchfield" "specs"))

(defn spec-file
  "The saved spec named id, or nil when id is not a plain file name of an existing spec."
  [root id]
  (when (and (string? id) (re-matches #"[A-Za-z0-9._-]+\.md" id))
    (let [f (io/file (specs-dir root) id)] (when (.isFile f) f))))

(defn list-specs
  "Saved specs, newest first: [{:id :title :modified ms}]."
  [root]
  (->> (.listFiles (specs-dir root))
       (filter #(and (.isFile ^java.io.File %) (str/ends-with? (.getName ^java.io.File %) ".md")))
       (sort-by #(.getName ^java.io.File %) #(compare %2 %1))
       (mapv (fn [^java.io.File f] {:id (.getName f) :title (spec-title (slurp f)) :modified (.lastModified f)}))))

(defn save-spec!
  "Write text as a new immutable spec; the file."
  [root text]
  (let [f (io/file (specs-dir root) (spec-file-name text (java.time.LocalDateTime/now)))]
    (io/make-parents f)
    (spit f text)
    f))

(defn- windows? []
  (str/starts-with? (System/getProperty "os.name") "Windows"))

(defn absolute-classpath
  "Resolve classpath entries against the launching JVM's directory before the
  child switches to another project."
  [classpath cwd]
  (let [separator java.io.File/pathSeparator]
    (->> (str/split classpath (re-pattern (java.util.regex.Pattern/quote separator)) -1)
         (map (fn [entry]
                (let [f (io/file entry)]
                  (str (if (.isAbsolute f) f (io/file cwd entry))))))
         (str/join separator))))

(defn start-run!
  "Launch a detached child running the pipeline; {:pid long :argv [...] :process
  Process :log path}. On Unix the child ignores SIGINT/SIGHUP (sh traps them, java keeps
  them ignored), so stopping the server from its terminal leaves it running.
  On Windows launch Java directly, without relying on a Unix shell.
  Its output goes to <dir>/logs/ui-run.log, which each run starts afresh
  (the run record keeps the history). :java replaces the java binary
  (tests pass a stub); it is still launched."
  [{:keys [root dir args pipeline restart? worktree? java]}]
  (let [windows (windows?)
        argv (vec (concat
                   (when-not windows ["sh" "-c" "trap '' INT HUP; exec \"$@\"" "sh"])
                   [(or java (-> (java.lang.ProcessHandle/current) .info .command (.orElse "java")))
                    "-cp" (absolute-classpath (System/getProperty "java.class.path")
                                             (System/getProperty "user.dir"))
                    "--add-opens=java.base/java.nio=ALL-UNNAMED"
                    "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
                    "clojure.main" "-m" "selfdidactic.switchfield"]
                   (child-args args (System/getProperty "user.dir"))
                   ["--pipeline" (name pipeline)]
                   (when restart? ["--restart"])
                   (case worktree? true ["--worktree"] false ["--no-worktree"] nil)
                   ["--no-progress"]))
        log  (io/file dir "logs" "ui-run.log")]
    (io/make-parents log)
    (let [builder (-> (ProcessBuilder. ^java.util.List argv)
                (.directory (io/file root))
                (.redirectErrorStream true)
                (.redirectOutput (java.lang.ProcessBuilder$Redirect/to log)))
          _ (when-not windows
              (.redirectInput builder (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null"))))
          p (.start builder)]
      (when windows (.close (.getOutputStream p)))
      {:pid (.pid p) :argv argv :process p :log (str log)})))

(defn- log-file
  "The file rel names; throws {:kind :forbidden} outside <dir>/logs."
  [dir rel]
  (let [base (.getCanonicalFile (io/file dir "logs"))
        f    (.getCanonicalFile (let [r (io/file rel)] (if (.isAbsolute r) r (io/file base rel))))]
    (if (and (seq rel) (loop [p f] (cond (nil? p) false (= p base) true :else (recur (.getParentFile p)))))
      f
      (throw (ex-info "log outside logs dir" {:kind :forbidden :path rel})))))

(defn read-log
  "Contents of a step log; throws {:kind :forbidden} outside <dir>/logs."
  [dir rel]
  (slurp (log-file dir rel)))

(def ^:private chunk-limit 262144)

(defn- chunk-length
  "How many of the bytes to consume: whole lines, or everything when at-end?. A
  line longer than the limit is cut before a partial UTF-8 character."
  [^bytes bs at-end?]
  (let [n (alength bs)]
    (if at-end?
      n
      (or (some #(when (= 10 (aget bs %)) (inc %)) (range (dec n) -1 -1))
          (if (< n chunk-limit)
            0
            (or (some #(when (not= 0x80 (bit-and 0xC0 (aget bs %))) %) (range (dec n) 0 -1))
                n))))))

(defn read-chunk
  "{:text s :offset n}: the whole lines of a step log from byte offset, at most
  chunk-limit bytes; with done? the unterminated tail too. Same containment as
  read-log."
  [dir path offset done?]
  (with-open [f (java.io.RandomAccessFile. ^java.io.File (log-file dir path) "r")]
    (let [left (max 0 (- (.length f) offset))
          bs   (byte-array (min left chunk-limit))
          _    (.seek f offset)
          _    (.readFully f bs)
          n    (chunk-length bs (and done? (<= left chunk-limit)))]
      {:text (String. bs 0 (int n) "UTF-8") :offset (+ offset n)})))
