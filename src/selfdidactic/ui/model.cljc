(ns selfdidactic.ui.model
  "Pure view model over a run record and a pipeline's steps. Portable clj/cljs."
  (:require [clojure.string]))

(declare steps->layout)

(defn squash-command
  "Calculate the shell command that turns a worktree run's stage commits into
  one signed commit, or nil when the run did not record where it started.
  wt: {:path :base :run-id}."
  [{:keys [path base run-id]}]
  (when (and path base)
    (let [q (fn [s] (str "'" (clojure.string/replace s "'" "'\\''") "'"))]
      (str "git -C " (q path) " reset --soft " base
           " && git -C " (q path) " commit -S -m " (q (str "switchfield: " run-id))))))

(defn step-name
  "The agent name of step i, \"command\" for a command step."
  [steps i]
  (let [s (nth steps i nil)]
    (cond (:agent s) (name (:agent s)) s "command" :else (str "#" i))))

(defn redirect-trail
  "Calculate the redirects of a run in order: {:from :to :count :findings} with
  the names of the two steps (:from-name :to-name). :findings are what the
  reporting step found, as the runner recorded them."
  [entries steps]
  (vec (for [{:keys [entry from to] :as e} entries
             :when (and (= :redirect entry) (integer? from) (integer? to))]
         (assoc (select-keys e [:from :to :count :findings])
                :from-name (step-name steps from) :to-name (step-name steps to)))))

(def violation-explanations
  "Why each kind of violation exists, in the words a person reading a run needs."
  {:no-work "The agent finished without changing any file, but this step must change files (:must-change)."
   :out-of-jurisdiction "A file outside the paths this agent may write (:writes) was changed."
   :git-tamper "Git state changed (HEAD, a ref or the index); agents may not commit, reset, switch branches or stage."
   :malformed-output "The agent's output did not have the expected shape."
   :main-checkout-modified "The main checkout changed while the run used a worktree; the run stopped."
   :git-dir-modified "The shared .git directory changed; the run stopped."})

(defn violation-text
  "Calculate the explanation of one violation, followed by its details."
  [{:keys [violation] :as v}]
  (let [details (dissoc v :violation)]
    (str (get violation-explanations violation (str "Violation " (name violation) "."))
         (when (seq details)
           (str " (" (clojure.string/join ", " (map (fn [[k x]] (str (name k) ": " x)) details)) ")")))))

(defn run-view
  "Calculate what the latest generation of a run looks like: only entries from
  the last :header on count (resume and restart append a new header to the
  same record). Without a :terminal it is :running, or :interrupted when
  lock-state (optional) says nothing holds the lock. Entries whose step index is out of range are ignored, and :overlay-stale? is
  true when an attempt's :agent differs from the current step's label (or its
  index is out of range). A resumed header's
  :skipped-stages (group indexes) show as :ok with no attempts."
  ([entries steps] (run-view entries steps :running))
  ([entries steps lock-state]
   (let [at       (or (last (keep-indexed #(when (= :header (:entry %2)) %1) entries)) 0)
         entries  (subvec (vec entries) at)
         header   (first (filter #(= :header (:entry %)) entries))
         terminal (last (filter #(= :terminal (:entry %)) entries))
         resumed  (->> entries (filter #(= :stage-start (:entry %))) first :steps (reduce min 1e9))
         kept     (->> (:skipped-stages header)
                       (mapcat (fn [g] (map :index (:members (nth (steps->layout steps) g nil)))))
                       (filter #(< % resumed))  ; a header from before the resume-point fix listed later stages too
                       set)
         init     (vec (map-indexed
                        (fn [i _] {:status (if (kept i) :ok :pending) :attempts 0
                                   :redirects 0 :violations []})
                        steps))
         view     (reduce
                   (fn [acc {:keys [entry step from violations log process] :as e}]
                     (case (when (contains? acc (if (= :redirect entry) from step)) entry)
                       :attempt (update acc step assoc
                                        :status (cond (seq violations) :violations
                                                      (not= :ok process) :failed
                                                      :else :ok)
                                        :violations (vec violations) :log log
                                        :attempts (inc (:attempts (acc step))))
                       :redirect (update acc from assoc
                                         :status :redirected :redirects (:count e))
                       acc))
                   init entries)
         failed   (:step terminal)
         stale?   (boolean (some (fn [{:keys [entry step agent]}]
                                   (and (= :attempt entry)
                                        (or (not (integer? step)) (>= step (count steps)) (neg? step)
                                            (not= agent (or (:agent (nth steps step)) :command)))))
                                 entries))
         view     (if (and terminal (contains? view failed) (not= :success (:status terminal)) failed
                           (not= :violations (:status (get view failed))))
                    (assoc-in view [failed :status] :failed)
                    view)
         running? (and (not terminal) (= :running lock-state))
         current  (when running?
                    (->> entries (filter #(= :stage-start (:entry %))) last :steps
                         (filter #(contains? view %))))
         view     (reduce #(assoc-in %1 [%2 :status] :running) view current)
         wt       (:worktree header)]
     (cond-> {:steps view
              :redirect-trail (redirect-trail entries steps)
              :state (cond (= :success (:status terminal)) :success
                           terminal :failed
                           (= :running lock-state) :running
                           :else :interrupted)
              :overlay-stale? stale?
              :resumed? (boolean (:resumed? header))
              :worktree? (boolean wt)
              :worktree-path (:path wt)}
       terminal (assoc :exit-status (:status terminal))
       (and (= :success (:status terminal)) wt) (assoc :squash-command (squash-command wt))))))

(defn step-logs
  "Calculate {step-index {:out path :err path}} of the latest generation of a
  run: entries since the last :header, the latest attempt of each step."
  [entries]
  (let [at (or (last (keep-indexed #(when (= :header (:entry %2)) %1) entries)) 0)]
    (into {} (for [e (drop at entries) :when (= :step-log (:entry e))]
               [(:step e) (select-keys e [:out :err])]))))

(defn failed-attempt
  "Calculate why the step's latest attempt in the latest generation was not ok:
  {:process :reason :err :violations}; nil when it was ok or there is none."
  [entries step]
  (let [at (or (last (keep-indexed #(when (= :header (:entry %2)) %1) entries)) 0)
        e  (last (filter #(and (= :attempt (:entry %)) (= step (:step %))) (drop at entries)))]
    (when (and e (or (seq (:violations e))
                     (not= :ok (:process e))
                     (= :step-failed (:step-status e))))
      (select-keys e [:process :reason :err :violations]))))

(defn last-started
  "The step of the latest generation's last :step-log, or nil."
  [entries]
  (let [at (or (last (keep-indexed #(when (= :header (:entry %2)) %1) entries)) 0)]
    (:step (last (filter #(= :step-log (:entry %)) (drop at entries))))))

(defn live-step
  "The step index the live view shows: selected if set, else the first running
  step of a run-view's :steps, else the one started last (a stopped step has no
  attempt), else the last one that has run; else nil."
  ([view-steps selected] (live-step view-steps selected nil))
  ([view-steps selected started]
   (let [index-where (fn [pred] (keep-indexed #(when (pred %2) %1) view-steps))]
     (or selected
         (first (index-where #(= :running (:status %))))
         started
         (last (index-where #(pos? (:attempts %))))))))

(defn run-mark
  "What changes in a polled run when a run has written to its record."
  [run]
  [(:file run) (count (:entries run))])

(defn still-starting?
  "True while a requested start has shown no result. starting is {:mark
  <run-mark at the click> :until ms :posted? <the server accepted it>}. A child
  exit counts only once posted: before that it is an earlier child's."
  [{:keys [mark until posted?]} run now]
  (and (< now until)
       (not= :running (:state (:lock run)))
       (= mark (run-mark run))
       (not (and posted? (:child run)))))

(defn output-placeholder
  "What the live view says while the shown step has no events."
  [step logs running? loaded?]
  (cond (or running? (nil? step)) "Waiting for output…"
        (nil? logs) "This step has no live output."
        (not loaded?) "loading…"
        :else "No output."))

(defn unfinished?
  "True when the latest record neither succeeded nor is still being run.
  lock is the lock state: :none, :running or :stale."
  [record lock]
  (let [t (last (:entries record))]
    (boolean
     (when record
       (if (= :terminal (:entry t))
         (not= :success (:status t))
         (not= :running lock))))))

(defn run-actions
  "The run box's buttons, in order. ran? is whether there is a run to look at."
  [ran? lock unfinished?]
  (into (if ran? [:live] [])
        (cond (= :running lock) [:stop]
              unfinished?       [:resume :restart]
              :else             [:run])))

(defn steps->layout
  "Group adjacent :concurrent steps, as pipeline/step-groups does."
  [steps]
  (->> (map-indexed (fn [i s] {:index i :step s}) steps)
       (partition-by (fn [{:keys [index step]}] (if (:concurrent step) :concurrent index)))
       (map-indexed (fn [g members]
                      {:group g :members (vec members)
                       :concurrent? (boolean (and (next members) (:concurrent (:step (first members)))))}))
       vec))

(defn redirect-edges
  "Each step's :redirect :agent resolved to the nearest earlier step run by it."
  [steps]
  (vec (for [[i s] (map-indexed vector steps)
             :let [agent (get-in s [:redirect :agent])]
             :when agent
             :let [j (last (filter #(= agent (:agent (nth steps %))) (range i)))]
             :when j]
         {:from i :to j})))

(defn problems->nodes
  "Group problems by the step they belong to: {:header [...] i [...]}.
  Spec problems carry :path [pipeline :steps i ...]; pipeline-problems carry
  :pipeline and :step. Problems of other pipelines are dropped; anything
  unattributable (root-level, pipeline-level) goes under :header."
  [problems pipeline-problems pipeline]
  (let [spec (for [{:keys [path root] :as p} problems
                   :let [[pn k i] path
                         own? (and (= :pipelines root) (= pn pipeline))]
                   :when (or own? (not= :pipelines root) (nil? pn))]
               [(if (and own? (= :steps k) (integer? i)) i :header) p])
        pipe (for [p pipeline-problems :when (= pipeline (:pipeline p))]
               [(if (integer? (:step p)) (:step p) :header) p])]
    (reduce (fn [acc [k p]] (update acc k (fnil conj []) p)) {} (concat spec pipe))))

(defn draft-review
  "Decide whether a preview can be saved, retaining problems for the editor.
  Other pipelines' problems do not block this pipeline; shared problems do."
  [{:keys [view error]} pipeline]
  (let [problems (when view (problems->nodes (:problems view) (:pipeline-problems view) pipeline))]
    {:valid? (boolean (and (map? view) (nil? error) (empty? problems)))
     :problems problems
     :error (or error (when-not (map? view) "The pipeline could not be checked."))}))

(defn used-by
  "Sorted names of what refers to root/nm in a merged timetable: pipelines (agents),
  agents (prompts, harnesses, skills); nil for other roots."
  [merged root nm]
  (let [agents-with (fn [f] (sort (for [[an a] (:agents merged) :when (f a)] an)))]
    (case root
      :agents (sort (for [[pn {:keys [steps]}] (:pipelines merged)
                          :when (some #(or (= nm (:agent %)) (= nm (get-in % [:redirect :agent]))) steps)]
                      pn))
      :prompts (agents-with #(= nm (:prompt %)))
      :harnesses (agents-with #(= nm (:harness %)))
      :skills (agents-with #(some #{nm} (:skills %)))
      nil)))

(defn item-layers
  "Which fragment layers define an item: :repo-only, :both or :branch-only.
  owner is the item's :owners entry; frags the view's :fragments."
  [{:keys [defined-in]} frags]
  (let [dir-of (into {} (map (juxt :file :dir)) frags)
        dirs   (set (keep dir-of defined-in))]
    (cond (and (dirs :repo) (dirs :branch)) :both
          (dirs :repo) :repo-only
          (dirs :branch) :branch-only)))

(defn valid-item-name?
  "Item names become keywords in EDN fragments: letters, digits, _ and - only."
  [s]
  (boolean (and (string? s) (re-matches #"[A-Za-z0-9_-]+" s))))

(defn skill-folder
  "Calculate a skill's folder name (its tool-facing name) from its SKILL.md path."
  [path]
  (-> path (clojure.string/split #"/") butlast last))

(defn skill-name-problem
  "A message when a skill name will not load in opencode or Kiro, else nil."
  [s]
  (when-not (re-matches #"[a-z0-9]+(-[a-z0-9]+)*" (or s ""))
    "Kiro needs lowercase letters, digits and single hyphens (name and folder)"))

(defn- yaml-quote [s]
  (str "'" (clojure.string/replace (clojure.string/trim (clojure.string/replace (or s "") #"\s+" " ")) "'" "''") "'"))

(defn- yaml-unquote [s]
  (let [s (clojure.string/trim s)]
    (if (re-matches #"'.*'" s)
      (clojure.string/replace (subs s 1 (dec (count s))) "''" "'")
      s)))

(defn split-skill
  "Calculate {:description :extra :body} from SKILL.md text. The leading ---
  block is the frontmatter: its one-line description is parsed, the name is
  dropped (it follows the folder), and any other lines are kept as :extra."
  [text]
  (if-let [[_ front body] (re-matches #"(?s)---\r?\n(.*?)\r?\n---\r?\n(?:\r?\n)?(.*)" (or text ""))]
    (let [lines (clojure.string/split-lines front)
          field (fn [k] (some #(second (re-matches (re-pattern (str k ":\\s*(.*)")) %)) lines))
          extra (remove #(re-matches #"(name|description):.*" %) lines)]
      {:description (yaml-unquote (or (field "description") ""))
       :extra (when (seq extra) (clojure.string/join "\n" extra))
       :body body})
    {:description "" :extra nil :body (or text "")}))

(defn join-skill
  "Calculate SKILL.md text from {:name :description :extra :body}."
  [{:keys [name description extra body]}]
  (str "---\nname: " name "\ndescription: " (yaml-quote description) "\n"
       (when extra (str extra "\n"))
       "---\n\n" body))

(defn restart-confirm-text
  "Confirmation text for Restart. rv is the run-view (:worktree? :worktree-path);
  root the project root, used as the work dir of an in-place run."
  [{:keys [worktree? worktree-path]} root]
  (str "Restart the run in " (if worktree? worktree-path root) "? "
       "This restores the work directory to the run's starting snapshot, including removing files created since then, and discards the work of completed stages and any uncommitted or untracked changes there. Gitignored files are left alone. Run history, run records and logs are kept. Refs, HEAD and the index are not touched"
       (when worktree? " nor is the main checkout")
       "."
       (when-not worktree?
         " This is an in-place run: .switchfield/ fragments edited since the run began are reverted too.")))

;; ---- pure draft operations (pipeline wizard) ----

(defn pipeline-draft-name
  "The draft for a saved pipeline, including one autosaved under a new name."
  [drafts pipeline]
  (if (contains? drafts pipeline)
    pipeline
    (first (sort (keep (fn [[name draft]]
                         (when (= pipeline (:original-name draft)) name))
                       drafts)))))

(defn draft-add-step [draft step] (update draft :steps (fnil conj []) step))

(defn- prune-redirects
  "Drop :redirect from steps whose agent no longer appears as an :agent of an earlier step."
  [steps]
  (vec (map-indexed
        (fn [i s]
          (if-let [a (get-in s [:redirect :agent])]
            (if (some #(= a (:agent %)) (subvec steps 0 i)) s (dissoc s :redirect))
            s))
        steps)))

(defn draft-remove-step [draft i]
  (let [steps (vec (:steps draft))]
    (if (< -1 i (count steps))
      (assoc draft :steps (prune-redirects (into (subvec steps 0 i) (subvec steps (inc i)))))
      draft)))

(defn draft-move-step
  "Move step from to its final index to (as fragments :move)."
  [draft from to]
  (let [steps (vec (:steps draft)) n (count steps)]
    (if (and (< -1 from n) (< -1 to n))
      (let [without (into (subvec steps 0 from) (subvec steps (inc from)))]
        (assoc draft :steps (vec (concat (take to without) [(steps from)] (drop to without)))))
      draft)))

(defn draft-set-concurrent [draft i on?]
  (update-in draft [:steps i] #(if on? (assoc % :concurrent true) (dissoc % :concurrent))))

(defn draft-set-redirect
  "nil or blank agent clears :redirect; otherwise sets :agent (as keyword), keeping other keys."
  [draft i agent]
  (let [a (if (string? agent) (not-empty (clojure.string/trim agent)) agent)]
    (if a
      (update-in draft [:steps i :redirect] assoc :agent (keyword a))
      (update-in draft [:steps i] dissoc :redirect))))

(defn draft-set-redirect-fn
  "The predicate that decides whether the redirect fires: not-empty? (the default,
  stored as no key) or some?."
  [draft i sym]
  (update-in draft [:steps i :redirect]
             #(if (or (nil? sym) (= 'not-empty? sym)) (dissoc % :verdict) (assoc % :verdict sym))))

(defn draft-set-redirect-max [draft i n]
  (update-in draft [:steps i :redirect] #(if (nil? n) (dissoc % :max) (assoc % :max n))))

(defn draft-set-step-field [draft i k v]
  (update-in draft [:steps i] #(if (nil? v) (dissoc % k) (assoc % k v))))

(defn draft-save-ops
  "original nil: a new pipeline; otherwise its saved :steps. source identifies
  an existing pipeline, its latest :value and defining fragments, for a rename.
  Rename preserves current metadata; only draft steps are edited here."
  ([name draft original] (draft-save-ops name draft original nil))
  ([name draft original source]
   (cond
     (and (:name source) (not= name (:name source)))
     ;; Removing just the winning fragment would expose a lower-layer definition.
     (conj (vec (repeat (max 1 (count (:defined-in source)))
                        {:op :dissoc-in :path [:pipelines (:name source)]}))
           {:op :assoc-in :path [:pipelines name]
            :value (assoc (or (:value source) draft)
                          :steps (:steps draft))})
     (nil? original) [{:op :assoc-in :path [:pipelines name] :value draft}]
     (= (:steps draft) original) []
     :else [{:op :assoc-in :path [:pipelines name :steps] :value (:steps draft)}])))

(defn draft-name-problem
  "nil when s can name a new pipeline's draft, else why not. own is the name the
  draft is already saved under (its own file is not a clash)."
  [s pipelines drafts own]
  (let [k (keyword s)]
    (cond (not (valid-item-name? s)) "letters, digits, _ and - only"
          (contains? pipelines k) "a pipeline with this name exists"
          (and (contains? drafts k) (not= own k)) "a draft with this name exists")))

(defn draft-stale?
  "True when Save would overwrite something the draft did not start from: an
  existing pipeline's merged steps differ from original, or (original nil, a
  new pipeline) a pipeline of that name now exists."
  [merged nm original]
  (boolean (if original
             (not= original (get-in merged [:pipelines nm :steps]))
             (contains? (:pipelines merged) nm))))

(defn draft-autosave-name?
  "May a new pipeline's draft be written under name s? Only a valid name that
  clashes with nothing, or the name this draft already wrote (written) - so a
  pipeline created after the draft was written does not stop its autosave."
  [s pipelines drafts written]
  (boolean (and (valid-item-name? s)
                (or (= (keyword s) written)
                    (nil? (draft-name-problem s pipelines drafts written))))))
