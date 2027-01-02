(ns selfdidactic.postgres
  "Direct PostgreSQL probe, run before any Datahike or Konserve existence check.
  Konserve's `database-exists?` can swallow an exception and answer false, so
  it must never decide absence. The probe opens a plain JDBC connection with
  the store's own URL (TLS settings included), runs `SELECT 1`, then looks the
  scope's table up through `DatabaseMetaData`, with the table name as a value
  and never spliced into SQL.

  Every failure here is the redacted `:remote-state-unavailable` error: a
  generic message, no cause, no URL, no user, no password."
  (:require [selfdidactic.redact :as redact]
            [taoensso.trove :as trove])
  (:import [java.sql DriverManager]
           [java.util Properties]))
(defn redacting-log-fn
  "Calculate a Trove log-fn that redacts the data and error of every event
  before `log-fn` sees them. Datahike logs its whole config, password included,
  when it raises `:db-does-not-exist`."
  [log-fn]
  (fn [ns coords level id lazy_]
    (log-fn ns coords level id
            (delay (cond-> (force lazy_)
                     true (update :data #(some-> % redact/data))
                     (:error (force lazy_)) (update :error redact/throwable))))))
(defonce ^:private installed
  (trove/set-log-fn! (redacting-log-fn trove/*log-fn*)))

(defn unavailable
  "Calculate the redacted error for an unreachable, untrusted or unauthorized
  server. It carries no cause on purpose."
  []
  (ex-info "Unable to access PostgreSQL state; check the server, TLS settings and credentials"
           {:kind :remote-state-unavailable}))

(defn- connect! [url user password]
  (let [props (doto (Properties.)
                (.setProperty "user" (str user))
                (.setProperty "password" password)
                (.setProperty "connectTimeout" "5")
                (.setProperty "loginTimeout" "10")
                (.setProperty "socketTimeout" "15"))]
    (DriverManager/getConnection url props)))

(defn table-state!
  "Action: `:present` when `table` exists in the connection's current schema,
  `:absent` when the server is healthy and it does not. Any failure to connect,
  negotiate TLS, authenticate or query throws `unavailable`."
  [{:keys [jdbcUrl user]} password table]
  (try
    (with-open [conn (connect! jdbcUrl user password)]
      (with-open [st (.createStatement conn)] (.close (.executeQuery st "SELECT 1")))
      (with-open [rs (.getTables (.getMetaData conn) nil (.getSchema conn) table
                                 (into-array String ["TABLE"]))]
        ;; The name argument is a LIKE pattern where "_" is a wildcard, so compare exactly.
        (if (loop [] (cond (not (.next rs)) false
                           (= table (.getString rs "TABLE_NAME")) true
                           :else (recur)))
          :present
          :absent)))
    (catch Exception _ (throw (unavailable)))))

;; --- Run lock ----------------------------------------------------------------
;; A session-level advisory lock on a dedicated plain-JDBC connection, apart from
;; Datahike's pool. The server drops the lock when the session ends, so a crash
;; or a lost connection releases it. The lock is keyed on the scope digest.

(defn lock-key
  "Calculate the advisory-lock key (a signed 64-bit long) from the first 8 bytes
  of the scope's SHA-256 `digest`. A prefix-free domain tag keeps it from
  colliding with other users of the digest, so the caller passes the digest of
  the tagged scope (see `run-lock-scope`). Distinct scopes give distinct keys
  up to a 2^-64 collision chance, which only ever makes two scopes serialize."
  [^bytes digest]
  (.getLong (java.nio.ByteBuffer/wrap digest)))

(defn run-lock-scope
  "Calculate the string whose digest keys the run lock for `scope`."
  [scope]
  (str "switchfield-run-lock:" scope))

(defn- key-parts
  "Calculate the [classid objid] pair pg_locks shows for a bigint advisory key."
  [k]
  [(bit-and (unsigned-bit-shift-right k 32) 0xFFFFFFFF) (bit-and k 0xFFFFFFFF)])

(defn try-lock!
  "Action: open a dedicated connection and take the session advisory lock `k`
  without waiting. Returns {:conn :key :pid} when taken, nil when another
  session holds it. Any failure to connect or query throws `unavailable`."
  [{:keys [jdbcUrl user]} password k]
  (let [conn (try (connect! jdbcUrl user password)
                  (catch Exception _ (throw (unavailable))))]
    (try
      (with-open [st (.prepareStatement conn "SELECT pg_try_advisory_lock(?), pg_backend_pid()")]
        (.setLong st 1 k)
        (with-open [rs (.executeQuery st)]
          (.next rs)
          (if (.getBoolean rs 1)
            {:conn conn :key k :pid (.getInt rs 2)}
            (do (.close conn) nil))))
      (catch Exception _ (try (.close conn) (catch Exception _)) (throw (unavailable))))))

(defn lock-held?
  "Action: true only while the lock's session is alive and the server still
  lists the lock as granted to it. A lost connection, a terminated backend or
  any query failure answers false, so callers can fence on it."
  [{:keys [^java.sql.Connection conn key pid]}]
  (try
    (and (not (.isClosed conn))
         (let [[c o] (key-parts key)]
           (with-open [st (.prepareStatement
                           conn
                           (str "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND granted"
                                " AND pid = ? AND objsubid = 1 AND classid::bigint = ? AND objid::bigint = ?"))]
             (.setInt st 1 pid) (.setLong st 2 c) (.setLong st 3 o)
             (with-open [rs (.executeQuery st)]
               (.next rs) (= 1 (.getLong rs 1))))))
    (catch Exception _ false)))

(defn unlock!
  "Action: release the lock by closing its session; never throws."
  [{:keys [^java.sql.Connection conn]}]
  (try (.close conn) (catch Exception _ nil)))
