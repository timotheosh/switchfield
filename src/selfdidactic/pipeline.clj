(ns selfdidactic.pipeline
  "Calculations for running a pipeline: validation as data, prompt
  composition, jurisdiction and output checks. Nothing here touches the
  filesystem, git or processes; selfdidactic.runner performs those actions."
  (:require [clojure.edn :as edn]
            [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [selfdidactic.git :as git]
            [selfdidactic.harness :as harness]
            [selfdidactic.plugins :as plugins]))

(def max-argv-bytes
  "Linux caps one argv string (MAX_ARG_STRLEN) at 128 KiB."
  (* 128 1024))

(def default-timeout-ms (* 30 60 1000))

(def default-max-violation-retries 2)

(def step-keys #{:agent :command :timeout-ms :verdict :redirect})

(def streams #{:stdout :stderr :both})

(defn stream?
  "An :artifact that names output to capture, not a file that must exist."
  [artifact]
  (contains? streams artifact))

(def default-capture-max -8000)

(defn capture-text
  "Calculate the text a :capture setting selects from a run's result."
  [capture {:keys [out err]}]
  (case capture :stdout out :stderr err :both out nil))

(defn clip-output
  "Calculate s clipped to n characters: the first n when n is positive, the
  last |n| when negative (a failure is usually at the end)."
  [s n]
  (let [c (count s) k (abs n)]
    (cond (<= c k) s
          (pos? n) (subs s 0 k)
          :else    (subs s (- c k)))))

(def agent-step-keys #{:agent :verdict :redirect :concurrent})

(def default-max-redirects 2)

(defn command-step?
  "A step with :command runs that argv directly instead of an agent."
  [step]
  (contains? step :command))

(defn step-label
  "Calculate the name a step goes by in logs and the run record."
  [step]
  (or (:agent step) :command))

;; -- Concurrent steps ---------------------------------------------------

(defn step-groups
  "Calculate the groups of step indexes that run together: a maximal run of
  adjacent :concurrent steps is one group, every other step is its own."
  [steps]
  (->> (map-indexed vector steps)
       (partition-by (fn [[i step]] (if (:concurrent step) :concurrent i)))
       (mapv #(mapv first %))))

(defn group-index
  "Calculate the index of the group that holds step i."
  [groups i]
  (first (keep-indexed (fn [g indexes] (when (some #{i} indexes) g)) groups)))

(defn concurrent-problems
  "Calculate the problems of a :concurrent step. Concurrent agents share one
  working tree, so a change cannot be attributed to one of them: none may
  write. Redirects targeting a member replay the whole group."
  [timetable i step]
  (when (:concurrent step)
    (let [writes (get-in timetable [:agents (:agent step) :writes])]
      (when (seq writes)
        [{:problem :concurrent-writes :step i :agent (:agent step) :writes writes}]))))

;; -- Branch directory ---------------------------------------------------

(defn encode-branch
  "Calculate an injective directory name for a branch: `%` then `/` are
  percent-encoded, so feat/a-b and feat-a/b never collide."
  [branch]
  (-> branch (str/replace "%" "%25") (str/replace "/" "%2F")))

(defn timetable-dir
  "Calculate the per-branch directory that holds run state (lock, runs/, logs/, db/)
  and the branch's timetable overrides."
  [root branch]
  (str root "/.switchfield/" (encode-branch branch)))

(defn timetable-dirs
  "Calculate the directories a branch's timetable is read from, lowest
  precedence first: the repo-wide .switchfield/, then the branch's own."
  [root branch]
  [(str root "/.switchfield") (timetable-dir root branch)])

;; -- Run worktrees ------------------------------------------------------

(def worktrees-dir
  "The directory under .switchfield/ that holds run worktrees; a branch whose
  encoded name equals it would collide."
  "worktrees")

(defn worktree-name
  "Calculate the worktree directory name for a run."
  [encoded-branch run-id]
  (str encoded-branch "-" run-id))

(defn worktree-branch
  "Calculate the git branch a run's worktree is created on."
  [encoded-branch run-id]
  (str "switchfield/" encoded-branch "/" run-id))

(defn worktree-problems
  "Calculate the problems that stop a worktree run from being set up. ctx:
  :worktree? :branch :allow-dirty? :dirty-paths and :worktree-facts
  ({:registered? :dir-exists? :branch-exists? :ref-conflicts}). A worktree that
  is already registered is re-used, so it skips the conflict and dirty checks."
  [{:keys [worktree? branch allow-dirty? dirty-paths worktree-facts]}]
  (when worktree?
    (let [{:keys [registered? dir-exists? branch-exists? ref-conflicts]} worktree-facts]
      (concat
       (when (and branch (= worktrees-dir (encode-branch branch)))
         [{:problem :reserved-branch-name :branch branch}])
       (when-not registered?
         (concat
          (when dir-exists?
            [{:problem :worktree-conflict :reason :unregistered-directory}])
          (when branch-exists?
            [{:problem :worktree-conflict :reason :branch-without-worktree}])
          (for [r ref-conflicts]
            {:problem :worktree-conflict :reason :ref-conflict :ref r})))
       (when (and (seq dirty-paths) (not allow-dirty?) (not registered?))
         [{:problem :dirty-checkout :paths (vec dirty-paths)}])))))

(declare canonical)

;; -- Resuming a run -------------------------------------------------------

(defn stage-fingerprint
  "Calculate everything a stage's result depends on, as data: its steps, their
  agents and harnesses, the prompt texts they use, and the specification hash.
  A saved stage may be skipped only while this is unchanged."
  [{:keys [timetable prompt-texts spec-sha256]} steps indexes]
  (let [members (map #(nth steps %) indexes)
        agents  (distinct (keep :agent members))]
    (canonical
     {:steps    (vec members)
      :agents   (select-keys (:agents timetable) agents)
      :harnesses (select-keys (:harnesses timetable)
                              (keep #(get-in timetable [:agents % :harness]) agents))
      :prompts  (select-keys prompt-texts (keep #(get-in timetable [:agents % :prompt]) agents))
      :spec     spec-sha256})))

(defn resume-plan
  "Calculate how to continue a saved run. `saved`: :baseline-tree :cursor and
  :stages in completion order, each {:group :fingerprint :entering :after-tree}.
  `current`: :fingerprints (the hash of each group now) and :existing-trees
  (the saved trees git still has). A saved stage is kept only when its
  fingerprint still matches and its recorded output tree still exists; the
  first stage that fails either test is run again, with everything after it.
  Returns :state (the loop state to continue from), :kept (the groups
  skipped), :restore-to (the tree the work dir must have before anything is
  dispatched) and :problems."
  [{:keys [baseline-tree cursor stages]} {:keys [fingerprints existing-trees]}]
  (let [kept    (vec (take-while (fn [{:keys [group fingerprint after-tree]}]
                                   (and (= fingerprint (get fingerprints group))
                                        (contains? existing-trees after-tree)))
                                 stages))
        redo    (nth stages (count kept) nil)
        restore (if (seq kept) (:after-tree (peek kept)) baseline-tree)]
    {:state      (if redo (:entering redo) cursor)
     :kept       (mapv :group kept)
     :restore-to restore
     :problems   (when-not (contains? existing-trees restore)
                   [{:problem :saved-state-lost :tree restore
                     :message "git no longer has the saved work; restart with --restart"}])}))

(defn skipped-stages
  "Calculate the groups a resumed run does not dispatch: the kept ones before
  the group it continues from. A kept group at or after it (a reviewer that
  redirected back, say) runs again."
  [kept g]
  (filterv #(< % g) kept))

(defn resume-problems
  "Calculate the problems of picking up a saved run: it must have run in the
  same mode (a worktree or in place) unless it is being restarted."
  [{:keys [saved-run worktree? restart?]}]
  (when (and saved-run (not restart?)
             (not= (boolean worktree?) (boolean (:worktree? saved-run))))
    [{:problem :run-mode-mismatch :worktree? (boolean (:worktree? saved-run))
      :message "the unfinished run used the other mode; rerun with the same mode, or --restart"}]))

;; -- Prompt composition -------------------------------------------------

(defn render-context
  "Calculate the prompt section for a step's context, or nil when empty. The
  context carries violations of a rejected attempt and review findings attached
  to this interval, with their source reviewers."
  [{:keys [violations writes verdict from findings]}]
  (let [rolled-back
        (when (seq violations)
          (str "## Previous attempt rolled back\n\n"
               "Your previous attempt was rolled back because it broke your "
               "jurisdiction:\n"
               (str/join "\n" (map #(str "- " (pr-str %)) violations))
               "\n\nYou may write only under: " (str/join ", " (map pr-str writes))
               ". Nothing else is allowed, including git operations, "
               ".switchfield/ and any file outside your working directory. If the work needs a change outside your "
               "jurisdiction, do not make it; end your output with an ```edn "
               "block containing {:needs-outside-jurisdiction [{:path \"..\" "
               ":problem \"..\" :evidence \"..\"}]}."))
        redirected
        (when (some? verdict)
          (str "## Verdict from " (pr-str from) "\n\n"
               "A later step rejected the work and sent the run back to you. "
               "Address this verdict:\n\n" (pr-str verdict)))
        feedback
        (when (seq findings)
          (str "## Pending review findings\n\n"
               "Earlier repairs may have changed the work. Check whether each finding still applies.\n\n"
               (str/join "\n\n"
                         (map (fn [{:keys [from source value]}]
                                (str "### Verdict from " (pr-str from)
                                     " (review interval " source ")\n\n" (pr-str value)))
                              findings))))]
    (not-empty (str/join "\n\n" (remove nil? [rolled-back redirected feedback])))))

(defn jurisdiction-text
  "Calculate the prompt section that says where an agent may write: only under
  `writes` (nothing when empty) in its working directory `work-dir` (nil when
  not known yet)."
  [work-dir writes]
  (str "## Where you may write\n\n"
       (when work-dir (str "Your working directory is " work-dir ". "))
       (if (seq writes)
         (str "You may create or change files only under: "
              (str/join ", " (map #(str "`" % "`") writes)) " (relative to it). ")
         "You may not create or change any file in this step. ")
       "Everything else is off limits: other paths, `.switchfield/`, any git command "
       "that changes state (commit, stage, reset, switch branches), and any "
       "location outside your working directory, such as the main checkout of this "
       "repository. Reading is always fine, including git log, diff and status. A change outside your jurisdiction is undone and "
       "you are asked to try again."))

(def finding-fields
  "Required string fields and their descriptions, shared by validation and prompts."
  [[:problem "what is wrong"]
   [:evidence "file and line, a failing input, test output, or specification passage"]
   [:justification "why it matters"]
   [:required-outcome "what must be true after the fix"]])

(defn findings-format-text
  "Calculate the output instructions from the findings definition."
  []
  (str "## Required output format\n\n"
       "Finish your reply with a single fenced block (language `edn`) holding a map. "
       "Use {:findings []} when you found nothing. Otherwise, :findings must be a vector "
       "of maps with all the following fields; every field value must be a string:\n\n"
       "```edn\n{:findings [{"
       (str/join "\n             "
                 (map (fn [[field description]] (str field " " (pr-str description)))
                      finding-fields))
       "}]}\n```"))

(defn compose-prompt
  "Calculate the prompt text for one step attempt."
  [{:keys [prompt-text spec context work-dir writes expects]}]
  (str/join "\n\n"
            (remove nil? [prompt-text
                          (str "## Specification (" (:path spec) ")\n\n"
                               (:contents spec))
                          (jurisdiction-text work-dir writes)
                          (render-context context)
                          (when (= :findings expects) (findings-format-text))])))

(defn step-command
  "Calculate {:command {:argv :stdin}} for a step, or {:problem ...} when the
  plugin rejects it (e.g. skills opencode cannot take). Never throws."
  [{:keys [config timetable prompt-texts spec work-dir run-id]} i step context]
  (let [agent   (get-in timetable [:agents (:agent step)])
        harness (-> (get-in timetable [:harnesses (:harness agent)])
                    (update :command harness/expand-home (System/getProperty "user.home")))
        text    (get-in prompt-texts [(:prompt agent) :text])]
    (try
      {:command (plugins/step-command!
                 config harness (:agent step) agent
                 (compose-prompt {:prompt-text text :spec spec :context context
                                  :work-dir work-dir :writes (:writes agent)
                                  :expects (:expects agent)})
                 run-id)}
      (catch clojure.lang.ExceptionInfo e
        {:problem {:problem :command :step i :message (str (:agent step) " on harness "
                                                           (:harness agent) ": " (.getMessage e))}}))))

;; -- Verdicts and redirects ---------------------------------------------

(defn- not-empty? [v]
  (cond (nil? v) false
        (or (coll? v) (string? v)) (boolean (seq v))
        :else true))

(def verdict-fns
  "The predicates a :redirect may name. A whitelist: the timetable is data and
  is never evaluated."
  {'not-empty? not-empty? 'some? some?})

(defn- unquote-sym [x]
  (if (and (seq? x) (= 'quote (first x))) (second x) x))

(defn redirect-verdict-fn
  "Calculate the predicate symbol of a step's :redirect (default not-empty?)."
  [step]
  (unquote-sym (get-in step [:redirect :verdict] 'not-empty?)))

(defn redirect-max [step]
  (get-in step [:redirect :max] default-max-redirects))

(def default-verdict-key :findings)

(defn step-verdict
  "Calculate the verdict of one attempt: for a command step the failure
  ({:exit-code n} or {:missing-artifact path}), nil on success; for an agent
  step its :verdict key of the parsed output (default :findings). nil is no verdict. A
  timeout or launch failure is a step failure, not a verdict."
  [step {:keys [process exit-code missing-artifact] :as run} parsed]
  (if (command-step? step)
    (let [{:keys [artifact capture-max]} (:command step)
          v (cond (= :crashed process) {:exit-code exit-code}
                  missing-artifact {:missing-artifact missing-artifact})]
      (cond-> v
        (and v (stream? artifact))
        (assoc :output (clip-output (capture-text artifact run)
                                    (or capture-max default-capture-max)))))
    (get (:output parsed) (get step :verdict default-verdict-key))))

(defn verdict-trips?
  "A step redirects when it has a :redirect and its predicate holds."
  [step verdict]
  (boolean (when (:redirect step)
             ((get verdict-fns (redirect-verdict-fn step)) verdict))))

(defn redirect-target
  "Calculate the index of the nearest step before `i` run by the redirect's
  agent, or nil."
  [steps i step]
  (let [agent (get-in step [:redirect :agent])]
    (last (filter #(= agent (:agent (nth steps %))) (range i)))))

(defn redirect-problems
  "Calculate the problems of one step's :verdict and :redirect."
  [steps i step]
  (let [r (:redirect step)]
    (concat
     (when (and (contains? step :verdict) (not (command-step? step))
                (not (keyword? (:verdict step))))
       [{:problem :bad-verdict-key :step i :verdict (:verdict step)}])
     (when (contains? step :redirect)
       (if-not (and (map? r) (every? #{:agent :verdict :max} (keys r)))
         [{:problem :bad-redirect :step i :redirect r}]
         (concat
          (when-not (redirect-target steps i step)
            [{:problem :unknown-redirect-agent :step i :agent (:agent r)}])
          (when-not (contains? verdict-fns (redirect-verdict-fn step))
            [{:problem :bad-verdict-fn :step i :verdict (:verdict r)}])
          (when (and (contains? r :max) (not (pos-int? (:max r))))
            [{:problem :bad-redirect-max :step i :max (:max r)}])))))))

;; -- Writes list --------------------------------------------------------

(defn writes-list
  "Calculate the directory prefixes the pipeline's agents may write: the
  sorted, distinct :writes of every agent a step uses. Known before anything
  runs, so directories can be created and protected ahead of time."
  [timetable pipeline-name]
  (->> (get-in timetable [:pipelines pipeline-name :steps])
       (keep :agent)
       distinct
       (mapcat #(get-in timetable [:agents % :writes]))
       distinct
       sort
       vec))

;; -- Problems as data ---------------------------------------------------

(defn- prefix-problem [agent-name prefix]
  (when (or (not (str/ends-with? prefix "/"))
            (str/starts-with? prefix "/")
            (str/includes? prefix "..")
            (str/starts-with? prefix ".switchfield"))
    {:problem :bad-writes-prefix :agent agent-name :prefix prefix}))

(defn- overlaps? [a b]
  (or (str/starts-with? a b) (str/starts-with? b a)))

(defn overlapping-writes
  "Calculate the problems for different agents whose :writes prefixes overlap."
  [agents]
  (let [v (vec (sort-by (comp str key) agents))]
    (for [i (range (count v))
          j (range (inc i) (count v))
          :let [[n1 a1] (v i) [n2 a2] (v j)]
          p1 (:writes a1)
          p2 (:writes a2)
          :when (overlaps? p1 p2)]
      {:problem :overlapping-writes :agents [n1 n2] :prefixes [p1 p2]})))

(defn- agent-reference-problems [timetable prompt-texts i step]
  (let [agent-name (:agent step)
        agent      (get-in timetable [:agents agent-name])
        prompt     (:prompt agent)]
    (concat
     (for [k (keys step) :when (not (agent-step-keys k))]
       {:problem :unsupported-step-key :step i :key k})
     (when-not agent
       [{:problem :unknown-agent :step i :agent agent-name}])
     (when (and agent (not (get-in timetable [:harnesses (:harness agent)])))
       [{:problem :unknown-harness :step i :harness (:harness agent)}])
     (cond
       (nil? agent) nil
       (nil? prompt)
       [{:problem :missing-prompt :step i :agent agent-name}]
       (not (get-in timetable [:prompts prompt]))
       [{:problem :unknown-prompt :step i :prompt prompt}]
       (:error (get prompt-texts prompt))
       [{:problem :unreadable-prompt :step i :prompt prompt
         :message (:error (get prompt-texts prompt))}]))))

(defn readiness-problems
  "Calculate what would stop step i's agent from finishing. facts, read
  beforehand: {:skill-folders {id bool} :programs {harness bool}}. A fact that
  is absent is not a problem."
  [timetable {:keys [skill-folders programs]} i {agent-name :agent}]
  (when-let [{:keys [harness skills]} (get-in timetable [:agents agent-name])]
    (let [command (get-in timetable [:harnesses harness :command])
          problem (fn [kind extra message]
                    (merge {:problem kind :step i :agent agent-name :message message} extra))]
      (vec
       (concat
        (for [s skills
              :let [who (str "skill " (name s))
                    fix (str " or remove it from agent " (name agent-name))]
              :when (or (not (get-in timetable [:skills s])) (false? (get skill-folders s)))]
          (if (get-in timetable [:skills s])
            (problem :missing-skill-folder {:skill s}
                     (str who " has no folder with a SKILL.md: restore it" fix))
            (problem :unknown-skill {:skill s} (str who " is not defined: define it" fix))))
        (when (false? (get programs harness))
          [(problem :harness-not-found {:harness harness :command command}
                    (str "program " command " was not found: install it or set the command of harness "
                         (name harness)))]))))))

(defn- command-step-problems [i step]
  (let [{:keys [args artifact] :as command} (:command step)]
    (concat
     (for [k (keys step) :when (not (#{:command :timeout-ms :redirect} k))]
       {:problem :unsupported-step-key :step i :key k})
     (when-not (and (map? command) (vector? args) (seq args) (every? string? args))
       [{:problem :bad-command :step i :command command}])
     (for [k (keys (when (map? command) command)) :when (not (#{:args :artifact :capture-max} k))]
       {:problem :unsupported-command-key :step i :key k})
     (when (and (contains? command :artifact)
                (not (or (stream? artifact)
                         (and (string? artifact) (seq artifact)
                              (not (str/starts-with? artifact "/"))
                              (not (str/includes? artifact ".."))))))
       [{:problem :bad-artifact :step i :artifact artifact}])
     (when (and (contains? command :capture-max) (not (and (int? (:capture-max command)) (not (zero? (:capture-max command))))))
       [{:problem :bad-capture-max :step i :capture-max (:capture-max command)}])
     (when (and (contains? step :timeout-ms) (not (pos-int? (:timeout-ms step))))
       [{:problem :bad-timeout :step i :timeout-ms (:timeout-ms step)}]))))

(defn reference-problems
  "Configuration problems shared by runner preflight and the editor preview.
  prompt-texts optionally includes errors from reading prompt files."
  [timetable prompt-texts i step]
  (if (command-step? step)
    (command-step-problems i step)
    (agent-reference-problems timetable prompt-texts i step)))

(defn agent-problems [timetable steps]
  (let [names  (distinct (keep :agent steps))
        agents (into {} (for [n names :let [a (get-in timetable [:agents n])] :when a]
                          [n a]))]
    (concat
     (for [[n a] agents :when (and (:must-change a) (nil? (:writes a)))]
       {:problem :missing-writes :agent n})
     (for [[n a] agents, p (:writes a) :let [prob (prefix-problem n p)] :when prob]
       prob)
     (mapcat (fn [group]
               (when (:concurrent (nth steps (first group)))
                 (overlapping-writes
                  (select-keys agents (keep #(get-in steps [% :agent]) group)))))
             (step-groups steps)))))

(defn- command-problems
  "Calculate the plugin's problems, for steps whose references are sound."
  [ctx i step]
  (let [{:keys [timetable prompt-texts]} ctx]
    (when (and (not (command-step? step))
               (empty? (reference-problems timetable prompt-texts i step)))
      (let [{:keys [command problem]} (step-command ctx i step {})]
        (cond
          problem [problem]
          (and (nil? (:stdin command))
               (> (reduce + (map #(alength (.getBytes ^String % "UTF-8")) (:argv command)))
                  max-argv-bytes))
          [{:problem :argv-too-long :step i}])))))

(defn lock-problem
  "Calculate the problem for a held lock: stale when its holder is a dead
  process on this host, otherwise a run in progress."
  [lock this-host pid-alive?]
  (let [lock (if (map? lock) lock {})]
    (if (and (= this-host (:host lock)) (:pid lock) (not pid-alive?))
      {:problem :stale-lock :lock lock
       :message "holder is not running; remove it with --force-unlock"}
      {:problem :run-in-progress :lock lock})))

(defn pipeline-problems
  "Calculate every problem that makes a pipeline unrunnable, as data (empty
  when runnable). ctx: :config :timetable :pipeline-name :branch :spec
  :prompt-texts, :writes-fs ({prefix :dir|:file|:missing}, what exists on
  disk for each of the writes list), and for a saved run :saved-run
  :restart? and :resume-plan, and :facts (see readiness-problems)."
  [{:keys [timetable pipeline-name branch prompt-texts writes-fs] :as ctx}]
  (let [steps (get-in timetable [:pipelines pipeline-name :steps])]
    (vec
     (concat
      (when-not branch [{:problem :detached-head}])
      (worktree-problems ctx)
      (resume-problems ctx)
      (:problems (:resume-plan ctx))
      (for [[prefix kind] (sort-by key writes-fs) :when (= :file kind)]
        {:problem :writes-not-directory :prefix prefix})
      (if-not steps
        [{:problem :unknown-pipeline :pipeline pipeline-name}]
        (concat
         (mapcat (fn [i step] (reference-problems timetable prompt-texts i step))
                 (range) steps)
         (mapcat (fn [i step] (readiness-problems timetable (:facts ctx) i step)) (range) steps)
         (mapcat (fn [i step] (redirect-problems steps i step)) (range) steps)
         (mapcat (fn [i step] (concurrent-problems timetable i step)) (range) steps)
         (agent-problems timetable steps)
         (mapcat (fn [i step] (command-problems ctx i step)) (range) steps)))))))

;; -- Stage log messages -------------------------------------------------

(defn stage-started-message
  "Calculate the log message for the start of stage `index` of `total`."
  [index total agent]
  (str "stage " (inc index) "/" total " " (name agent) " started"))

(defn stage-finished-message
  "Calculate the log message for the end of a stage; status is its :step-status."
  [index total agent status]
  (str "stage " (inc index) "/" total " " (name agent) " finished: " (name status)))

;; -- Violations ---------------------------------------------------------

(defn jurisdiction-violations
  "Calculate the violations for changed paths outside the writable prefixes."
  [writes changed]
  (vec (for [p changed :when (not-any? #(str/starts-with? p %) writes)]
         {:violation :out-of-jurisdiction :path p})))

(s/def ::problem string?)
(s/def ::evidence string?)
(s/def ::path string?)
(s/def ::finding
  (s/and map? #(every? (fn [[field _]] (string? (get % field))) finding-fields)))
(s/def ::findings (s/coll-of ::finding :kind vector?))
(s/def ::outside (s/keys :req-un [::path ::problem ::evidence]))
(s/def ::needs-outside-jurisdiction (s/coll-of ::outside :kind vector?))

(def ^:private edn-fence #"(?s)```edn\s*\n(.*?)```")

(defn parse-agent-output
  "Calculate {:output map} from the last ```edn block of an agent's stdout
  ({} when it has none), or {:malformed reason} when the block is unreadable."
  [out]
  (if-let [[_ body] (last (re-seq edn-fence out))]
    (try (let [v (edn/read-string body)]
           (if (map? v) {:output v} {:malformed "edn block is not a map"}))
         (catch Exception e {:malformed (.getMessage e)}))
    {:output {}}))

(defn output-violations
  "Calculate the :malformed-output violations of an agent's parsed output."
  [agent {:keys [output malformed]}]
  (let [bad (fn [why] [{:violation :malformed-output :reason why}])]
    (cond
      malformed (bad malformed)
      (and (= :findings (:expects agent))
           (not (s/valid? ::findings (:findings output))))
      (bad (str "expected {:findings [{"
                (str/join " " (map (comp str first) finding-fields)) "}]}"))
      (and (contains? output :needs-outside-jurisdiction)
           (not (s/valid? ::needs-outside-jurisdiction
                          (:needs-outside-jurisdiction output))))
      (bad "invalid :needs-outside-jurisdiction"))))

(defn step-violations
  "Calculate all violations of one step attempt."
  [agent before after changed parsed]
  (vec (concat (when agent (jurisdiction-violations (:writes agent) changed))
               (git/tamper-violations before after)
               (when (and (:must-change agent) (empty? changed))
                 [{:violation :no-work}])
               (when agent (output-violations agent parsed)))))

(def stop-kinds
  "Violations that end the run instead of rolling the step back: a change to
  the shared git directory, where a rollback is meaningless. A change to the
  main checkout is rolled back like any other, the exact paths only, after
  saving what was removed."
  #{:git-dir-modified})

(defn stop-violation? [v] (contains? stop-kinds (:violation v)))

(defn watcher-violations
  "Calculate the violations seen outside the worktree. ctx: :state-changed and
  :main-changed (paths), :git-dir-before and :git-dir-after ({path hash}).
  Changes to the runner's own state are out of jurisdiction like any other
  path and are restored; the others stop the run."
  [{:keys [state-changed main-changed git-dir-before git-dir-after]}]
  (vec (concat
        (for [p state-changed] {:violation :out-of-jurisdiction :path p})
        (for [p main-changed] {:violation :main-checkout-modified :path p})
        (for [p (sort (distinct (concat (keys git-dir-before) (keys git-dir-after))))
              :when (not= (get git-dir-before p) (get git-dir-after p))]
          {:violation :git-dir-modified :path (str ".git/" p)}))))

(defn step-continues?
  "A step lets the run continue only on a clean process outcome and no
  violations. A verdict is never a failure."
  [{:keys [process violations missing-artifact]}]
  (and (= :ok process) (empty? violations) (not missing-artifact)))

(defn canonical
  "Calculate the value with every map sorted, so its printed form is stable."
  [x]
  (walk/postwalk
   (fn [v] (if (map? v) (into (sorted-map-by #(compare (str %1) (str %2))) v) v))
   x))
