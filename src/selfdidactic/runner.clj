(ns selfdidactic.runner
  "Run one pipeline: the actions around the calculations in
  selfdidactic.pipeline (lock, run record, processes, git)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [selfdidactic.feedback :as feedback]
            [selfdidactic.git :as git]
            [selfdidactic.harness :as harness]
            [selfdidactic.pipeline :as pipeline]
            [selfdidactic.plugins :as plugins]
            [selfdidactic.plugins.events :as events]
            [selfdidactic.plugins.flags :as flags]
            [selfdidactic.progress :as progress]
            [selfdidactic.state :as state])
  (:import [java.io File IOException]
           [java.net InetAddress]
           [java.nio.file CopyOption FileAlreadyExistsException FileVisitOption Files LinkOption
            OpenOption Path StandardCopyOption StandardOpenOption]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.time Instant ZoneOffset ZonedDateTime]
           [java.time.format DateTimeFormatter]))

;; -- Small actions ------------------------------------------------------

(defn hostname [] (.getHostName (InetAddress/getLocalHost)))

(defn pid-alive? [pid] (.isPresent (java.lang.ProcessHandle/of (long pid))))

(defn- sha256 [^String s]
  (apply str (map #(format "%02x" %)
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn- generate-run-id []
  (str (.format (DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmssSSS'Z'")
                (ZonedDateTime/now ZoneOffset/UTC))
       "-" (format "%06x" (rand-int 0xffffff))))

(defn- append!
  "Append one entry to the run record. Only the runner writes it."
  [^File record entry]
  (spit record (prn-str entry) :append true))

;; -- Lock ---------------------------------------------------------------

(defn- create-lock!
  "Create the lock file atomically; true, or false when it exists."
  [^File f data]
  (try
    (Files/writeString (.toPath f) (pr-str data)
                       (into-array OpenOption [StandardOpenOption/CREATE_NEW
                                               StandardOpenOption/WRITE]))
    true
    (catch FileAlreadyExistsException _ false)))

(defn- held-problem
  "The problem for the lock file as it is now."
  [^File f host]
  (let [held (try (edn/read-string (slurp f)) (catch Exception _ {}))]
    (pipeline/lock-problem
     held host (and (map? held) (:pid held) (pid-alive? (:pid held))))))

(defn- with-clear-guard
  "Call (f) holding an OS lock on dir/lock.guard, so that concurrent forced runs
  take turns; nil when another holder has it."
  [dir f]
  (with-open [ch (java.nio.channels.FileChannel/open
                  (.toPath (io/file dir "lock.guard"))
                  (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
    (when-let [guard (try (.tryLock ch)
                          (catch java.nio.channels.OverlappingFileLockException _ nil))]
      (try (f) (finally (.release ^java.nio.channels.FileLock guard))))))

(defn acquire-lock!
  "Create the run lock atomically; {:lock file} or {:problem ...}. A held lock
  is cleared, when force? is set, only if it is stale (same host, holder dead);
  a live, foreign-host or unreadable lock is refused and left untouched."
  [dir force?]
  (let [f    (io/file dir "lock")
        host (hostname)
        data {:pid (.pid (java.lang.ProcessHandle/current)) :host host
              :since (str (Instant/now))}
        busy {:problem {:problem :run-in-progress :lock {}}}]
    (.mkdirs (io/file dir))                 ; a branch may have no overrides
    (cond
      (create-lock! f data) {:lock f}
      (not force?) {:problem (held-problem f host)}
      :else
      (or (with-clear-guard
            dir
            (fn []
              (let [p (held-problem f host)]
                (cond
                  (and (not (.exists f)) (create-lock! f data)) {:lock f}
                  (not= :stale-lock (:problem p)) {:problem p}
                  (do (.delete f) (create-lock! f data)) {:lock f}
                  :else {:problem (held-problem f host)}))))
          busy))))

;; -- Lease watch --------------------------------------------------------
(def lease-poll-ms
  "How often, in milliseconds, the lease watch checks while agents run that the
  local lock file still names this run, the PostgreSQL run-lock session is
  alive and the store epoch is still held. It is the window in which a
  displaced runner's agent can still touch the worktree before it is killed;
  shorten it if measurements show that window is too large. A run's ctx may
  override it with :lease-poll-ms."
  1000)
(defn- read-lock
  "Action: who the lock file names, {:pid :host}, or nil. :since is left out
  because a worktree restore can rewrite the file with its earlier content."
  [^File f]
  (try (select-keys (edn/read-string (slurp f)) [:pid :host]) (catch Exception _ nil)))
(defn- lease-held?
  "Action: does this run still own its scope? A store that is merely busy
  (the check throws) is not treated as lost; the next poll checks again, and
  the epoch compare-and-set on publish is the guarantee."
  [{:keys [run-lock lock-data store pg-lock]}]
  (try (and (= lock-data (read-lock run-lock))
            (or (nil? pg-lock) (= {:held? false} pg-lock) (state/run-lock-held? pg-lock))
            (try (state/epoch-held? store) (catch Throwable _ true)))
       (catch Throwable _ false)))
(defn- displaced? [{:keys [displaced]}] (boolean (and displaced @displaced)))
(defn- lose-ownership!
  "Mark the run displaced and stop every agent tree through the run's :stop."
  [{:keys [displaced stop]}]
  (reset! displaced true)
  (harness/stop! stop))
;; -- Stopping -----------------------------------------------------------

(defn stop-file
  "Creating this file asks the branch's run to stop. It is under logs/, which
  the checks and .gitignore leave out."
  ^File [dir]
  (io/file dir "logs" "stop"))

(defn- check-stop!
  "Has a stop been asked for? Looks at the file itself, so that nothing is
  launched in the moment before the watcher sees it."
  [{:keys [dir stop]}]
  (when (.exists (stop-file dir)) (harness/stop! stop))
  (harness/stop-requested? stop))

(defn- stopped! []
  (throw (ex-info "Run stopped" {:kind :stopped})))

(defn- ownership-lost-result []
  {:status :ownership-lost
   :message "Ownership of this scope was lost to another runner; agents were stopped and nothing more was saved."})
(defn- with-stopping
  "Call (f ctx) with a :stop that the stop file or a JVM shutdown (Ctrl+C,
  kill) triggers; {:status :stopped} when f unwound because of it. `release!`
  runs before a waiting shutdown is let go."
  [{:keys [dir] :as ctx} release! f]
  (let [ctx  (assoc ctx :stop (harness/new-stop) :displaced (atom false))
        done (promise)
        ;; The hook waits on done rather than joining the run thread, which may
        ;; be blocked in System/exit.
        hook (Thread. (fn []
                        (harness/stop! (:stop ctx))
                        (deref done 30000 nil)))]
    (.delete (stop-file dir))
    (.addShutdownHook (Runtime/getRuntime) hook)
    ;; A daemon, unlike a future's pooled thread, never delays the JVM's exit.
    (doto (Thread. (fn []
                     (while (not (deref done 500 false))
                       (check-stop! ctx)))
                   "switchfield-stop-watcher")
      (.setDaemon true)
      (.start))
    ;; The lease watch runs for as long as agents may, not only at dispatch and publish.
    (doto (Thread. (fn []
                     (while (not (deref done (:lease-poll-ms ctx lease-poll-ms) false))
                       ;; A throw must not kill the watcher: it would end the fence silently.
                       (try (when-not (lease-held? ctx) (lose-ownership! ctx))
                            (catch Throwable _ nil))))
                   "switchfield-lease-watcher")
      (.setDaemon true)
      (.start))
    (try (let [r (f ctx)] (if (displaced? ctx) (ownership-lost-result) r))
         (catch clojure.lang.ExceptionInfo e
           ;; A publish the epoch rejected is a loss like any other: kill the trees.
           (when (= :ownership-lost (:kind (ex-data e))) (lose-ownership! ctx))
           (cond (displaced? ctx) (ownership-lost-result)
                 (= :stopped (:kind (ex-data e))) {:status :stopped}
                 :else (throw e)))
         (finally
           (release!)
           (.delete (stop-file dir))
           (deliver done true)
           (try (.removeShutdownHook (Runtime/getRuntime) hook)
                (catch IllegalStateException _ nil))))))

;; -- Writes directories -------------------------------------------------

(defn inspect-writes
  "Read what exists on disk for each prefix: {prefix :dir|:file|:missing}."
  [root writes]
  (into (sorted-map)
        (for [p writes :let [f (io/file root p)]]
          [p (cond (.isDirectory f) :dir (.exists f) :file :else :missing)])))

(defn ensure-dirs!
  "Create each missing writes directory; return the prefixes created. Git
  cannot see an empty directory, so this also restores one an agent removed
  or a rollback pruned."
  [root writes]
  (vec (for [p writes :let [f (io/file root p)] :when (not (.isDirectory f))]
         (do (.mkdirs f)
             (when-not (.isDirectory f)
               (throw (ex-info (str "cannot create writes directory " p)
                               {:kind :writes-dir :prefix p})))
             p))))

;; -- Prompts ------------------------------------------------------------

(defn read-prompts
  "Read every prompt the pipeline uses: {prompt-name {:text s} | {:error s}}.
  Paths are relative to the timetable directories (lowest precedence first);
  the last directory that has the file wins."
  [dirs timetable pipeline-name]
  (into {}
        (for [p (distinct (keep #(get-in timetable [:agents (:agent %) :prompt])
                                (get-in timetable [:pipelines pipeline-name :steps])))
              :let [path (get-in timetable [:prompts p :path])] :when path
              :let [f (or (->> dirs (map #(io/file % path)) (filter #(.isFile %)) last)
                          (io/file (last dirs) path))]]
          [p (if (.isFile f)
               {:text (slurp f)}
               {:error (str "not a readable file: " f)})])))

;; -- Worktree -----------------------------------------------------------

(def ^:private state-ignore-lines
  "The volatile parts of .switchfield/ (it is otherwise tracked, so the
  timetable can be committed): run worktrees, locks, the reserved db/ and logs/."
  ["worktrees/" "*/lock" "*/db/" "*/logs/"])

(defn- worktree-path [root eb run-id]
  (str root "/.switchfield/" pipeline/worktrees-dir "/" (pipeline/worktree-name eb run-id)))

(defn- worktree-facts
  "What exists for a run's worktree, as data for the problem check."
  [root eb run-id]
  (let [path (worktree-path root eb run-id)]
    {:registered?    (git/worktree-registered? root path)
     :dir-exists?    (.exists (io/file path))
     :branch-exists? (git/branch-exists? root (pipeline/worktree-branch eb run-id))
     :ref-conflicts  (vec (filter #(git/branch-exists? root %)
                                  ["switchfield" (str "switchfield/" eb)]))}))

(defn ensure-state-gitignore!
  "Make sure .switchfield/.gitignore ignores the volatile state, keeping any
  lines already there."
  [root]
  (let [f        (io/file root ".switchfield" ".gitignore")
        existing (if (.exists f) (str/split-lines (slurp f)) [])
        missing  (remove (set existing) state-ignore-lines)]
    (when (seq missing)
      (spit f (str (when (seq existing) (str (str/join "\n" existing) "\n"))
                   (str/join "\n" missing) "\n")))))

(defn- setup-worktree!
  "Create the run's worktree on a new branch, or re-use the registered one."
  [{:keys [root eb run-id]}]
  (let [path    (worktree-path root eb run-id)
        branch  (pipeline/worktree-branch eb run-id)
        reused? (git/worktree-registered? root path)]
    (when-not reused? (git/worktree-add! root path branch))
    {:path path :branch branch :run-id run-id :reused? reused?}))

;; -- Steps --------------------------------------------------------------

(defn write-agent-profile!
  "Write a plugin's native profile file under work-dir; returns its path."
  [work-dir {:keys [directory suffix contents id]}]
  (let [no-follow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])
        attributes (make-array FileAttribute 0)
        dir (reduce (fn [parent segment]
                      (let [path (.resolve parent ^String segment)]
                        (try
                          (Files/createDirectory path attributes)
                          (catch FileAlreadyExistsException _
                            (when-not (Files/isDirectory path no-follow)
                              (throw (IOException. (str "Not a profile directory: " path))))))
                        path))
                    (.toPath (io/file work-dir)) directory)
        path (.resolve dir (str id suffix))]
    (when (and (Files/exists path no-follow)
               (not (Files/isRegularFile path no-follow)))
      (throw (IOException. (str "Not a regular profile file: " path))))
    (let [temp (Files/createTempFile dir ".switchfield-" ".tmp" attributes)]
      (try
        (Files/writeString temp contents (make-array OpenOption 0))
        (Files/move temp path (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                                                     StandardCopyOption/REPLACE_EXISTING]))
        (finally
          (Files/deleteIfExists temp))))
    (str path)))

(defn- skill-source
  "The skill's folder: the last timetable directory holding its :path."
  [dirs timetable id]
  (when-let [path (get-in timetable [:skills id :path])]
    (->> dirs (map #(io/file % path)) (filter #(.isDirectory ^File %)) last)))

(defn readiness-facts
  "Read what a pipeline needs from disk before it can run: whether each of its
  agents' defined skills has a folder with a SKILL.md, and whether each of their
  harness programs can be started."
  [root dirs timetable pipeline-name]
  (let [agents (keep #(get-in timetable [:agents (:agent %)])
                     (get-in timetable [:pipelines pipeline-name :steps]))]
    {:skill-folders (into {} (for [id (distinct (mapcat :skills agents))
                                   :when (get-in timetable [:skills id])]
                               [id (boolean (some-> (skill-source dirs timetable id)
                                                    (io/file "SKILL.md")
                                                    .isFile))]))
     :programs (into {} (for [id (distinct (keep :harness agents))
                              :let [harness (get-in timetable [:harnesses id])]
                              :when harness]
                          [id (harness/command-found? root (str (:command harness)))]))}))

(defn- refuse-links!
  "Throw unless no directory between base and path is a symlink, so a copy
  cannot be redirected outside base."
  [^Path base ^Path path]
  (doseq [^Path p (take-while #(and % (not= base %)) (iterate #(.getParent ^Path %) path))]
    (when (Files/isSymbolicLink p)
      (throw (IOException. (str "Not copying through a symlink: " p))))))

(defn- copy-tree!
  "Copy from over to, following links in the source; check is called with each
  directory before it is written."
  [^Path from ^Path to check]
  (with-open [paths (Files/walk from (into-array FileVisitOption [FileVisitOption/FOLLOW_LINKS]))]
    (doseq [^Path p (iterator-seq (.iterator paths))
            :let [target (.resolve to (str (.relativize from p)))
                  _ (check (if (Files/isDirectory p (make-array LinkOption 0))
                             target
                             (.getParent target)))]]
      (if (Files/isDirectory p (make-array LinkOption 0))
        (Files/createDirectories target (make-array FileAttribute 0))
        (Files/copy p target ^"[Ljava.nio.file.CopyOption;" (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))))

(defn environment [] (into {} (System/getenv)))

(defn- flag-value
  "Calculate the value given to one of flags in argv, as `-p x` or `--p=x`."
  [flags argv]
  (some (fn [[a b]]
          (let [[k v] (str/split a #"=" 2)]
            (when (contains? flags k) (or v b))))
        (partition-all 2 1 argv)))

(defn skill-home
  "The home the tool will read skills from when run with argv: its environment
  variable or default, moved into a profile as the plugin's declaration says."
  [env {:keys [home-env home profile-flags active-profile]} argv]
  (let [base     (io/file (or (not-empty (get env home-env))
                              (str (io/file (System/getProperty "user.home") home))))
        profile? (= "profiles" (some-> (.getParentFile base) .getName))
        root     (if profile? (.getParentFile (.getParentFile base)) base)
        named    (or (flag-value profile-flags argv)
                     (when (and active-profile (not profile?))
                       (let [f (io/file root active-profile)]
                         (when (.isFile f) (not-empty (str/trim (slurp f)))))))]
    (str (case named
           nil       base
           "default" root
           (io/file root "profiles" named)))))

(defn remove-run-skills!
  "Delete the run's skill folder under the tool's home, not following links."
  [home {:keys [directory]} run-id]
  (let [root (.toPath (apply io/file home (conj directory run-id)))]
    (when (Files/exists root (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
      (with-open [paths (Files/walk root (make-array FileVisitOption 0))]
        (doseq [^Path p (reverse (vec (iterator-seq (.iterator paths))))]
          (Files/delete p))))))

(defn copy-skills!
  "Copy each skill's folder into the plugin's :skills-directory under work-dir,
  where the tool discovers it, replacing files of the same name; returns the
  folders written. Throws IOException naming a skill with no folder, or a
  symlink in the way unless :follow-links?. A profile without a
  :skills-directory takes none."
  [work-dir dirs timetable {:keys [skills-directory follow-links?]} skills]
  (when skills-directory
    (let [base (.toAbsolutePath (.toPath (apply io/file work-dir skills-directory)))]
      (vec (for [id skills
                 :let [src  (or (skill-source dirs timetable id)
                                (throw (IOException. (str "Skill " id " has no folder under "
                                                          (str/join ", " dirs)))))
                       dest (.normalize (.resolve base ^String (flags/arg-str id)))]]
             (do (when-not (and (.startsWith dest base) (not= dest base))
                   (throw (IOException. (str "Skill " id " escapes " base))))
                 (copy-tree! (.toPath ^File src) dest
                             (if follow-links?
                               (fn [_])
                               #(refuse-links! (.toAbsolutePath (.toPath (io/file work-dir))) %)))
                 (str dest)))))))

(defn generate-agent-profiles!
  "Write the profile of every agent the pipeline uses into root, without
  running anything. Returns the written paths (empty when the plugin has no
  profiles). ctx: :config :timetable :pipeline-name :root, and optionally
  :overwrite? (fn [path] bool), asked only for files that already exist;
  default overwrites everything. Skipped files are left out of the result."
  [{:keys [config timetable pipeline-name root overwrite? timetable-dirs]
    :or {overwrite? (constantly true)}}]
  (when-not (get-in timetable [:pipelines pipeline-name])
    (throw (ex-info (str "unknown pipeline: " (name pipeline-name)) {})))
  (vec (apply concat
              (for [id (distinct (keep :agent (get-in timetable [:pipelines pipeline-name :steps])))
                    :let [agent   (get-in timetable [:agents id])
                          harness (get-in timetable [:harnesses (:harness agent)])
                          profile (:agent-profile (plugins/step-command! config harness id agent "-" nil))]
                    :when profile
                    :let [{:keys [directory suffix id]} profile
                          target (str (apply io/file root (conj (vec directory) (str id suffix))))]
                    :when (or (not (.exists (io/file target))) (overwrite? target))]
                (cons (write-agent-profile! root profile)
                      (copy-skills! root (or timetable-dirs [(str root "/.switchfield")])
                                    timetable profile (:skills agent)))))))

(defn- write-step-log!
  "Save a step's full captured output under the branch's logs/ directory,
  which the checks never look at; its path."
  [dir log-id i text]
  (let [f (io/file dir "logs" log-id (str "step-" i ".log"))]
    (io/make-parents f)
    (spit f text)
    (str f)))

(defn- save-main-rollback!
  "Keep the patch of what is about to be removed from the main checkout, under
  the branch's logs/ directory, in case it was not the agent's own change: the
  rollback then never destroys work. Its path."
  [dir log-id n patch]
  (let [f (io/file dir "logs" log-id (str "main-checkout-attempt-" n ".patch"))]
    (io/make-parents f)
    (spit f patch)
    (str f)))

(defn- prepare-member!
  "Build a member's command and write its agent profile. This happens before
  the baseline snapshot, so the profile is not mistaken for a change. A command
  step runs its own argv; a problem or an unwritable profile is a :launch-error."
  [{:keys [work-dir timetable] :as ctx} [i step] context]
  (let [agent (get-in timetable [:agents (:agent step)])
        cmd   (when (map? (:command step)) (:command step))
        {:keys [command problem]} (if (pipeline/command-step? step)
                                    {:command {:argv (:args cmd)}}
                                    (pipeline/step-command ctx i step context))]
    {:i i :step step :agent agent :command command
     :harness (get-in timetable [:harnesses (:harness agent)])
     :capture (when (pipeline/stream? (:artifact cmd)) (:artifact cmd))
     :artifact (when (string? (:artifact cmd)) (:artifact cmd))
     :launch-error (or (:message problem)
                       (try
                         (let [dirs (or (:timetable-dirs ctx) [(:dir ctx)])]
                           (when-let [profile (:agent-profile command)]
                             (write-agent-profile! work-dir profile)
                             (copy-skills! work-dir dirs timetable profile (:skills agent)))
                           (when-let [{:keys [directory ids home] :as copy} (:skill-copy command)]
                             (let [base (if home
                                          (skill-home (environment) copy (:argv command))
                                          work-dir)]
                               ;; recorded first, so a partial copy is removed too
                               (when home (swap! (:skill-homes ctx) conj base))
                               ;; a tool's own home may well be linked in
                               (copy-skills! base dirs timetable
                                             {:skills-directory directory :follow-links? (boolean home)}
                                             ids)))
                           nil)
                         (catch IOException e
                           (str "Cannot write agent profile or skills: " (.getMessage e)))
                         (catch java.io.UncheckedIOException e
                           (str "Cannot write agent profile or skills: " (.getMessage e)))))}))

(defn- read-reply
  "Calculate a run whose :out is the reply in the harness's events and whose
  :err also holds its error events. Output with no readable reply is
  :unreadable?; a step that needs the answer then fails, so a review can never
  pass as having no findings because the harness's format changed. When every
  line was understood, an :expects step is left to judge the empty reply."
  [translate {:keys [process out err log-failed] :as run} out-file expects? redirect?]
  (let [evs        (events/events translate out)
        reply      (events/reply evs)
        unreadable (when (and (= :ok process) (not (str/blank? out)) (nil? reply)
                              (or (not expects?) (some #(= :raw (:kind %)) evs)))
                     (str "No reply could be read from the harness output"
                          (when-not log-failed (str " in " out-file))))
        ;; Without a kept file, :err is the only place left for the raw output.
        lost       (when (and unreadable log-failed) out)
        ;; The note goes first: the cli shows only the start of :err.
        notes      (concat [unreadable err]
                           (keep #(when (= :error (:kind %)) (str (:text %))) evs)
                           [lost])]
    (cond-> (assoc run
                   :out (or reply "")
                   :err (str/join "\n" (remove str/blank? notes)))
      unreadable (assoc :unreadable? true)
      (and unreadable (or expects? redirect?)) (assoc :process :harness-error))))

(defn- launch-member!
  "Run a prepared member's process in work-dir, keeping its output in the
  member's log files; its outcome, with :out read from the harness's events."
  [{:keys [work-dir config stop]} {:keys [step agent harness command launch-error capture
                                     translate out-file err-file]}]
  (if launch-error
    {:process :harness-error :exit-code nil :out "" :err launch-error}
    (let [run (harness/start (:argv command) work-dir
                             {:stdin (:stdin command)
                              :env {"GIT_DIR" "/nonexistent"}
                              :stop stop
                              :merge-err? (= :both capture)
                              :out-file out-file
                              :err-file err-file
                              :exit-reasons (when harness (plugins/exit-reasons config harness))
                              :timeout-ms (or (:timeout-ms step) (:timeout-ms agent)
                                              pipeline/default-timeout-ms)})
          run (if translate
                (read-reply translate run out-file
                            (boolean (:expects agent)) (boolean (:redirect step)))
                run)]
      (when-let [why (:log-failed run)]
        (log/warn "Cannot keep the step's output; no live view:" why))
      (when (and (:unreadable? run) (= :ok (:process run)))
        (log/warn "No reply could be read from the harness output"
                  (if (:log-failed run) "" (str "in " out-file))))
      run)))

(defn- launch-all!
  "Run every member's process, together when there is more than one; their
  outcomes, in member order."
  [ctx plans]
  (if (= 1 (count plans))
    [(launch-member! ctx (first plans))]
    (->> plans (mapv #(future (launch-member! ctx %))) (mapv deref))))

(declare entry-status)

(defn- run-attempt!
  "One attempt of a group (one step, or concurrent steps): pre-snapshot, the
  agents, post-snapshot, violations, restore when needed, then append each
  member's attempt to the record. The record is written after the restore so a
  tampering agent cannot roll back the runner's own entry. The agents run in
  work-dir (a run worktree, or the project root); in a worktree run the
  runner's state and the main checkout are watched too. Concurrent members
  share one snapshot pair: a change cannot be attributed to one of them, so
  each is held to its own :writes and all are rolled back together. Returns
  the entries, in member order."
  [{:keys [root dir store eid log-id work-dir eb writes worktree? timetable pipeline-name config]
    :as ctx}
   members n contexts record]
  (let [_ (when (check-stop! ctx) (stopped!))
        intervals (mapv #(state/open-interval! store eid (first %)) members)
        contexts (mapv #(assoc %1 :findings (:findings %2)) contexts intervals)
        plans   (mapv (fn [member context {:keys [interval]}]
                        (let [{:keys [i step] :as plan} (prepare-member! ctx member context)
                              base (io/file dir "logs" log-id (str "step-" i "." interval))
                              agent? (not (pipeline/command-step? step))]
                          (assoc plan
                                 :plugin (when agent? (:plugin config))
                                 :translate (when agent? (plugins/translator config))
                                 :out-file (str base ".out")
                                 :err-file (str base ".err"))))
                      members contexts intervals)
        ;; Before the watch snapshot, so the entries are not seen as a change.
        _       (doseq [{:keys [i plugin out-file err-file]} plans]
                  (append! record {:entry :step-log :step i :plugin plugin
                                   :out out-file :err err-file}))
        watch   #(when worktree? (git/watch-snapshot root eb))
        before  (git/snapshot work-dir)
        wbefore (watch)
        gbefore (git/git-dir-hashes root)
        runs    (launch-all! ctx plans)
        ;; Nothing is judged once a stop is asked for, whatever the exit codes:
        ;; an agent that handles Ctrl+C may exit 0 half done. Ctrl+C reaches
        ;; the agents and this process together, so give the shutdown a moment
        ;; to show, longer before judging a failure.
        _       (when (or (check-stop! ctx)
                          (harness/stop-requested?
                           (:stop ctx) (if (every? #(= :ok (:process %)) runs) 200 1000)))
                  (stopped!))
        after   (git/snapshot work-dir)
        wafter  (watch)
        gafter  (git/git-dir-hashes root)
        changed (git/changed-paths work-dir before after)
        tree-changes (fn [k] (when worktree?
                               (git/changed-paths root {:tree (k wbefore)} {:tree (k wafter)})))
        state-changed (tree-changes :state)
        main-changed  (tree-changes :main)
        watcher (pipeline/watcher-violations
                 {:state-changed state-changed
                  :main-changed main-changed
                  :git-dir-before gbefore :git-dir-after gafter})
        judged  (mapv (fn [{:keys [agent artifact]} run]
                        (let [parsed (pipeline/parse-agent-output (:out run))]
                          {:parsed parsed
                           :missing-artifact (when (and artifact (= :ok (:process run))
                                                        (not (.exists (io/file work-dir artifact))))
                                               artifact)
                           :violations (into (cond->> (pipeline/step-violations agent before after changed parsed)
                                               ;; Nothing was read, so there is nothing to
                                               ;; call malformed or to retry.
                                               (:unreadable? run) (remove #(= :malformed-output (:violation %)))
                                               ;; An agent that crashed, timed out or never started
                                               ;; changed nothing because it failed: :no-work would
                                               ;; hide that failure behind a retry.
                                               (not= :ok (:process run)) (remove #(= :no-work (:violation %))))
                                             watcher)}))
                      plans runs)
        retryable? (boolean (some (fn [{:keys [violations]}]
                                    (some (complement pipeline/stop-violation?) violations))
                                  judged))
        _ (when retryable?
            (git/restore! work-dir before after)
            (when (seq state-changed)
              (git/restore-tree! root (:state wbefore) (:state wafter)))
            (when (seq main-changed)
              (save-main-rollback! dir log-id n (git/diff-trees root (:main wbefore) (:main wafter)))
              (git/restore-tree! root (:main wbefore) (:main wafter))))
        recreated (ensure-dirs! work-dir writes)
        trees   {:before (git/dir-trees work-dir before writes)
                 :after  (git/dir-trees work-dir after writes)}
        entries (mapv
                 (fn [{:keys [i step command launch-error capture]} run
                      {:keys [parsed missing-artifact violations]}]
                   (merge run
                          {:entry :attempt :step i :agent (pipeline/step-label step) :attempt n
                           :argv (:argv command) :stdin (:stdin command)
                           :before before :after after :changed changed
                           :writes-trees trees
                           :recreated-dirs recreated
                           :missing-artifact missing-artifact
                           :log (when (and capture (not launch-error))
                                  (write-step-log! dir log-id i (pipeline/capture-text capture run)))
                           :verdict (pipeline/step-verdict step (assoc run :missing-artifact missing-artifact) parsed)
                           :violations violations
                           :restored? retryable?
                           :stopped? (boolean (some pipeline/stop-violation? violations))
                           :needs-outside-jurisdiction
                           (get-in parsed [:output :needs-outside-jurisdiction] [])}))
                 plans runs judged)]
    (let [entries (mapv (fn [[_ step] entry interval]
                          (let [entry (assoc entry :interval (:interval interval))]
                            (assoc entry :step-status (entry-status step entry))))
                        members entries intervals)
          steps (get-in timetable [:pipelines pipeline-name :steps])]
      (doseq [entry entries]
        (state/complete-interval! store eid steps entry)
        (append! record entry))
      entries)))

(defn- entry-status
  "Calculate how one attempt ended: :violations, :redirect, :ok or :step-failed."
  [step entry]
  (cond
    (seq (:violations entry))
    :violations

    (and (pipeline/verdict-trips? step (:verdict entry))
         (or (pipeline/command-step? step) (pipeline/step-continues? entry)))
    :redirect

    (pipeline/step-continues? entry) :ok
    :else :step-failed))

(def ^:private status-priority {:violations 0 :step-failed 1 :redirect 2 :ok 3})

(defn- settled
  "Calculate a group's result: its most serious member entry, with the group's
  :step-status, retaining all member results for feedback and routing."
  [statuses entries]
  (let [[entry status] (first (sort-by (comp status-priority second)
                                       (map vector entries statuses)))]
    (assoc entry :step-status status :members entries)))

(defn- run-step!
  "Run a group of steps, retrying it after a rollback while violations persist
  and the least tolerant member's retry bound allows. A violation outside the
  worktree stops the run at once. Pending feedback is attached to each member's
  interval on every attempt. Returns the most serious member's last attempt
  with :step-status and all :members retained for routing."
  [ctx members record context]
  (let [agents (mapv (fn [[_ step]] (get-in (:timetable ctx) [:agents (:agent step)])) members)
        bound  (apply min (map (fn [[_ step] agent]
                                 (if (pipeline/command-step? step) ; nothing to tell a command
                                   0
                                   (or (:max-violation-retries agent)
                                       pipeline/default-max-violation-retries)))
                               members agents))]
    (loop [n 0 contexts (vec (repeat (count members) context))]
      (let [entries (run-attempt! ctx members n contexts record)]
        (if (and (< n bound)
                 (not-any? :stopped? entries)
                 (some (comp seq :violations) entries))
          (recur (inc n) (mapv (fn [entry agent]
                                 {:violations (:violations entry) :writes (:writes agent)})
                               entries agents))
          (settled (map (fn [[_ step] entry] (entry-status step entry)) members entries)
                   entries))))))

(defn- announce!
  "Log a stage event at info, keeping the progress line clear of the log output
  and redrawing it afterwards when there is an event to show."
  [{:keys [progress]} message event]
  (let [{:keys [clear! draw!]} (or progress progress/silent)]
    (clear!)
    (log/info message)
    (when event (draw! event))))

(defn- redirect-findings
  "Calculate the findings that sent the run back, as a vector: the verdict of
  the member step `source`, one finding per element of a sequential verdict."
  [members source]
  (let [verdict (:verdict (first (filter #(= source (:step %)) members)))]
    (cond (nil? verdict) [] (sequential? verdict) (vec verdict) :else [verdict])))

(defn- run-stage!
  "Run a group of steps, announcing its start and end."
  [ctx members record total context]
  (let [agent (keyword (str/join "+" (map (comp name pipeline/step-label second) members)))
        event #(hash-map :index (ffirst members) :total total :agent agent :phase %)]
    (announce! ctx (pipeline/stage-started-message (ffirst members) total agent) (event :running))
    (append! record {:entry :stage-start :steps (mapv first members)})
    (let [entry (run-step! ctx members record context)
          status (:step-status entry)]
      (announce! ctx (pipeline/stage-finished-message (ffirst members) total agent status)
                 (when (= :ok status) (event :done)))
      entry)))

(defn- maintain!
  "Collect superseded state nodes at a safe point: the run lock is held and no
  agent is mid-write. A failure is logged and never fails the run."
  [store opts]
  (let [{:keys [status removed kind]} (state/maintain! store opts)]
    (case status
      :collected (log/info (str "state maintenance removed " removed " superseded nodes"))
      :failed (log/warn (str "state maintenance failed (" (name kind) "); it will retry later"))
      nil)))
(defn- finish!
  "Record how the run ended in the state store, then in the run record."
  [{:keys [store eid]} record status steps step-index worktree]
  (state/finish-run! store eid status)
  (maintain! store {:force? true})
  (append! record (cond-> {:entry :terminal :status status :step step-index}
                    worktree (assoc :worktree worktree)))
  (cond-> {:status status :step step-index :steps steps :record (str record)}
    worktree (assoc :worktree worktree)))

(defn- complete-stage!
  "Commit a finished stage and the cursor that moves past it in one
  transaction, before anything else is written about it."
  [{:keys [store eid fingerprints]} g entering entry cursor]
  (state/record-stage! store eid
                       {:group g :fingerprint (get fingerprints g) :entering entering
                        :after-tree (get-in entry [:after :tree])}
                       cursor)
  (maintain! store {}))

(defn- base-head
  "The commit a worktree run's branch started from: the saved run's when it is
  resumed or restarted (nil for one saved before stages were committed, which
  then commits nothing), else where the new branch is now."
  [{:keys [saved]} work-dir]
  (if saved (:baseline-head saved) (git/head work-dir)))

(defn- commit-stage!
  "Commit a finished stage's changes on a worktree run's branch, unsigned, so a
  later stage can never lose them. The runner's own .switchfield/ is not part
  of the work."
  [{:keys [work-dir base-head run-id]} g entry]
  (when base-head
    (when-let [paths (seq (remove #(str/starts-with? % ".switchfield/") (:changed entry)))]
      (git/commit-paths! work-dir paths
                         (str "switchfield: stage " (inc g) " (" (name (:agent entry)) ") of run " run-id)))))

(defn- begin-state!
  "Open this invocation's run in the state store: the saved run when resuming, else a
  new one (a restart supersedes the saved run, keeping its history). Returns
  the entity id."
  [{:keys [store run-id worktree? saved saved-run restart? generation base-head]} baseline-tree]
  (if (and saved (not restart?))
    (:eid saved)
    (let [eid (state/begin-run! store {:run-id run-id :generation generation
                                     :worktree? worktree? :baseline-tree baseline-tree
                                     :baseline-head base-head})]
      (when saved-run (state/finish-run! store (:eid saved-run) :superseded))
      eid)))

(defn- reconcile!
  "Make the work dir match what the saved state says it should be before
  anything is dispatched: the last kept stage's output when resuming, the
  run's baseline when restarting. Scoped to the work dir."
  [{:keys [saved plan restart? run-id base-head]} work-dir]
  (cond
    plan
    (git/reset-to-tree! work-dir (:restore-to plan))

    (and saved restart? (= run-id (:run-id saved)))
    (do (when base-head (git/reset-head! work-dir base-head))
        (git/reset-to-tree! work-dir (:baseline-tree saved)))))

(defn- execute!
  [{:keys [dir store root timetable pipeline-name spec writes run-id worktree? plan saved restart?
           generation]
    :as ctx}]
  (let [wt       (when worktree? (setup-worktree! ctx))
        work-dir (if wt (:path wt) root)
        base     (when wt (base-head ctx work-dir))
        wt       (cond-> wt base (assoc :base base))
        ctx      (assoc ctx :work-dir work-dir :base-head base)
        _        (reconcile! ctx work-dir)
        ;; After any restore, which could remove it, and before the baselines.
        _        (ensure-state-gitignore! root)
        created  (ensure-dirs! work-dir writes)
        ctx      (assoc ctx :eid (begin-state! ctx (:tree (git/snapshot work-dir))))
        record   (io/file dir "runs" (str run-id ".edn"))
        steps    (get-in timetable [:pipelines pipeline-name :steps])
        groups   (pipeline/step-groups steps)
        start    (if plan (:state plan) {:g 0 :redirects {} :context {} :feedback []})]
    (state/restore-feedback! store (:eid ctx) (:feedback start))
    (io/make-parents record)
    (append! record (cond-> {:entry :header :pipeline pipeline-name
                             :writes writes :created-dirs created
                             :spec-path (:path spec)
                             :spec-sha256 (sha256 (:contents spec))
                             :timetable-sha256 (sha256 (pr-str (pipeline/canonical timetable)))}
                      wt (assoc :worktree wt)
                      plan (assoc :resumed? true :skipped-stages (pipeline/skipped-stages (:kept plan) (:g start)))
                      (and saved restart? (= run-id (:run-id saved)))
                      (assoc :restarted? true :generation generation)))
    (loop [g (:g start) done [] redirects (:redirects start) pending (:feedback start)]
      (if (= g (count groups))
        (finish! ctx record :success done nil wt)
        (let [members  (mapv #(vector % (nth steps %)) (nth groups g))
              entering {:g g :redirects redirects :context {} :feedback pending}
              entry    (run-stage! ctx members record (count steps) {})
              _        (when (displaced? ctx) (stopped!))
              pending  (state/pending-findings store (:eid ctx))
              done     (conj done entry)
              i        (:step entry)
              _        (when (#{:ok :redirect} (:step-status entry)) (commit-stage! ctx g entry))]
          (case (:step-status entry)
            :ok (do (complete-stage! ctx g entering entry
                                     {:g (inc g) :redirects redirects :context {} :feedback pending})
                    (recur (inc g) done redirects pending))
            :redirect
            (let [{:keys [exhausted target redirects sources]}
                  (feedback/routing steps redirects (:members entry))]
              (if (some? exhausted)
                (finish! ctx record :review-failed done exhausted wt)
                (let [next-g (pipeline/group-index groups target)]
                  (complete-stage! ctx g entering entry
                                   {:g next-g :redirects redirects :context {} :feedback pending})
                  (doseq [source sources]
                    (append! record {:entry :redirect :from source :to target
                                     :count (get redirects source)
                                     :findings (redirect-findings (:members entry) source)}))
                  (recur next-g done redirects pending))))
            (finish! ctx record (:step-status entry) done i wt)))))))

(defn- stage-fingerprints
  "Calculate {group hash}: what each group's saved result depends on right now."
  [{:keys [timetable pipeline-name spec prompt-texts]}]
  (let [steps  (get-in timetable [:pipelines pipeline-name :steps])
        inputs {:timetable timetable :prompt-texts prompt-texts
                :spec-sha256 (sha256 (:contents spec))}]
    (into {} (map-indexed (fn [g indexes]
                            [g (sha256 (pr-str (pipeline/stage-fingerprint inputs steps indexes)))]))
          (pipeline/step-groups steps))))

(defn- reconcile-inputs
  "What git still has of a saved run's trees, next to what each group's
  fingerprint is now."
  [root ctx saved]
  {:fingerprints (stage-fingerprints ctx)
   :existing-trees (set (filter #(git/tree-exists? root %)
                                (cons (:baseline-tree saved) (map :after-tree (:stages saved)))))})

(defn- prepare
  "Read the saved run and calculate the run's context and problems. Call only
  while holding the run lock: the resume read is authoritative only then."
  [{:keys [dir root branch timetable pipeline-name store] :as ctx}]
  (let [writes   (pipeline/writes-list timetable pipeline-name)
        saved    (when dir (state/unfinished-run store))
        restart? (boolean (:restart? ctx))
        adopt?   (boolean (and saved (or (not restart?)
                                         (= (boolean (:worktree? ctx)) (boolean (:worktree? saved))))))
        run-id   (if adopt? (:run-id saved) (or (:run-id ctx) (generate-run-id)))
        eb       (when branch (pipeline/encode-branch branch))
        probe?   (and (:worktree? ctx) root eb)
        ctx      (assoc ctx
                        :skill-homes (atom #{})
                        :writes writes :run-id run-id :eb eb :restart? restart?
                        :saved-run saved
                        :saved (when adopt? saved)
                        :generation (if (and adopt? restart?) (inc (:generation saved)) 0)
                        :log-id (if (and adopt? restart?)
                                  (str run-id "-g" (inc (:generation saved)))
                                  run-id)
                        :writes-fs (if root (inspect-writes root writes) {})
                        :prompt-texts (if dir (read-prompts (or (:timetable-dirs ctx) [dir]) timetable pipeline-name) {})
                        :facts (when dir (readiness-facts root (or (:timetable-dirs ctx) [dir]) timetable pipeline-name))
                        :dirty-paths (when probe? (git/dirty-paths root))
                        :worktree-facts (when probe? (worktree-facts root eb run-id)))
        ctx      (assoc ctx :fingerprints (stage-fingerprints ctx))
        plan     (when (and adopt? (not restart?))
                   (pipeline/resume-plan saved (reconcile-inputs root ctx saved)))
        ctx      (assoc ctx :plan plan)]
    (assoc ctx :problems (pipeline/pipeline-problems (assoc ctx :resume-plan plan)))))

(defn run-pipeline!
  "Run the named pipeline sequentially, or continue its branch's unfinished run
  (any run that did not succeed) after checking its saved state against the
  work dir; :restart? starts over from the first step instead, cleaning the
  run's work dir and keeping the history. ctx: :config :timetable
  :pipeline-name :spec {:path :contents} :root (repo top level) :branch
  :dir (the branch's state directory), :timetable-dirs (where prompt files
  are read from, lowest precedence first; defaults to [dir]) :force-unlock?
  :restart?, and for worktree runs :worktree? :allow-dirty?. A new run's id is
  generated, or taken from :run-id.
  The run lock is taken first and the saved run is read under it, so no agent
  or worktree change, and no authoritative resume read, precedes ownership.
  A stop-file, Ctrl+C or kill stops it (see with-stopping).
  Returns {:status :success|:step-failed|:violations|:stopped|:ownership-lost ...} or
  {:status :problems :problems [...]} before anything has run."
  [{:keys [dir force-unlock?] :as ctx}]
  (let [store (state/configured-store (:config ctx) dir)
        _ (state/check-legacy! dir)      ; before the lock, before anything is created
        {:keys [lock problem]} (acquire-lock! dir force-unlock?)]
    (if problem
      {:status :problems :problems [problem]}
      (let [pg-lock (try (state/run-lock! store)
                         (catch Throwable t (.delete ^File lock) (throw t)))
            lock-data (read-lock lock)
            ;; Never delete a lock file that another runner has since taken.
            release! (fn [] (state/release-run-lock! pg-lock)
                       (when (= lock-data (read-lock lock)) (.delete ^File lock)))]
        (if (= {:held? false} pg-lock)
          (do (.delete ^File lock)
              {:status :problems
               :problems [{:problem :run-in-progress :lock {}
                           :message "another run holds this scope's PostgreSQL run lock"}]})
          (let [ctx (try (prepare (assoc ctx :store store :pg-lock pg-lock
                                        :run-lock lock :lock-data lock-data))
                         (catch Throwable t (release!) (throw t)))
                ;; Ownership epoch: bumped once the run is known to proceed; every publish checks it.
                ctx (if (seq (:problems ctx))
                      ctx
                      (try (update ctx :store state/acquire-epoch!)
                           (catch Throwable t (release!) (throw t))))]
            (if (seq (:problems ctx))
              (do (release!)
                  {:status :problems :problems (:problems ctx)})
              (with-stopping ctx
                (fn []
                  (try (let [decl (plugins/skills-declaration (:config ctx))]
                         (doseq [home @(:skill-homes ctx)]
                           (remove-run-skills! home decl (:run-id ctx))))
                       (finally (release!))))
                execute!))))))))
