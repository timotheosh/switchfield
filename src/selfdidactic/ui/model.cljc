(ns selfdidactic.ui.model
  "Pure view model over a run record and a pipeline's steps. Portable clj/cljs.")

(defn run-view
  "Calculate what a run looks like from its record entries. A run with no
  terminal entry is :running, or :interrupted when lock-state (optional) says
  nothing holds the lock."
  ([entries steps] (run-view entries steps :running))
  ([entries steps lock-state]
   (let [header   (first (filter #(= :header (:entry %)) entries))
         terminal (last (filter #(= :terminal (:entry %)) entries))
         init     (vec (repeat (count steps)
                               {:status :pending :attempts 0 :redirects 0 :violations []}))
         view     (reduce
                   (fn [acc {:keys [entry step from violations log] :as e}]
                     (case entry
                       :attempt (update acc step assoc
                                        :status (if (seq violations) :violations :ok)
                                        :violations (vec violations) :log log
                                        :attempts (inc (:attempts (acc step))))
                       :redirect (update acc from assoc
                                         :status :redirected :redirects (:count e))
                       acc))
                   init entries)
         failed   (:step terminal)
         view     (if (and terminal (not= :success (:status terminal)) failed
                           (not= :violations (:status (get view failed))))
                    (assoc-in view [failed :status] :failed)
                    view)]
     (cond-> {:steps view
              :state (cond (= :success (:status terminal)) :success
                           terminal :failed
                           (= :running lock-state) :running
                           :else :interrupted)
              :resumed? (boolean (:resumed? header))}
       terminal (assoc :exit-status (:status terminal))
       (:worktree terminal) (assoc :worktree (:worktree terminal))))))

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
