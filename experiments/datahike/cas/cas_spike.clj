(ns cas-spike
  "Task 1.2: does :db/cas work inside the pinned Datahike writer (H2, PostgreSQL)?
   Run: clojure -M -m cas-spike h2 | postgresql
   PostgreSQL needs SWITCHFIELD_TEST_PG_{HOST,PORT?,DATABASE,USER,PASSWORD}; exits 2 (skipped) when unset."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [konserve-jdbc.core])
  (:import [java.io File]
           [java.util UUID]))

(defn env [n] (let [v (System/getenv n)] (when-not (str/blank? v) v)))

(def pg-vars ["SWITCHFIELD_TEST_PG_HOST" "SWITCHFIELD_TEST_PG_DATABASE"
              "SWITCHFIELD_TEST_PG_USER" "SWITCHFIELD_TEST_PG_PASSWORD"])

(defn pg-url
  "TLS is mandatory: ssl=true and sslmode=require (override SWITCHFIELD_TEST_PG_SSLMODE, e.g. verify-full).
   The URL carries no credentials."
  []
  (str "jdbc:postgresql://" (env "SWITCHFIELD_TEST_PG_HOST") ":" (or (env "SWITCHFIELD_TEST_PG_PORT") "5432")
       "/" (env "SWITCHFIELD_TEST_PG_DATABASE")
       "?ssl=true&sslmode=" (or (env "SWITCHFIELD_TEST_PG_SSLMODE") "require")))
(defn config [backend]
  (let [id (UUID/randomUUID)
        tbl (str "sf_cas_" (str/replace (str id) "-" ""))]
    {:store (case backend
              "h2" {:backend :jdbc :dbtype "h2"
                    :dbname (str (File/createTempFile "cas-spike" "") "-db")
                    :table tbl :id id :user "sa" :password ""}
              "postgresql" {:backend :jdbc :dbtype "postgresql"
                            :host (env "SWITCHFIELD_TEST_PG_HOST")
                            :port (Integer/parseInt (or (env "SWITCHFIELD_TEST_PG_PORT") "5432"))
                            :dbname (env "SWITCHFIELD_TEST_PG_DATABASE")
                            ;; konserve-jdbc drops unknown spec keys (e.g. :sslmode), so TLS must be in the URL.
                            :jdbcUrl (pg-url)
                            :user (env "SWITCHFIELD_TEST_PG_USER")
                            :password (env "SWITCHFIELD_TEST_PG_PASSWORD")
                                                        :table tbl :id id})
     :schema-flexibility :write :keep-history? false
     :writer {:backend :self :writer-ownership :shared
              :require-fencing (if (= backend "postgresql") :global :machine)}}))

(def schema
  [{:db/ident :store/id :db/valueType :db.type/string :db/cardinality :db.cardinality/one
    :db/unique :db.unique/identity}
   {:db/ident :store/epoch :db/valueType :db.type/long :db/cardinality :db.cardinality/one}
   {:db/ident :run/note :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])

(defn epoch [conn] (d/q '[:find ?e . :where [_ :store/epoch ?e]] @conn))
(defn note [conn] (d/q '[:find ?n . :where [_ :run/note ?n]] @conn))
(defn rejected? [f] (try (f) false (catch Throwable _ true)))

(defn run-checks [conn cfg]
  (let [r (atom [])
        check! (fn [k ok] (swap! r conj [k (boolean ok)]))]
    (d/transact conn {:tx-data [{:store/id "s" :store/epoch 0}]})
    ;; 1 success via lookup ref
    (d/transact conn {:tx-data [[:db/cas [:store/id "s"] :store/epoch 0 1]]})
    (check! :cas-success-lookup-ref (= 1 (epoch conn)))
    ;; 2 stale expected value is rejected, epoch unchanged
    (check! :cas-stale-rejected
            (and (rejected? #(d/transact conn {:tx-data [[:db/cas [:store/id "s"] :store/epoch 0 2]]}))
                 (= 1 (epoch conn))))
    ;; 3 atomic with data: failing cas rolls back the accompanying datom
    (check! :cas-failure-rolls-back-data
            (and (rejected? #(d/transact conn {:tx-data [[:db/cas [:store/id "s"] :store/epoch 0 9]
                                                         {:run/note "should-not-land"}]}))
                 (nil? (note conn))))
    ;; 4 passing cas publishes data in the same tx
    (d/transact conn {:tx-data [[:db/cas [:store/id "s"] :store/epoch 1 1]
                                {:db/id -1 :run/note "published"}]})
    (check! :cas-with-data-commits (= "published" (note conn)))
    ;; 5 displaced runner: second connection bumps epoch, first connection's publish is rejected
    (let [conn2 (d/connect cfg)]
      (d/transact conn2 {:tx-data [[:db/cas [:store/id "s"] :store/epoch 1 2]]})
      (check! :displaced-publish-rejected
              (and (rejected? #(d/transact conn {:tx-data [[:db/cas [:store/id "s"] :store/epoch 1 1]
                                                           {:run/note "stale-writer"}]}))
                   (= "published" (note conn2))))
      (d/release conn2))
    ;; 6 concurrent acquire: 8 threads CAS 2->3, exactly one wins
    (let [wins (->> (range 8)
                    (mapv (fn [_] (future (not (rejected? #(d/transact conn {:tx-data [[:db/cas [:store/id "s"] :store/epoch 2 3]]}))))))
                    (mapv deref)
                    (filter true?) count)]
      (check! :concurrent-single-winner (and (= 1 wins) (= 3 (epoch conn)))))
    ;; 7 durable across reconnect
    (d/release conn)
    (let [c (d/connect cfg)]
      (check! :epoch-durable-after-reconnect (= 3 (epoch c)))
      (d/release c))
    @r))

(defn run-backend
  "Runs the checks and always cleans up. Returns an exit code; the caller exits."
  [backend]
  (let [cfg (config backend)
        conn (atom nil)]
    (try
      (d/create-database cfg)
      (reset! conn (d/connect cfg))
      (d/transact @conn {:tx-data schema})
      (let [res (run-checks @conn cfg)
            ok (every? second res)]
        (doseq [[k pass] res] (println (if pass "PASS" "FAIL") k))
        (println "RESULT" backend (if ok "VERIFIED" "FAILED"))
        (if ok 0 1))
      (catch Throwable t
        (println "ERROR" (.getMessage t))
        1)
      (finally
        (when @conn (try (d/release @conn) (catch Throwable _)))
        (try (d/delete-database cfg)
             (println "CLEANUP deleted" (get-in cfg [:store :table]))
             (catch Throwable t
               (println "CLEANUP FAILED" (get-in cfg [:store :table]) (.getMessage t))))))))

(defn -main [backend]
  (if (and (= backend "postgresql") (some (comp nil? env) pg-vars))
    (do (println "RESULT postgresql: NOT VERIFIED (skipped, SWITCHFIELD_TEST_PG_* unset)")
        (shutdown-agents) (System/exit 2))
    (let [code (run-backend backend)]
      (shutdown-agents)
      (System/exit code))))
