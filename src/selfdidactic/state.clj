(ns selfdidactic.state
  "Execution state of pipeline runs, kept by default under the branch's db/
  directory, or in a scoped remote Datalevin database. Datalevin owns what a
  run has done; git owns the work products, and selfdidactic.runner reconciles
  the two before dispatching anything.

  A stage's completion and the run's cursor advance are one transaction, so a
  recovering run sees both or neither. Intervals save input before dispatch
  and save results with acknowledgement of that input. Pending feedback is
  checkpointed in the cursor; interval records remain execution history."
  (:require [clojure.java.io :as io]
            [datalevin.core :as d]
            [selfdidactic.datalevin-compat :as compat]
            [selfdidactic.feedback :as feedback]))

(def ^:private schema
  {:run/id        {:db/valueType :db.type/string}
   :run/scope     {:db/valueType :db.type/string}
   :run/generation {:db/valueType :db.type/long}
   :run/status    {:db/valueType :db.type/keyword}
   :stage/run     {:db/valueType :db.type/ref}
   :stage/group   {:db/valueType :db.type/long}
   :interval/run  {:db/valueType :db.type/ref}
   :interval/step {:db/valueType :db.type/long}})

(defn- db-dir [dir] (str (io/file dir "db")))

(defn remote-store
  "Calculate a remote store scoped to one machine and canonical branch directory.
  A local store is still represented by its branch directory string."
  [uri host canonical-dir]
  {:uri uri :scope (pr-str [host canonical-dir])})

(defn- exists? [store]
  (or (map? store) (.isDirectory (io/file (db-dir store)))))

(defn- with-conn [store f]
  (try
    (let [conn (if (map? store)
                 (do (compat/enable!)
                     (d/get-conn (:uri store) schema
                                 {:client-opts {:wire-compression :none}}))
                 (d/get-conn (db-dir store) schema))]
      (try (f conn) (finally (d/close conn))))
    (catch Exception e
      (if (map? store)
        ;; Datalevin errors may contain a full URI. Do not expose it through
        ;; CLI output, UI responses, or an exception cause. Never fall back.
        (throw (ex-info "Unable to access remote Datalevin; check the server and credentials"
                        {:kind :remote-state-unavailable}))
        (throw e)))))

(defn- run-ids [db store]
  (if (map? store)
    (d/q '[:find [?e ...] :in $ ?scope
           :where [?e :run/id] [?e :run/scope ?scope]] db (:scope store))
    (d/q '[:find [?e ...] :where [?e :run/id]] db)))

(defn- read-run
  "The run at `eid` as plain data, its stages in completion order."
  [db eid]
  (let [m      (d/pull db '[*] eid)
        stages (->> (d/q '[:find [?s ...] :in $ ?r :where [?s :stage/run ?r]] db eid)
                    sort
                    (map #(d/pull db '[*] %)))]
    {:eid           eid
     :run-id        (:run/id m)
     :generation    (:run/generation m)
     :status        (:run/status m)
     :worktree?     (:run/worktree? m)
     :baseline-tree (:run/baseline-tree m)
     :baseline-head (:run/baseline-head m)
     :cursor        (:run/cursor m)
     :feedback      (:run/feedback m)
     :intervals     (mapv #(d/pull db '[*] %)
                          (sort (d/q '[:find [?i ...] :in $ ?r
                                       :where [?i :interval/run ?r]] db eid)))
     :stages        (mapv (fn [s] {:group       (:stage/group s)
                                   :fingerprint (:stage/fingerprint s)
                                   :entering    (:stage/entering s)
                                   :after-tree  (:stage/after-tree s)})
                          stages)}))

(defn runs
  "Every run for this local branch directory or remote scope, oldest first."
  [store]
  (if (exists? store)
    (with-conn store
      (fn [conn]
        (let [db (d/db conn)]
          (mapv #(read-run db %)
                (sort (run-ids db store))))))
    []))

(defn unfinished-run
  "The branch's latest run when it did not succeed and was not superseded, or
  nil. A missing local db/ is left alone. Remote reads open the configured
  database if necessary and filter by the store's checkout scope."
  [store]
  (when (exists? store)
    (with-conn store
      (fn [conn]
        (let [db (d/db conn)]
          (when-let [eid (some->> (run-ids db store)
                                  seq (apply max))]
            (let [run (read-run db eid)]
              (when-not (#{:success :superseded} (:status run)) run))))))))

(defn begin-run!
  "Record a new run that starts at the first stage; its entity id. `run`:
  :run-id :generation :worktree? :baseline-tree, and :baseline-head, the commit a
  worktree run's branch started from (nil when stages are not committed)."
  [store {:keys [run-id generation worktree? baseline-tree baseline-head]}]
  (with-conn store
    (fn [conn]
      (-> (d/transact! conn [(cond-> {:db/id -1 :run/id run-id :run/generation generation
                              :run/worktree? (boolean worktree?)
                              :run/baseline-tree baseline-tree
                              :run/status :running
                              :run/feedback []
                              :run/cursor {:g 0 :redirects {} :context {} :feedback []}}
                              baseline-head (assoc :run/baseline-head baseline-head)
                              (map? store) (assoc :run/scope (:scope store)))])
          :tempids (get -1)))))

(defn restore-feedback!
  "Restore feedback from the same checkpoint as the worktree. Interval history
  is retained, but does not override the restored checkpoint's pending facts."
  [store eid pending]
  (with-conn store #(d/transact! % [{:db/id eid :run/feedback pending}])))

(defn pending-findings [store eid]
  (with-conn store #(get (d/pull (d/db %) '[*] eid) :run/feedback)))

(defn open-interval!
  "Open a step execution and attach all its pending input in one transaction.
  The caller may launch the process only after this returns."
  [store eid step]
  (with-conn store
    (fn [conn]
      (let [pending (:run/feedback (d/pull (d/db conn) '[*] eid))
            attached (feedback/pending-for pending step)
            tx (d/transact! conn [{:db/id -1 :interval/run eid :interval/step step
                                  :interval/status :open :interval/findings attached}])]
        {:interval (get (:tempids tx) -1) :findings attached}))))

(defn complete-interval!
  "Save a member's result and acknowledge its input atomically. The group cursor
  still advances only at the existing stage boundary."
  [store eid steps {:keys [interval] :as entry}]
  (with-conn store
    (fn [conn]
      (let [db (d/db conn)
            attached (:interval/findings (d/pull db '[*] interval))
            pending (:run/feedback (d/pull db '[*] eid))
            success? (and (#{:ok :redirect} (:step-status entry)) (not (:restored? entry)))]
        (d/transact! conn [{:db/id interval :interval/result entry
                           :interval/status (if success? :succeeded :failed)}
                          {:db/id eid :run/feedback (feedback/complete pending attached steps entry)}])))))

(defn record-stage!
  "Record a completed stage and move the run's cursor past it, in one
  transaction. `stage`: :group :fingerprint :entering (the loop state the stage
  began in) :after-tree; `cursor` is the loop state to continue from."
  [store eid {:keys [group fingerprint entering after-tree]} cursor]
  (with-conn store
    #(d/transact! % [{:stage/run eid :stage/group group :stage/fingerprint fingerprint
                      :stage/entering entering :stage/after-tree after-tree}
                     {:db/id eid :run/cursor cursor}])))

(defn finish-run!
  "Record how a run ended (:success, :step-failed, :violations,
  :review-failed) or that a restart :superseded it. The run and its stages stay."
  [store eid status]
  (with-conn store #(d/transact! % [{:db/id eid :run/status status}])))
