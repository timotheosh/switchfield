(ns selfdidactic.cli
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.cli :as cli]
            [selfdidactic.config :as config]
            [selfdidactic.git :as git]
            [selfdidactic.harness :as harness]
            [selfdidactic.pipeline :as pipeline]
            [selfdidactic.progress :as progress]
            [selfdidactic.redact :as redact]
            [selfdidactic.startup :as startup]
            [selfdidactic.runner :as runner]
            [selfdidactic.timetable :as timetable]
            [selfdidactic.ui.model :as ui-model]
            [selfdidactic.ui.server :as server]
            [selfdidactic.version :as version])
  (:import [java.io IOException]))

(def program-name "switchfield")

;; switchfield's own process exit codes (0 is success). They say what happened to
;; the run, not what the agent returned: an agent's exit code appears only in
;; the failure message and the run record.
(def exit-problem
  "Nothing was run: the configuration could not be loaded, or the pipeline has
  problems (unknown references, bad :writes, a plugin that rejects a step...)."
  1)
(def exit-usage
  "The command line is invalid."
  2)
(def exit-step-failed
  "A valid step ran and its agent process crashed, timed out, or could not be
  started, and left no violations."
  3)
(def exit-violations
  "A step kept breaking its write jurisdiction, or tampering with git, until
  its retries ran out. Violations are checked before the process outcome: an
  attempt with violations is rolled back and retried even when its process
  also failed, and an exhausted retry bound ends in 4, not 3."
  4)
(def exit-review-failed
  "A step's verdict redirected the run back to an earlier step until the
  redirect's :max was spent."
  5)

(def exit-ownership-lost
  "Another runner took over this scope, or this run's lock or database
  session was lost. Its agents were stopped and nothing more was published."
  6)
(def exit-legacy-state
  "Nothing was run: legacy Datalevin or MVStore state or configuration was
  found. The operator removes or archives it; switchfield never touches it."
  7)
(def exit-stopped
  "The run was stopped on request, as the shell reports Ctrl+C."
  130)

(def cli-options
  [["-h" "--help" "Show this help"]
   ["-v" "--version" "Show program version"]
   ["-s" "--spec PATH" "Path to a Markdown or Org specification document"
    :update-fn (fnil conj [])
    :multi true]
   ["-c" "--config PATH" "path to toml config file"]
   [nil "--validate" "validate configuration and print it in edn format"]
   [nil "--pipeline NAME" "run the named pipeline from the branch's timetable"]
   [nil "--generate-agents" "with --pipeline: write the pipeline's agent profile files to the current directory, without running"]
   [nil "--existing MODE" "with --generate-agents: overwrite (default), skip, or ask about each existing agent file"
    :validate [#{"overwrite" "skip" "ask"} "must be overwrite, skip or ask"]]
   [nil "--force-unlock" "clear a stale run lock before running"]
   [nil "--[no-]worktree" "run in a new git worktree (the default), or in place"]
   [nil "--restart" "DESTRUCTIVE: discard the unfinished run's progress and the uncommitted work in its working tree, and start over from the first step (history is kept)"]
   [nil "--allow-dirty" "start although the checkout has uncommitted changes"]
   [nil "--no-progress" "no progress line on the terminal (log output is unchanged)"]
   [nil "--headless" "serve the web UI on 127.0.0.1 and block without opening a desktop window"]
   [nil "--port PORT" "with --headless: the port to listen on (default 7777)"
    :parse-fn parse-long :validate [#(and % (<= 1 % 65535)) "must be a number from 1 to 65535"]]])

(def ^:private ui-conflicts
  "Options a --headless server must not pass on to the runs it starts."
  [[:restart "--restart"] [:force-unlock "--force-unlock"] [:validate "--validate"]
   [:generate-agents "--generate-agents"] [:existing "--existing"] [:pipeline "--pipeline"]
   [:no-progress "--no-progress"]])

(defn- ui-conflict-flags [options]
  (concat (for [[k flag] ui-conflicts :when (some? (get options k))] flag)
          (case (:worktree options) true ["--worktree"] false ["--no-worktree"] nil)))

(defn- usage
  [summary]
  (str "Usage: " program-name " [options]\n\n"
       "Options:\n"
       summary))

(defn- usage-error
  [summary errors]
  {:kind :usage-error
   :errors errors
   :usage (usage summary)})

(defn- flag-argument-error
  [argument]
  (cond
    (str/starts-with? argument "--help=")
    "Option --help does not accept a value."

    (str/starts-with? argument "--version=")
    "Option --version does not accept a value."))

(defn parse-command
  "Calculate a command data value from command-line arguments."
  [args]
  (let [{:keys [options arguments summary errors]}
        (cli/parse-opts args cli-options :strict true)
        spec-paths (:spec options)
        option-arguments (take-while (complement #{"--"}) args)
        explicit-help? (some #{"-h" "--help"} option-arguments)
        explicit-version? (some #{"-v" "--version"} option-arguments)
        flag-argument-errors (keep flag-argument-error option-arguments)]
    (cond
      explicit-help?
      {:kind :help
       :usage (usage summary)}

      explicit-version?
      {:kind :version}

      (seq flag-argument-errors)
      (usage-error summary flag-argument-errors)

      (:help options)
      {:kind :help
       :usage (usage summary)}

      (:version options)
      {:kind :version}

      (seq errors)
      (usage-error summary errors)

      (seq arguments)
      (usage-error summary
                   [(str "Unexpected argument(s): "
                         (str/join " " arguments))])

      (> (count spec-paths) 1)
      (usage-error summary
                   ["Option --spec may be specified only once."])

      (some str/blank? spec-paths)
      (usage-error summary
                   ["Option --spec requires a non-blank path."])

      (and (:headless options) (seq (ui-conflict-flags options)))
      (usage-error summary
                   [(str "Option --headless cannot be combined with " (str/join ", " (ui-conflict-flags options))
                         "; the UI passes only --config, --spec and --allow-dirty on to the runs it starts.")])

      (and (:port options) (not (:headless options)))
      (usage-error summary ["Option --port requires --headless."])

      (empty? args)
      {:kind :desktop}

      :else
      {:kind :run
       :usage (usage summary)
       :args (vec args)
       :headless? (boolean (:headless options))
       :port (or (:port options) 7777)
       :validate? (boolean (:validate options))
       :config-path (:config options)
       :pipeline (:pipeline options)
       :force-unlock? (boolean (:force-unlock options))
       :generate-agents? (boolean (:generate-agents options))
       :existing (or (:existing options) "overwrite")
       :worktree (:worktree options)
       :restart? (boolean (:restart options))
       :allow-dirty? (boolean (:allow-dirty options))
       :no-progress? (boolean (:no-progress options))
       :overrides (if (seq spec-paths) {:spec (first spec-paths)} {})})))

(defn resolve-command
  "Calculate what to do from a parsed :run command and the file config.
  First matching row wins, top to bottom."
  [{:keys [usage validate? headless? port args config-path overrides pipeline force-unlock?
           worktree restart? allow-dirty? no-progress? generate-agents? existing]}
   file-config]
  (let [config (config/merge-overrides file-config overrides)
        missing (config/missing-keys config/required-keys config)
        described (config/describe-missing config/required-keys missing)
        sources (config/key-sources
                 overrides file-config
                 (config/source-label config-path config/default-resource))]
    (cond
      ;; The UI needs no spec: it works with the bundled config alone.
      headless?
      {:kind :ui :port port :cli-args args}

      (and (seq missing) validate?)
      {:kind :missing-keys :message described}

      (seq missing)
      {:kind :usage-error :errors [described] :usage usage}

      validate?
      {:kind :validate :config config :path (:spec config)
       :source (:spec sources)}

      (and pipeline (contains? config :worktree) (not (boolean? (:worktree config))))
      {:kind :config-error :message "`worktree` must be true or false in the config file"}

      (and generate-agents? (not pipeline))
      {:kind :usage-error :errors ["Option --generate-agents requires --pipeline."]
       :usage usage}

      generate-agents?
      {:kind :generate-agents :config config :pipeline-name (keyword pipeline)
       :existing existing}

      pipeline
      {:kind :run-pipeline :config config :pipeline-name (keyword pipeline)
       :force-unlock? force-unlock?
       ;; The flag wins over the config file; a worktree is the default.
       :worktree? (if (some? worktree) worktree (get config :worktree true))
       :restart? restart? :allow-dirty? allow-dirty? :no-progress? no-progress?}

      ;; Complete config without --pipeline: describe what would run.
      :else
      {:kind :show :config config})))

(defn specification-format
  "Calculate a specification format from a path, or nil when unsupported."
  [path]
  (let [lower-path (str/lower-case path)]
    (cond
      (or (str/ends-with? lower-path ".md")
          (str/ends-with? lower-path ".markdown")) :markdown
      (str/ends-with? lower-path ".org") :org)))

(defn load-specification!
  "Read a supported specification into an explicit data value."
  [path]
  (let [format (specification-format path)
        file (io/file path)]
    (when-not format
      (throw (ex-info "unsupported format; expected .md, .markdown, or .org"
                      {:kind :unsupported-format
                       :path path})))
    (when-not (and (.isFile file) (.canRead file))
      (throw (ex-info (str "path is not a readable regular file: " path)
                      {:kind :unreadable-file
                       :path path})))
    {:path path
     :format format
     :contents (slurp file :encoding "UTF-8")}))

(defn- usage-error-response
  [{:keys [errors usage]}]
  {:exit-code exit-usage
   :stderr (str "Error:\n"
                (str/join "\n" (map #(str "  " %) errors))
                "\n\n"
                usage)})

(defn- specification-error-response
  [path source message]
  {:exit-code exit-problem
   :stderr (str "Error: unable to read specification '" path
                "' (from " source "): " (redact/text message))})

(defn- legacy-state? [exception]
  (= :legacy-state-detected (:kind (ex-data exception))))
(defn- error-response
  [message & [exit-code]]
  {:exit-code (or exit-code exit-problem)
   :stderr (str "Error: " (redact/text message))})

(defn- show-response
  [config]
  {:exit-code 0
   :stdout (config/show-str config)})

(defn- validate-response!
  [{:keys [config path source]}]
  (try
    (load-specification! path)
    (show-response config)
    (catch clojure.lang.ExceptionInfo exception
      (specification-error-response path source (.getMessage exception)))
    (catch IOException exception
      (specification-error-response path source (.getMessage exception)))
    (catch SecurityException exception
      (specification-error-response path source (.getMessage exception)))))

;; -- Running a pipeline -------------------------------------------------

(defn- problem-line [p] (str "  " (pr-str p)))

(defn- stderr-summary
  "Calculate what an agent said on stderr: colour codes removed, at most 300
  characters, nil when it said nothing."
  [err]
  (let [text (some-> err (str/replace #"\u001b\[[0-9;]*m" "") str/trim)]
    (when-not (str/blank? text) (subs text 0 (min 300 (count text))))))

(defn outcome->response
  "Calculate response data from a runner outcome. Success is quiet apart from
  the path of the run's worktree; the agent's own exit code is reported in the
  message, never passed through."
  [{:keys [status problems steps step record worktree]}]
  (let [last-step (last steps)
        where (str "step " step " (" (some-> (:agent last-step) name) ")")
        trailer (str "\nrecord: " record
                     (when worktree (str "\nworktree: " (:path worktree))))]
    (case status
      :success (cond-> {:exit-code 0}
                 worktree (assoc :stdout (str "worktree: " (:path worktree)
                                              (some->> (ui-model/squash-command worktree)
                                                       (str "\nsquash: ")))))
      :stopped {:exit-code exit-stopped
                :stderr "Run stopped; run the pipeline again to resume."}
      :ownership-lost {:exit-code exit-ownership-lost
                       :stderr "Error: this run lost ownership of its scope (another runner took over); its agents were stopped and nothing more was saved. Run the pipeline again to resume."}
      :problems {:exit-code exit-problem
                 :stderr (str "Error: cannot run pipeline:\n"
                              (str/join "\n" (map problem-line problems)))}
      :step-failed {:exit-code exit-step-failed
                    :stderr (str "Error: " where " failed: " (name (:process last-step))
                                 (some->> (:reason last-step) name (str ", "))
                                 (if-let [code (:exit-code last-step)]
                                   (str " (agent exit code " code ")" (some->> (stderr-summary (:err last-step)) (str ": ")))
                                   (str " (" (:err last-step) ")"))
                                 trailer)}
      :review-failed {:exit-code exit-review-failed
                      :stderr (str "Error: " where " still failed after "
                                   "its redirects; verdict: " (pr-str (:verdict last-step))
                                   trailer)}
      :violations {:exit-code exit-violations
                   :stderr (str "Error: " where
                                (if (:stopped? last-step)
                                  " stopped the run: it changed something outside its worktree; nothing there was rolled back:\n"
                                  " stopped on violations after retries; its changes were rolled back:\n")
                                (str/join "\n" (map problem-line (:violations last-step)))
                                trailer)})))

(defn- progress-display
  "The progress line shows on an interactive terminal unless explicitly suppressed."
  [no-progress?]
  (if (and (not no-progress?) (System/console))
    (progress/display System/err)
    progress/silent))

(defn- run-pipeline!
  "Load the branch's timetable and the specification, then run the pipeline."
  [{:keys [config pipeline-name force-unlock? worktree? restart? allow-dirty? no-progress?]}]
  (let [root   (git/toplevel ".")
        branch (git/branch root)]
    (if-not branch
      {:status :problems :problems [{:problem :detached-head}]}
      (let [dir  (pipeline/timetable-dir root branch)
            dirs (pipeline/timetable-dirs root branch)]
        (when-not (some #(.isDirectory (io/file %)) dirs)
          (throw (ex-info (str "no timetable directory: " (first dirs)) {})))
        (runner/run-pipeline!
         {:config config :pipeline-name pipeline-name
          :timetable (timetable/load-dirs dirs)
          :timetable-dirs dirs
          :spec (load-specification! (:spec config))
          :root root :branch branch :dir dir
          :force-unlock? force-unlock?
          :worktree? worktree? :restart? restart? :allow-dirty? allow-dirty?
          :progress (progress-display no-progress?)})))))

(defn- run-pipeline-response!
  [command]
  (try
    (outcome->response (run-pipeline! command))
    (catch clojure.lang.ExceptionInfo exception
      (error-response (str (.getMessage exception)
                           (when-let [ps (:problems (ex-data exception))]
                             (str "\n" (str/join "\n" (map problem-line ps)))))
                      (when (legacy-state? exception) exit-legacy-state)))
    (catch IOException exception
      (error-response (.getMessage exception)))))

(defn- ask-overwrite?
  [path]
  (binding [*out* *err*]
    (print (str path " exists. Overwrite? [y/N] "))
    (flush))
  (boolean (some->> (read-line) str/trim str/lower-case #{"y" "yes"})))

(defn- generate-agents-response!
  [{:keys [config pipeline-name existing]}]
  (try
    (let [root (git/toplevel ".")
          dirs (pipeline/timetable-dirs root (git/branch root))
          paths (runner/generate-agent-profiles!
                 {:config config :pipeline-name pipeline-name
                  :timetable (timetable/load-dirs dirs) :timetable-dirs dirs :root root
                  :overwrite? (case existing
                                "skip" (constantly false)
                                "ask" ask-overwrite?
                                (constantly true))})]
      {:exit-code 0 :stdout (str/join "\n" paths)})
    (catch clojure.lang.ExceptionInfo exception
      (error-response (.getMessage exception)))
    (catch IOException exception
      (error-response (.getMessage exception)))))

(defn- ui-response!
  [{:keys [port cli-args]}]
  (let [root (git/toplevel ".")
        {:keys [port]} (server/start! {:root root :cli-args cli-args :port port})]
    (println (str "http://127.0.0.1:" port))
    (flush)
    @(promise)))

(defn open-desktop!
  "Load JavaFX only for desktop startup; headless/CLI paths need no GUI toolkit."
  ([] (open-desktop! nil))
  ([startup-window]
   (startup/mark! "desktop-load-start")
   (let [open (requiring-resolve 'selfdidactic.ui.desktop/open!)]
     (startup/mark! "desktop-ready")
     (if startup-window (open startup-window) (open)))))

(defn- desktop-error [error]
  (error-response (str "Unable to open the desktop UI: " (ex-message error)
                       ". Use --headless to start the headless web server.")))

(defn- desktop-response! [startup-window]
  (try
    (do (if startup-window (open-desktop! startup-window) (open-desktop!)) {:exit-code 0})
    (catch Exception error (desktop-error error))
    (catch LinkageError error (desktop-error error))))

(defn execute-command!
  "Perform a command and return response data."
  [{:keys [kind usage config message] :as command}]
  (case kind
    :help {:exit-code 0
           :stdout usage}
    :version {:exit-code 0
              :stdout (str program-name " " version/program-version)}
    :usage-error (usage-error-response command)
    :missing-keys (error-response message)
    :config-error (error-response message (:exit-code command))
    :show (show-response config)
    :validate (validate-response! command)
    :generate-agents (generate-agents-response! command)
    :run-pipeline (run-pipeline-response! command)
    :ui (ui-response! command)
    :desktop (desktop-response! (:startup-window command))))

(defn timestamped
  "Calculate `text` led by the time, in the format the log lines already use."
  [text ^java.time.LocalTime now]
  (str (.format now (java.time.format.DateTimeFormatter/ofPattern "HH:mm:ss")) " " text))

(defn emit-response!
  "Write response data to the appropriate output streams; stderr leads with the
  time, like every other log line."
  [{:keys [stdout stderr]}]
  (when stdout
    (println stdout)
    (flush))
  (when stderr
    (binding [*out* *err*]
      (println (timestamped stderr (java.time.LocalTime/now)))
      (flush))))

(defn withhold-password-env!
  "Action: keep the configured `password_env` variable out of the environment
  of harness-started commands (nil clears it). Only a PostgreSQL config has one."
  [config user-credentials]
  (harness/withhold-env!
   (when (= "datahike-postgresql" (get-in config [:storage :backend]))
     (:password_env (config/effective-credentials (:postgresql config) user-credentials)))))
(defn- resolve-configured!
  "Load the file config for a :run command, then resolve it."
  [{:keys [config-path] :as command}]
  (try
    (let [loaded (config/load-config! config-path)]
      (withhold-password-env! loaded (config/load-user-credentials!))
      (resolve-command command loaded))
    (catch clojure.lang.ExceptionInfo exception
      (cond-> {:kind :config-error
               :message (str "unable to load config "
                             (config/source-label config-path config/default-resource)
                             ": " (.getMessage exception))}
        (legacy-state? exception) (assoc :exit-code exit-legacy-state)))))

(defn run-cli!
  "Run the CLI without terminating the JVM, returning its exit code."
  ([args] (run-cli! args nil))
  ([args startup-window]
  (let [response (if-let [problem (git/startup-problem)]
                   (error-response problem)
                   (let [command (cond-> (parse-command args)
                                   (and (empty? args) startup-window) (assoc :startup-window startup-window))]
                     (-> (if (= :run (:kind command))
                           (resolve-configured! command)
                           command)
                         execute-command!)))]
    (emit-response! response)
    (:exit-code response))))
