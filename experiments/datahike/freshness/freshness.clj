(ns freshness
  "Task 1.3 (R6.10): cross-JVM freshness on Datahike 0.8.1804 / Konserve 0.9.378 / konserve-jdbc 0.2.101.
   JVM A holds a connection and reads; JVM B commits (acknowledged); then A
   (1) takes a new snapshot from the held connection, (2) releases and reconnects.
   Run: clojure -M -m freshness h2 | postgresql
   PostgreSQL needs SWITCHFIELD_TEST_PG_{HOST,DATABASE,USER,PASSWORD} (PORT optional); exits 2 when unset.
   H2 is opened with AUTO_SERVER=TRUE because embedded H2 allows only one opening process."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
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
        tbl (str "sf_fresh_" (str/replace (str id) "-" ""))]
    {:store (case backend
              "h2" {:backend :jdbc :dbtype "h2"
                    :dbname (str (File/createTempFile "fresh-spike" "") "-db;AUTO_SERVER=TRUE")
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

(def schema [{:db/ident :run/note :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])

(defn notes [conn] (set (d/q '[:find [?n ...] :where [_ :run/note ?n]] (d/db conn))))

;; --- child roles -----------------------------------------------------------
(defn role-b [cfg note]
  (let [c (d/connect cfg)]
    (d/transact c {:tx-data [{:run/note note}]})
    (println "ACK" note)                     ; transact returned = acknowledged
    (d/release c)
    (shutdown-agents) (System/exit 0)))

(defn role-a [cfg]
  (let [held (d/connect cfg)
        say (fn [& xs] (println (str "@@" (pr-str (vec xs)))) (flush))]
    (say :ready (notes held))
    (loop []
      (when-let [line (read-line)]
        (case line
          "held"      (say :held (notes held))
          "reconnect" (do (d/release held)
                          (let [c (d/connect cfg)] (say :reconnect (notes c)) (d/release c)))
          "quit"      (do (shutdown-agents) (System/exit 0)))
        (recur)))))

;; --- orchestrator ------------------------------------------------------------
(defn redact
  "Config safe for argv: the password never leaves the environment."
  [cfg] (update cfg :store dissoc :password))
(defn restore
  "Child side: put the password back from the inherited environment."
  [cfg]
  (if (= :postgresql (keyword (get-in cfg [:store :dbtype])))
    (assoc-in cfg [:store :password] (env "SWITCHFIELD_TEST_PG_PASSWORD"))
    (assoc-in cfg [:store :password] "")))
(defn spawn [role cfg & args]
  (-> (ProcessBuilder. ^java.util.List
       (into ["java" "-cp" (System/getProperty "java.class.path") "clojure.main" "-m" "freshness" role (pr-str (redact cfg))] args))
      (.redirectError java.lang.ProcessBuilder$Redirect/INHERIT)
      (.start)))

(defn -main [& [backend role-or-cfg cfg-str note]]
  (case backend
    "a" (role-a (restore (edn/read-string role-or-cfg)))
    "b" (role-b (restore (edn/read-string role-or-cfg)) cfg-str)
    (do
      (when (and (= backend "postgresql") (some (comp nil? env) pg-vars))
        (println "RESULT postgresql: NOT VERIFIED (skipped, SWITCHFIELD_TEST_PG_* unset)")
        (System/exit 2))
      (let [cfg (config backend)]
        (d/create-database cfg)
        (let [c (d/connect cfg)] (d/transact c {:tx-data schema}) (d/release c))
        (let [a (spawn "a" cfg)
              ain (io/writer (.getOutputStream a))
              aout (io/reader (.getInputStream a))
              line (fn [] (loop [l (.readLine aout)] (if (str/starts-with? l "@@") (edn/read-string (subs l 2)) (recur (.readLine aout)))))
              ask (fn [cmd] (.write ain (str cmd "\n")) (.flush ain) (line))
              b-commit (fn [n] (let [p (spawn "b" cfg n)]
                                 (let [out (slurp (.getInputStream p))
                                       rc (.waitFor p)]
                                   (print out) (and (zero? rc) (str/includes? out (str "ACK " n))))))]
          (try
            (println "A initial:" (line))
            (let [ack1 (b-commit "c1")
                  [_ held] (ask "held")
                  [_ recon] (ask "reconnect")
                  ack2 (b-commit "c2")
                  [_ recon2] (ask "reconnect")]
              (println "B acked c1:" ack1 "| A held conn sees:" held "=> held-connection fresh?" (contains? held "c1"))
              (println "A reconnect sees:" recon "=> reconnecting reader fresh?" (and (contains? recon "c1")))
              (println "B acked c2:" ack2 "| A second reconnect sees:" recon2 "=>" (contains? recon2 "c2"))
              (println "RESULT" backend
                       "held-fresh=" (contains? held "c1")
                       "reconnect-fresh=" (and (contains? recon "c1") (contains? recon2 "c2"))))
            (catch Throwable t (println "ERROR" t) (.printStackTrace t))
            (finally
              (try (ask "quit") (catch Throwable _))
              (.destroy a)
              (try (d/delete-database cfg) (catch Throwable _))
              (shutdown-agents) (System/exit 0))))))))
