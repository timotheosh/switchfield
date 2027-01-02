(ns probe
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [datahike.api :as d]
            [konserve-jdbc.core])
  (:import [java.io File]
           [java.util UUID]))

(defn required-env [name]
  (let [value (System/getenv name)]
    (when (str/blank? value)
      (throw (ex-info "Missing required probe environment variable" {:name name})))
    value))

(defn config [backend path]
  (let [id (UUID/nameUUIDFromBytes (.getBytes path "UTF-8"))]
    {:store (case backend
              "file" {:backend :file :path path :id id}
              "h2" {:backend :jdbc :dbtype "h2" :dbname path
                    :table "switchfield_probe" :id id :user "sa" :password ""}
              "postgresql"
              (do
                (when-not (= "yes" (required-env "SWITCHFIELD_PROBE_PG_DISPOSABLE"))
                  (throw (ex-info "Use only a disposable PostgreSQL database" {})))
                {:backend :jdbc :dbtype "postgresql"
                 :host (required-env "SWITCHFIELD_PROBE_PG_HOST")
                 :port (Integer/parseInt (or (System/getenv "SWITCHFIELD_PROBE_PG_PORT") "5432"))
                 :dbname (required-env "SWITCHFIELD_PROBE_PG_DATABASE")
                 :user (required-env "SWITCHFIELD_PROBE_PG_USER")
                 :password (required-env "SWITCHFIELD_PROBE_PG_PASSWORD")
                 :sslmode (or (System/getenv "SWITCHFIELD_PROBE_PG_SSLMODE") "verify-full")
                 :table (str "sf_probe_" (str/replace (str id) "-" "")) :id id}))
     :schema-flexibility :write :keep-history? false
     :writer {:backend :self :writer-ownership :shared :require-fencing (if (= backend "postgresql") :global :machine)}}))

(def attrs
  {:run/id :string :run/generation :long :run/scope :string
   :run/status :keyword :run/worktree? :boolean :run/baseline-tree :string
   :run/baseline-head :string :run/cursor :string :run/feedback :string
   :stage/run :ref :stage/group :long :stage/fingerprint :string
   :stage/entering :string :stage/after-tree :string
   :interval/run :ref :interval/step :long :interval/status :keyword
   :interval/findings :string :interval/result :string})

(def schema
  (mapv (fn [[a t]] {:db/ident a :db/valueType (keyword "db.type" (name t))
                     :db/cardinality :db.cardinality/one}) attrs))

(def payload
  {:g 1 :redirects {0 2} :context {:findings [{:id [42 0] :value "雪 λ"}]}
   :feedback [] :flags #{:ok :stop} :nil-value nil :boolean false
   :list '(1 2) :stdout (apply str (repeat 90000 "a"))})

(defn encode [x] (pr-str x))
(defn decode [s] (edn/read-string {:readers {} :default
                                  (fn [tag _] (throw (ex-info "Unknown tag" {:tag tag})))} s))

(defn run-eid [db]
  (d/q '[:find ?r . :in $ ?id :where [?r :run/id ?id]] db "probe"))

(defn stage-ids [db eid]
  (d/q '[:find [?s ...] :in $ ?r :where [?s :stage/run ?r]] db eid))

(defn interval-ids [db eid]
  (d/q '[:find [?i ...] :in $ ?r :where [?i :interval/run ?r]] db eid))

(defn seed! [cfg]
  (assert (not (d/database-exists? cfg)))
  (d/create-database (assoc cfg :initial-tx schema))
  (let [conn (d/connect cfg)]
    (try
      (let [eid (get (:tempids (d/transact conn [{:db/id -1 :run/id "probe"
                                                  :run/generation 0 :run/status :running
                                                  :run/worktree? false :run/baseline-tree "t0"
                                                  :run/cursor (encode {:g 0})
                                                  :run/feedback (encode [])}])) -1)
            interval (get (:tempids (d/transact conn [{:db/id -1 :interval/run eid
                                                       :interval/step 0 :interval/status :open
                                                       :interval/findings (encode [])}])) -1)]
        (assert (and (integer? eid) (integer? interval) (< eid interval)))
        (d/transact conn [{:db/id interval :interval/status :succeeded
                           :interval/result (encode (assoc payload :interval interval))}
                          {:db/id eid :run/feedback (encode [{:id [interval 0] :source interval}])}])
        (d/transact conn [{:stage/run eid :stage/group 0 :stage/fingerprint "f0"
                           :stage/entering (encode {:g 0}) :stage/after-tree "t1"}
                          {:db/id eid :run/cursor (encode payload)}])
        (println "Seed committed, run and interval IDs:" eid interval))
      (finally (d/release conn)))))

(defn verify! [cfg]
  (let [conn (d/connect cfg)]
    (try
      (let [db (d/db conn) eid (run-eid db)
            run (d/pull db '[*] eid)
            stages (stage-ids db eid)
            intervals (interval-ids db eid)
            stage (d/pull db '[*] (first stages))
            interval (d/pull db '[*] (first intervals))]
        (assert (= payload (decode (:run/cursor run))))
        (assert (= 1 (count stages) (count intervals)))
        (assert (= 0 (:stage/group stage) (:interval/step interval)))
        (assert (= eid (get-in interval [:interval/run :db/id])))
        (assert (= :succeeded (:interval/status interval)))
        (assert (= (assoc payload :interval (:db/id interval)) (decode (:interval/result interval))))
        (assert (= [{:id [(:db/id interval) 0] :source (:db/id interval)}]
                   (decode (:run/feedback run))))
        (let [rejected (try
                         (d/transact conn [{:stage/run eid :stage/group "invalid"}
                                           {:db/id eid :run/cursor (encode {:g 99})}])
                         false
                         (catch Exception _ true))]
          (assert rejected)
          (assert (= stages (stage-ids (d/db conn) eid)))
          (assert (= payload (decode (:run/cursor (d/pull (d/db conn) '[*] eid))))))
        (println "Reopen, query, pull, EDN, interval and stage atomic rollback verified."))
      (finally (d/release conn)))))

(let [[mode path backend] *command-line-args*
      cfg (config (or backend "file") (.getCanonicalPath (File. path)))]
  (try
    (case mode "seed" (seed! cfg) "verify" (verify! cfg))
    (finally (shutdown-agents))))
