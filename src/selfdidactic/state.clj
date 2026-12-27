(ns selfdidactic.state
  "Execution state of pipeline runs, kept by default under the branch's db/
  directory (Datalevin by default, optionally MVStore), or in a scoped remote
  Datalevin database. The state database records what a run has done; git owns
  the work products, and selfdidactic.runner reconciles the two before dispatch.

  A stage's completion and the run's cursor advance are one transaction, so a
  recovering run sees both or neither. Intervals save input before dispatch
  and save results with acknowledgement of that input. Pending feedback is
  checkpointed in the cursor; interval records remain execution history."
  (:require [clojure.java.io :as io]
            [datalevin.core :as d]
            [selfdidactic.datalevin-compat :as compat]
            [selfdidactic.feedback :as feedback]
            [selfdidactic.mvstore :as mv]))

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

(defn local-store
  "Calculate the local store descriptor. The omitted/default backend retains
  the branch-directory representation used by existing callers."
  [backend dir]
  (case (or backend "datalevin")
    "datalevin" dir
    "mvstore" {:backend :mvstore :dir dir}
    (throw (ex-info "Unknown local storage backend" {:kind :invalid-config}))))

(defn- remote? [store] (and (map? store) (contains? store :uri)))
(defn- local-dir [store] (if (map? store) (:dir store) store))

(defn remote-store
  "Calculate a remote store scoped to one machine and canonical branch directory.
  The default local store is represented by its branch directory string."
  [uri host canonical-dir]
  {:uri uri :scope (pr-str [host canonical-dir])})

(defn- exists? [store]
  (or (remote? store) (.isDirectory (io/file (db-dir (local-dir store))))))

(defn- with-conn [store f]
  (try
    (if (= :mvstore (:backend store))
      (mv/call-with-conn (db-dir (:dir store)) schema f)
      (let [conn (if (remote? store)
                   (do (compat/enable!)
                       (d/get-conn (:uri store) schema
                                   {:client-opts {:wire-compression :none}}))
                   (let [path (db-dir (local-dir store))]
                     (when (.exists (io/file path "state.mv.db"))
                       (throw (ex-info "This branch has MVStore history; select MVStore or move db/ before selecting Datalevin"
                                       {:kind :state-backend-mismatch :path path})))
                     (d/get-conn path schema)))]
        (try (f conn) (finally (d/close conn)))))
    (catch Exception e
      (if (remote? store)
        ;; Datalevin errors may contain a full URI. Do not expose it through
        ;; CLI output, UI responses, or an exception cause. Never fall back.
        (throw (ex-info "Unable to access remote Datalevin; check the server and credentials"
                        {:kind :remote-state-unavailable}))
        (throw e)))))

(defn- query [q database & inputs]
  (apply d/q q (if (mv/store? (:store database)) (mv/query-data database) database) inputs))

(defn- transact! [connection forms]
  (if (mv/store? (:store @connection))
    (mv/transact! connection forms)
    (d/transact! connection forms)))

(defn- run-ids [db store]
  (if (remote? store)
    (query '[:find [?e ...] :in $ ?scope
           :where [?e :run/id] [?e :run/scope ?scope]] db (:scope store))
    (query '[:find [?e ...] :where [?e :run/id]] db)))

(defn- read-run
  "The run at `eid` as plain data, its stages in completion order."
  [db eid]
  (let [m      (d/pull db '[*] eid)
        stages (->> (query '[:find [?s ...] :in $ ?r :where [?s :stage/run ?r]] db eid)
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
                          (sort (query '[:find [?i ...] :in $ ?r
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
      (-> (transact! conn [(cond-> {:db/id -1 :run/id run-id :run/generation generation
                              :run/worktree? (boolean worktree?)
                              :run/baseline-tree baseline-tree
                              :run/status :running
                              :run/feedback []
                              :run/cursor {:g 0 :redirects {} :context {} :feedback []}}
                              baseline-head (assoc :run/baseline-head baseline-head)
                              (remote? store) (assoc :run/scope (:scope store)))])
          :tempids (get -1)))))

(defn restore-feedback!
  "Restore feedback from the same checkpoint as the worktree. Interval history
  is retained, but does not override the restored checkpoint's pending facts."
  [store eid pending]
  (with-conn store #(transact! % [{:db/id eid :run/feedback pending}])))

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
            tx (transact! conn [{:db/id -1 :interval/run eid :interval/step step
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
        (transact! conn [{:db/id interval :interval/result entry
                           :interval/status (if success? :succeeded :failed)}
                          {:db/id eid :run/feedback (feedback/complete pending attached steps entry)}])))))

(defn record-stage!
  "Record a completed stage and move the run's cursor past it, in one
  transaction. `stage`: :group :fingerprint :entering (the loop state the stage
  began in) :after-tree; `cursor` is the loop state to continue from."
  [store eid {:keys [group fingerprint entering after-tree]} cursor]
  (with-conn store
    #(transact! % [{:stage/run eid :stage/group group :stage/fingerprint fingerprint
                      :stage/entering entering :stage/after-tree after-tree}
                     {:db/id eid :run/cursor cursor}])))

(defn finish-run!
  "Record how a run ended (:success, :step-failed, :violations,
  :review-failed) or that a restart :superseded it. The run and its stages stay."
  [store eid status]
  (with-conn store #(transact! % [{:db/id eid :run/status status}])))
