(ns selfdidactic.state
  "Execution state of pipeline runs, kept by default in an embedded H2 file under
  the branch's db/ directory, or optionally in PostgreSQL, both through Datahike.
  The state database records what a run has done; git owns
  the work products, and selfdidactic.runner reconciles the two before dispatch.

  A stage's completion and the run's cursor advance are one transaction, so a
  recovering run sees both or neither. Intervals save input before dispatch
  and save results with acknowledgement of that input. Pending feedback is
  checkpointed in the cursor; interval records remain execution history."
  (:require [clojure.edn]
            [clojure.java.io :as io]
            [datahike.api :as dh]
            [konserve-jdbc.core]
            [selfdidactic.credential :as credential]
            [selfdidactic.datahike :as sdh]
            [selfdidactic.feedback :as feedback]
            [selfdidactic.postgres :as pg])
  )

(defn- db-dir [dir] (str (io/file dir "db")))

;; Legacy layouts (Datalevin data.mdb/lock.mdb, MVStore state.mv.db) sat directly
;; in db/. The current layout only has db/datahike/ and db/binding.edn, so any
;; other entry is legacy. The source is only ever listed, never touched.
(def ^:private current-db-entries #{"datahike" "binding.edn" "binding.edn.tmp"})

(defn legacy-entries
  "Calculate the sorted names in branch directory `dir`'s db/ that the current
  layout does not own; empty when db/ is absent."
  [dir]
  (->> (.list (io/file dir "db"))
       (remove current-db-entries)
       sort
       vec))

(defn check-legacy!
  "Action: throw :legacy-state-detected when `dir`'s db/ holds legacy contents,
  whatever backend is selected. Reads the directory listing only."
  [dir]
  (when (seq (legacy-entries dir))
    (throw (ex-info (str "Legacy state detected in " (db-dir dir)
                         ". Switchfield no longer reads Datalevin or MVStore data and will not"
                         " change it. Remove or archive that directory, then run again.")
                    {:kind :legacy-state-detected :path (db-dir dir)}))))

(defn local-store
  "Calculate the local store descriptor; the omitted backend is embedded H2."
  [backend dir]
  (case (or backend "datahike-h2")
    "datahike-h2" {:backend :datahike-h2 :dir dir}
    (throw (ex-info "Unknown local storage backend" {:kind :invalid-config}))))

(defn postgresql-store
  "Calculate the PostgreSQL store descriptor for branch directory `dir`. `pg`
  holds :host :port :database :user, optional :sslmode (default verify-full),
  and the credential options (:password_command, :password_env, :password).
  The password is resolved only when the store is opened."
  [dir pg]
  {:backend :datahike-postgresql :dir dir :postgresql pg})

(defn configured-store
  "Calculate the branch store for a config's `[storage]` and `[postgresql]` tables."
  [{:keys [storage postgresql]} dir]
  (if (= "datahike-postgresql" (:backend storage))
    (postgresql-store dir postgresql)
    (local-store (:backend storage) dir)))

(defn- postgresql? [store] (= :datahike-postgresql (:backend store)))

;; H2 keeps the store in db/datahike/state.mv.db.
(defn- h2-path [store] (str (io/file (db-dir (:dir store)) "datahike" "state")))

(declare pg-config)

(defn- exists? [store]
  (check-legacy! (:dir store))
  (cond ;; A direct probe decides; an unreachable server raises, it is never "absent".
        (postgresql? store) (let [{:keys [cfg password table]} (pg-config store)]
                              (= :present (pg/table-state! (:store cfg) password table)))
        :else (.exists (io/file (str (h2-path store) ".mv.db")))))

(defn- h2-scope
  "The scope string: hostname plus the canonical branch-state directory."
  [store]
  (pr-str [(.getHostName (java.net.InetAddress/getLocalHost))
           (.getCanonicalPath (io/file (:dir store)))]))

(defn- h2-config
  ;; The id must differ per store: a shared id lets one JVM's store cache leak
  ;; index nodes between branch files, leaving them unreadable from another JVM.
  [store {:keys [scope id table]}]
  (sdh/store-config {:backend :datahike-h2 :id id :table table
                     :path (.getCanonicalPath (io/file (h2-path store)))}))

(defn- pg-config
  "Calculate the Datahike config for the store's scope, plus its table. Action:
  resolves the password (a failing selected source is an error, not a fall-through)."
  [store]
  (let [{:keys [id table]} (sdh/scope-identity (h2-scope store))
        cfg (sdh/store-config (merge {:sslmode "verify-full"}
                                     (select-keys (:postgresql store) [:host :port :database :user :sslmode :sslrootcert])
                                     {:backend :datahike-postgresql :id id :table table}))
        password (credential/resolve-password! (:postgresql store))]
    {:cfg (assoc-in cfg [:store :password] password) :password password :table table}))

(defn run-lock!
  "Action: take the PostgreSQL run lock for the store's scope on a dedicated
  connection. nil for any other backend, {:held? false} when another run holds
  it, else the lock handle (see `selfdidactic.postgres/lock-held?`)."
  [store]
  (when (postgresql? store)
    (let [{:keys [cfg password]} (pg-config store)
          k (pg/lock-key (sdh/scope-digest (pg/run-lock-scope (h2-scope store))))]
      (or (pg/try-lock! (:store cfg) password k) {:held? false}))))

(defn run-lock-held? [lock] (pg/lock-held? lock))
(defn release-run-lock! [lock] (when (:conn lock) (pg/unlock! lock)))

(defn- stored-scope [conn]
  (dh/q '[:find ?s . :where [_ :store/scope ?s]] (dh/db conn)))

(defn- bind-scope!
  "Record the scope in a new store, or validate it in an existing one."
  [conn scope]
  (if-let [stored (stored-scope conn)]
    (sdh/check-scope! stored scope)
    (dh/transact conn {:tx-data [{:store/id (str (:id (sdh/scope-identity scope)))
                                  :store/scope scope :store/format sdh/format-version}]})))

(defn- busy? [^Throwable e]
  (some #(or (instance? java.sql.SQLException %) (instance? java.util.concurrent.TimeoutException %))
        (take-while some? (iterate #(.getCause ^Throwable %) e))))

(defn- open-datahike!
  "Open a connection for one call, creating the store with its schema when
  absent. A held H2 file fails after the pool's short checkout timeout as a
  value-free :state-busy error, never as an absent store."
  [store]
  (let [ident (sdh/scope-identity (h2-scope store))
        cfg   (h2-config store ident)]
    (try
      (io/make-parents (io/file (h2-path store)))
      ;; database-exists? swallows errors (a held file reads as absent), so connect
      ;; first and create only on the store's explicit does-not-exist signal.
      (let [conn (try (dh/connect cfg)
                      (catch clojure.lang.ExceptionInfo e
                        (if (= :db-does-not-exist (:type (ex-data e)))
                          (do (dh/create-database (assoc cfg :initial-tx sdh/schema))
                              (dh/connect cfg))
                          (throw e))))]
        (try (bind-scope! conn (:scope ident)) conn
             (catch Throwable t (dh/release conn) (throw t))))
      (catch Exception e
        (throw (if (busy? e)
                 (ex-info "State is busy; another process holds the H2 store" {:kind :state-busy})
                 e))))))

(defn- open-pg!
  "Open a connection for one call. The probe runs first and is the only arbiter
  of absence. A store is created only when `create?` (begin-run!) and the probe
  found a healthy server with no table; a table that appears mid-creation, or
  any Datahike failure after the probe, is the redacted unavailable error."
  [store create?]
  (let [{:keys [cfg password table]} (pg-config store)
        scope (:scope (sdh/scope-identity (h2-scope store)))
        absent? (= :absent (pg/table-state! (:store cfg) password table))]
    (when (and absent? (not create?))
      (throw (ex-info "PostgreSQL store does not exist" {:kind :store-absent})))
    (try
      (when absent? (dh/create-database (assoc cfg :initial-tx sdh/schema)))
      (let [conn (dh/connect cfg)]
        (try (bind-scope! conn scope) conn
             (catch Throwable t (dh/release conn) (throw t))))
      (catch clojure.lang.ExceptionInfo e
        (if (= :scope-mismatch (:kind (ex-data e))) (throw e) (throw (pg/unavailable))))
      (catch Exception _ (throw (pg/unavailable))))))

(defn- db [conn] (dh/db conn))

(defn- pull-all [database eid]
  (sdh/decode-entity (dh/pull database '[*] eid)))

;; --- Local binding (db/binding.edn): backend, store UUID, format; no secrets --

(defn- binding-file [dir] (io/file (db-dir dir) "binding.edn"))

(defn read-binding
  "The branch's binding manifest, or nil when it is unbound."
  [dir]
  (let [f (binding-file dir)]
    (when (.exists f)
      (try (clojure.edn/read-string (slurp f))
           (catch Exception _ (throw (ex-info "Unreadable store binding" {:kind :binding-corrupt})))))))

(defn- write-binding! [dir manifest]
  (let [f (binding-file dir) tmp (io/file (str f ".tmp"))]
    (io/make-parents f)
    (spit tmp (pr-str manifest))
    (java.nio.file.Files/move (.toPath tmp) (.toPath f)
                              (into-array java.nio.file.CopyOption
                                          [java.nio.file.StandardCopyOption/REPLACE_EXISTING
                                           java.nio.file.StandardCopyOption/ATOMIC_MOVE]))))

(defn- ensure-binding!
  "Refuse a backend other than the bound one."
  [store]
  (sdh/check-binding! (read-binding (:dir store)) (:backend store)))

(defn- bind-after-open!
  "Record the binding on first successful open of a store, so a failed
  open (an unreachable server) binds nothing."
  [store]
  (when (nil? (read-binding (:dir store)))
    (write-binding! (:dir store)
                    (sdh/binding-manifest (:backend store)
                                          (:id (sdh/scope-identity (h2-scope store)))))))

(defn- pg-failure
  "A SQL failure anywhere in the cause chain is the redacted unavailable error;
  other errors (unsupported values, scope mismatch) are safe and pass through."
  [^Throwable e]
  (if (some #(instance? java.sql.SQLException %) (take-while some? (iterate #(.getCause ^Throwable %) e)))
    (pg/unavailable)
    e))

(def ^:private datahike-monitor
  "Releasing a Datahike connection stops a writer that other connections of this
  JVM share, so the lease watch and the run must not open and release at once."
  (Object.))
(defn- with-conn [store f & [create?]]
  (check-legacy! (:dir store))
  (ensure-binding! store)
  (locking datahike-monitor
    (if (postgresql? store)
      (let [conn (open-pg! store create?)]
        (try (bind-after-open! store)
             (f conn)
             (catch Exception e (throw (pg-failure e)))
             (finally (dh/release conn))))
      (let [conn (open-datahike! store)]
        (try (bind-after-open! store) (f conn) (finally (dh/release conn)))))))

(defn- query [q database & inputs] (apply dh/q q database inputs))

(defn- transact! [connection forms]
  (dh/transact connection {:tx-data (sdh/encode-tx forms)}))

;; --- Ownership epoch ----------------------------------------------------------
;; The store holds one :store/epoch datom. Acquiring ownership bumps it by
;; compare-and-set and the store handle then carries the held value (:epoch) and
;; the store's lookup id (:store-id). Every publish carries a compare-and-set on
;; the held value, so a displaced runner's write is rejected by the database
;; (atomically, inside Datahike's writer) even though its connection is healthy.
;; A handle that never acquired has no :epoch and publishes unchecked.

(defn- ownership-lost []
  (ex-info "Ownership of the run store was lost; another runner has taken over"
           {:kind :ownership-lost}))

(defn- stored-epoch [conn store-id]
  (dh/q '[:find ?e . :in $ ?id :where [?s :store/id ?id] [?s :store/epoch ?e]] (dh/db conn) store-id))

(defn acquire-epoch!
  "Action: take ownership of a store's epoch (creating the store when
  absent) and return `store` carrying the held :epoch and :store-id. Throws :ownership-lost when a concurrent
  acquirer wins the compare-and-set."
  [store]
  (let [store-id (str (:id (sdh/scope-identity (h2-scope store))))]
    (with-conn store
      (fn [conn]
        (let [old (stored-epoch conn store-id)
              new (inc (or old 0))]
          (try (dh/transact conn {:tx-data [[:db/cas [:store/id store-id] :store/epoch old new]]})
               (catch Exception _ (throw (ownership-lost))))
          (assoc store :epoch new :store-id store-id)))
      true)))

(defn epoch-held?
  "Action: true when `store` holds no epoch (nothing to check) or the stored
  epoch still equals the held one."
  [store]
  (or (nil? (:epoch store))
      (with-conn store #(= (:epoch store) (stored-epoch % (:store-id store))))))

(declare count-publish!)
(defn- publish!
  "Transact `forms`; for a store holding an epoch the same transaction carries a
  compare-and-set against it. A rejected publish is :ownership-lost when the
  stored epoch has indeed moved; any other failure propagates unchanged."
  [store conn forms]
  (count-publish! store)
  (if-let [held (:epoch store)]
    (let [tx (into [[:db/cas [:store/id (:store-id store)] :store/epoch held held]]
                   (sdh/encode-tx forms))]
      (try (dh/transact conn {:tx-data tx})
           (catch Exception e
             (if (not= held (stored-epoch conn (:store-id store)))
               (throw (ownership-lost))
               (throw e)))))
    (transact! conn forms)))

;; --- Automatic storage maintenance ---------------------------------------------
;; Every publish on a Datahike store rewrites the touched index nodes and leaves
;; the superseded ones behind in the Konserve table (task 5.2: this, not H2's
;; file allocation, is the storage growth). `maintain!` collects them.

(def ^:private gc-every-publishes
  "Publishes between collections. At Datahike's default branching factor (512)
  one collection per 200 publishes (about 100 intervals) kept the H2 file at or
  under 65 MB over 8,000 intervals, against 0.6 to 0.8 MB per publish uncollected."
  200)
(def ^:private pg-min-age-ms
  "gc cannot see commits in flight in another process. Only the run-lock owner
  writes, but on PostgreSQL spare nodes written in the last minute as a margin.
  The embedded H2 file admits one opening process, so H2 uses 0."
  60000)
(def ^:private gc-timeout-ms 600000)
(def ^:private publish-counts (atom {}))

(defn- count-publish! [store]
  (swap! publish-counts update (:dir store) (fnil inc 0)))

(defn- collect-garbage!
  "Action: delete every index node no snapshot can reach and return how many."
  [store]
  (with-conn store
    (fn [conn]
      (let [r (dh/gc-storage conn (java.util.Date.)
                             {:min-age-ms (if (postgresql? store) pg-min-age-ms 0)})
            v (if (instance? clojure.lang.IDeref r) (deref r gc-timeout-ms ::timeout) r)]
        (when (or (= ::timeout v) (instance? Throwable v)) (throw (ex-info "Storage gc failed" {:kind :gc-failed})))
        (count v)))))

(defn maintain!
  "Action: collect superseded index nodes of a Datahike store when this process
  has published `gc-every-publishes` times since the last collection, or at once
  with `:force?` (after a run). Call it only while holding the run lock. A runner
  that lost ownership skips. Never throws: the result is `{:status :collected
  :removed n}`, `{:status :skipped ...}` or `{:status :failed :kind k}`. A
  collection interrupted by a crash leaves committed data intact; the next one
  finishes the job. The count is per JVM, so a fresh process starts at zero.
  ponytail: counting publishes ignores value size; a size trigger is the upgrade."
  [store {:keys [force?]}]
  (let [n (get @publish-counts (:dir store) 0)]
    (if-not (and (pos? n) (or force? (>= n gc-every-publishes)))
      {:status :skipped :publishes n}
      (try
        (if-not (epoch-held? store)
          {:status :skipped :reason :ownership-lost}
          (let [removed (collect-garbage! store)]
            (swap! publish-counts assoc (:dir store) 0)
            {:status :collected :removed removed}))
        (catch Exception e
          (swap! publish-counts assoc (:dir store) 0)
          {:status :failed :kind (or (:kind (ex-data e)) :error)})))))

(defn- run-ids [db _store]
  (query '[:find [?e ...] :where [?e :run/id]] db))

(defn- read-run
  "The run at `eid` as plain data, its stages in completion order."
  [db eid]
  (let [m      (pull-all db eid)
        stages (->> (query '[:find [?s ...] :in $ ?r :where [?s :stage/run ?r]] db eid)
                    sort
                    (map #(pull-all db %)))]
    {:eid           eid
     :run-id        (:run/id m)
     :generation    (:run/generation m)
     :status        (:run/status m)
     :worktree?     (:run/worktree? m)
     :baseline-tree (:run/baseline-tree m)
     :baseline-head (:run/baseline-head m)
     :cursor        (:run/cursor m)
     :feedback      (:run/feedback m)
     :intervals     (mapv #(pull-all db %)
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
        (let [db (db conn)]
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
        (let [db (db conn)]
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
      (-> (publish! store conn [(cond-> {:db/id -1 :run/id run-id :run/generation generation
                              :run/worktree? (boolean worktree?)
                              :run/baseline-tree baseline-tree
                              :run/status :running
                              :run/feedback []
                              :run/cursor {:g 0 :redirects {} :context {} :feedback []}}
                              baseline-head (assoc :run/baseline-head baseline-head))])
          :tempids (get -1)))
    true))

(defn restore-feedback!
  "Restore feedback from the same checkpoint as the worktree. Interval history
  is retained, but does not override the restored checkpoint's pending facts."
  [store eid pending]
  (with-conn store #(publish! store % [{:db/id eid :run/feedback pending}])))

(defn pending-findings [store eid]
  (with-conn store #(get (pull-all (db %) eid) :run/feedback)))

(defn open-interval!
  "Open a step execution and attach all its pending input in one transaction.
  The caller may launch the process only after this returns."
  [store eid step]
  (with-conn store
    (fn [conn]
      (let [pending (:run/feedback (pull-all (db conn) eid))
            attached (feedback/pending-for pending step)
            tx (publish! store conn [{:db/id -1 :interval/run eid :interval/step step
                                  :interval/status :open :interval/findings attached}])]
        {:interval (get (:tempids tx) -1) :findings attached}))))

(defn- complete-forms [interval attached pending steps entry eid feedback-form]
  (let [success? (and (#{:ok :redirect} (:step-status entry)) (not (:restored? entry)))]
    [{:db/id interval :interval/result entry
      :interval/status (if success? :succeeded :failed)}
     (feedback-form (feedback/complete pending attached steps entry))]))

(def ^:private cas-attempts 20)

(defn- complete-interval-cas!
  "Datahike: the feedback read and write are one compare-and-set on the stored
  value, evaluated inside Datahike's serialized writer. A concurrent change to
  the feedback between our read and write rejects the write, and we re-read and
  recompute, so no writer's update is lost. Ownership loss is never retried."
  [store conn eid steps {:keys [interval] :as entry}]
  (loop [attempt 1]
    (let [db (dh/db conn)
          attached (:interval/findings (pull-all db interval))
          raw (:run/feedback (dh/pull db '[:run/feedback] eid))
          pending (some->> raw (sdh/decode :run/feedback))
          forms (complete-forms interval attached pending steps entry eid
                                (fn [new] [:db/cas eid :run/feedback raw (sdh/encode :run/feedback new)]))
          result (try (publish! store conn forms)
                      (catch Exception e
                        (if (and (not= :ownership-lost (:kind (ex-data e)))
                                 (< attempt cas-attempts)
                                 ;; An interval that is no longer open means our own commit
                                 ;; landed and only its acknowledgement failed: never re-apply.
                                 (= :open (:interval/status (pull-all (dh/db conn) interval)))
                                 (not= raw (:run/feedback (dh/pull (dh/db conn) '[:run/feedback] eid))))
                          ::conflict
                          (throw e))))]
      (if (= ::conflict result) (recur (inc attempt)) result))))

(defn complete-interval!
  "Save a member's result and acknowledge its input atomically. The group cursor
  still advances only at the existing stage boundary. On Datahike the feedback
  read-modify-write is one compare-and-set operation (see complete-interval-cas!)."
  [store eid steps {:keys [interval] :as entry}]
  (with-conn store
    (fn [conn]
      (complete-interval-cas! store conn eid steps entry))))

(defn record-stage!
  "Record a completed stage and move the run's cursor past it, in one
  transaction. `stage`: :group :fingerprint :entering (the loop state the stage
  began in) :after-tree; `cursor` is the loop state to continue from."
  [store eid {:keys [group fingerprint entering after-tree]} cursor]
  (with-conn store
    #(publish! store % [{:stage/run eid :stage/group group :stage/fingerprint fingerprint
                      :stage/entering entering :stage/after-tree after-tree}
                     {:db/id eid :run/cursor cursor}])))

(defn finish-run!
  "Record how a run ended (:success, :step-failed, :violations,
  :review-failed) or that a restart :superseded it. The run and its stages stay."
  [store eid status]
  (with-conn store #(publish! store % [{:db/id eid :run/status status}])))
