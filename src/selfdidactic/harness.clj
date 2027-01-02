(ns selfdidactic.harness
  "Run a harness command as a subprocess and classify the outcome."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]
           [java.lang ProcessBuilder$Redirect]
           [java.util.concurrent TimeUnit]))

(defn classify
  "Calculate the process outcome of a finished run. A killed process (signal
  exit) is :crashed like any other non-zero exit; the exit code is kept. A
  crash also gets a :reason: the harness's name for its exit code in
  `reasons` ({exit-code reason}), or :unknown."
  ([result] (classify result {}))
  ([{:keys [exit out err timed-out?]} reasons]
   (let [process (cond timed-out?   :timeout
                       (zero? exit) :ok
                       :else        :crashed)]
     (cond-> {:process process :exit-code exit :out out :err err}
       (= :crashed process) (assoc :reason (get reasons exit :unknown))))))

(defn launch-failure
  "Calculate the outcome of a command that could not be started."
  [exception]
  {:process :harness-error :exit-code nil :out "" :err (.getMessage exception)})

(defn expand-home
  "Calculate the command with a leading ~/ replaced by home."
  [command home]
  (if (.startsWith (str command) "~/")
    (str home (subs command 1))
    command))

(defn- windows? []
  (str/starts-with? (System/getProperty "os.name") "Windows"))

(defn- path-command? [windows command]
  (or (str/includes? command "/")
      (and windows (or (str/includes? command "\\")
                       (boolean (re-find #"^[A-Za-z]:" command))))))

(defn- path-directories []
  (.split (str (System/getenv "PATH")) File/pathSeparator))

(defn- command-names [windows command]
  (if (and windows (not (str/includes? (last (str/split command #"[\\/]" -1)) ".")))
    [(str command ".exe") command]
    [command]))

(defn- command-file
  "Find an executable by explicit path or PATH, including native Windows
  executables whose .exe suffix was omitted."
  [root command]
  (let [command (expand-home command (System/getProperty "user.home"))
        windows (windows?)]
    (when (seq command)
      (let [names (command-names windows command)
            candidates (if (path-command? windows command)
                         (for [n names :let [f (io/file n)]]
                           (if (.isAbsolute f) f (io/file root n)))
                         (for [dir (path-directories) n names]
                           (io/file dir n)))]
        (some (fn [^File f] (when (and (.isFile f) (.canExecute f)) f)) candidates)))))

(defn command-found?
  "Can this command be started: an executable file when it names a path
  (relative to root), else an executable of that name on the PATH."
  [root command]
  (boolean (command-file root command)))

(defonce ^:private withheld-env (atom #{}))

(defn withhold-env!
  "Name the variable (the configured `password_env`) that harness-started
  commands must not inherit; nil clears it. This only prevents accidental
  inheritance, it is not isolation. Trusted Switchfield children are started
  elsewhere (ui.runs) and keep the variable."
  [var-name]
  (reset! withheld-env (if (seq var-name) #{var-name} #{})))

(defn- builder ^ProcessBuilder [argv dir env in out err merge-err?]
  (let [argv (if-let [^File f (when (windows?) (command-file dir (first argv)))]
               (assoc (vec argv) 0 (.getAbsolutePath f))
               (vec argv))
        pb (ProcessBuilder. ^java.util.List argv)]
    (.directory pb (File. ^String dir))
    ;; ProcessBuilder changes the child's directory but leaves the inherited
    ;; PWD pointing at the JVM's. Node-based tools (opencode) trust PWD, so an
    ;; agent started in a worktree would work in the main checkout.
    (.put (.environment pb) "PWD" (.getAbsolutePath (File. ^String dir)))
    (doseq [[k v] env] (.put (.environment pb) k v))
    (doseq [k @withheld-env] (.remove (.environment pb) k))
    (.redirectInput pb (if in (ProcessBuilder$Redirect/from in) ProcessBuilder$Redirect/INHERIT))
    (.redirectOutput pb (ProcessBuilder$Redirect/to out))
    (if merge-err?
      (.redirectErrorStream pb true)
      (.redirectError pb (ProcessBuilder$Redirect/to err)))
    pb))

(defn- kill-tree!
  "Kill the descendants first (they would be orphaned, and keep writing, once
  their parent dies), then the process; return only once all are dead."
  [^Process process]
  (let [handles (-> process .descendants .iterator iterator-seq vec)]
    (doseq [h handles] (.destroyForcibly ^java.lang.ProcessHandle h))
    (.destroyForcibly process)
    (.waitFor process)
    (doseq [h handles] (.get (.onExit ^java.lang.ProcessHandle h)))))

(defn- await-exit!
  "Wait for the process; kill its tree on timeout. Return timed-out?."
  [^Process process timeout-ms]
  (let [finished? (if timeout-ms
                    (.waitFor process (long timeout-ms) TimeUnit/MILLISECONDS)
                    (do (.waitFor process) true))]
    (when-not finished? (kill-tree! process))
    (not finished?)))

(defn new-stop
  "A handle that can stop the processes started with it as :stop."
  []
  {:requested (promise) :processes (atom #{})})

(defn stop-requested?
  "Has stop! been called, or is it within wait-ms?"
  ([stop] (boolean (and stop (realized? (:requested stop)))))
  ([stop wait-ms] (boolean (and stop (deref (:requested stop) wait-ms false)))))

(defn stop!
  "Kill the tree of every process running with this stop, and of any started
  with it from now on."
  [{:keys [requested processes]}]
  (when (deliver requested true)
    (run! kill-tree! @processes)))

(defn- await-stoppable!
  "await-exit! for a process that stop! can kill."
  [^Process process timeout-ms {:keys [processes] :as stop}]
  (if-not stop
    (await-exit! process timeout-ms)
    (try
      ;; Register before looking, so no process slips between the two.
      (swap! processes conj process)
      (when (stop-requested? stop) (kill-tree! process))
      (await-exit! process timeout-ms)
      (finally (swap! processes disj process)))))

(defn- run-in-files!
  "Run the builder's process with stdin from `in` (or nil), output captured in
  the files, so a chatty child can never block on a full pipe."
  [argv dir {:keys [env timeout-ms exit-reasons merge-err? stop]} ^File in ^File out ^File err]
  ;; Opened before the start and read through these streams, so output survives
  ;; the child removing or renaming the files.
  (with-open [out-stream (io/input-stream out)
              err-stream (io/input-stream err)]
    (let [process (.start (builder argv dir env in out err merge-err?))
          timed-out? (await-stoppable! process timeout-ms stop)]
      (classify {:exit (.exitValue process)
                 :out (slurp out-stream) :err (slurp err-stream)
                 :timed-out? timed-out?}
                exit-reasons))))

(defn- temp-file ^File [kind]
  (File/createTempFile (str "switchfield-" kind "-") ".txt"))

(defn- output-files
  "Where the child's output goes: the named files, to be kept, or temp files to
  delete. Naming files is only logging, so failing to create them does not stop
  the run."
  [{:keys [out-file err-file]}]
  (let [temps (fn [] (let [out (temp-file "out")
                           err (temp-file "err")]
                       {:out out :err err :temps [out err]}))]
    (if-not (and out-file err-file)
      (temps)
      (try
        (doseq [f [out-file err-file]]
          (io/make-parents f)
          (spit f ""))
        {:out (io/file out-file) :err (io/file err-file)}
        (catch java.io.IOException e
          (assoc (temps) :log-failed (.getMessage e)))))))

(defn start
  "Run argv in dir and return its classified result. Options: :stdin text for
  the child, :env extra environment, :timeout-ms (none when nil),
  :exit-reasons {exit-code reason} naming a crash, :merge-err? to interleave
  stderr into stdout (as 2>&1), :out-file and :err-file paths to keep the
  output in (used only as a pair; one alone is ignored), :stop a new-stop that
  can kill the process. A command that cannot be started is a :harness-error result; files
  that cannot be created are a :log-failed message on an otherwise normal one."
  ([argv dir] (start argv dir {}))
  ([argv dir {:keys [stdin] :as options}]
   (when (nil? dir)
     (throw (ex-info "start requires a working directory" {:dir dir})))
   (let [{:keys [out err temps log-failed]} (output-files options)
         in (when stdin (doto (temp-file "in")
                          (spit stdin)))]
     (try
       (cond-> (try
                 (run-in-files! argv dir options in out err)
                 (catch java.io.IOException e (launch-failure e)))
         log-failed (assoc :log-failed log-failed))
       (finally
         (doseq [f (conj (vec temps) in) :when f] (.delete ^File f)))))))
