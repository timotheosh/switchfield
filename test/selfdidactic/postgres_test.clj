(ns selfdidactic.postgres-test
  "PostgreSQL store (task 3.6). Unreachable-host tests run everywhere. The
  [PG] tests need SWITCHFIELD_TEST_PG_{HOST,DATABASE,USER,PASSWORD} (PORT and
  SSLMODE optional, sslmode defaults to require here) and are skipped, with a
  visible message, when they are unset. The password is only ever read from
  the environment, through `password_env`."
  (:require [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [datahike.api :as dh]
            [selfdidactic.datahike :as sdh]
            [selfdidactic.postgres :as pg]
            [selfdidactic.runner-test :as runner-tests]
            [selfdidactic.state :as state]
            [selfdidactic.state-test :as state-tests])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.sql DriverManager]))

(defn- env [n] (let [v (System/getenv n)] (when-not (str/blank? v) v)))

(defn- redact [^String s]
  (let [pw (env "SWITCHFIELD_TEST_PG_PASSWORD")] (if pw (str/replace s pw "***") s)))
(defmacro ^:private with-stack-trace
  "Print the full redacted stack trace of anything thrown in body, then rethrow."
  [& body]
  `(try ~@body
        (catch Throwable t#
          (println (redact (with-out-str (.printStackTrace t# (java.io.PrintWriter. *out*)))))
          (throw t#))))
(def ^:private pg-vars
  ["SWITCHFIELD_TEST_PG_HOST" "SWITCHFIELD_TEST_PG_DATABASE"
   "SWITCHFIELD_TEST_PG_USER" "SWITCHFIELD_TEST_PG_PASSWORD"])

(defn- pg-enabled? [] (every? env pg-vars))

(defn- temp-dir [] (str (Files/createTempDirectory "sf-pg-" (make-array FileAttribute 0))))

(defn- error-of [f] (try (f) nil (catch clojure.lang.ExceptionInfo e e)))

(defn- root-param []
  (when-let [r (env "SWITCHFIELD_TEST_PG_SSLROOTCERT")]
    (str "&sslrootcert=" (java.net.URLEncoder/encode ^String r "UTF-8"))))
(defn- real-pg []
  (cond->
   {:host (env "SWITCHFIELD_TEST_PG_HOST")
   :port (Integer/parseInt (or (env "SWITCHFIELD_TEST_PG_PORT") "5432"))
   :database (env "SWITCHFIELD_TEST_PG_DATABASE")
   :user (env "SWITCHFIELD_TEST_PG_USER")
   :sslmode (or (env "SWITCHFIELD_TEST_PG_SSLMODE") "require")
   :password_env "SWITCHFIELD_TEST_PG_PASSWORD"}
    (env "SWITCHFIELD_TEST_PG_SSLROOTCERT") (assoc :sslrootcert (env "SWITCHFIELD_TEST_PG_SSLROOTCERT"))))

(defn- table-of [dir] (:table (sdh/scope-identity (#'state/h2-scope {:dir dir}))))

(defn- drop-table! [pgm table]
  (when-not (re-matches #"sf_[0-9a-f]{32}" table) (throw (ex-info "refusing to drop" {})))
  (with-open [c (DriverManager/getConnection
                 (str "jdbc:postgresql://" (:host pgm) ":" (:port pgm) "/" (:database pgm)
                      "?ssl=true&sslmode=" (:sslmode pgm) (root-param))
                 (doto (java.util.Properties.)
                   (.setProperty "user" (:user pgm))
                   (.setProperty "password" (env "SWITCHFIELD_TEST_PG_PASSWORD"))))
              st (.createStatement c)]
    (.execute st (str "DROP TABLE IF EXISTS \"" table "\""))))

(defn- assert-redacted [e & secrets]
  (is (some? e) "an error was raised")
  (is (= :remote-state-unavailable (:kind (ex-data e))))
  (is (nil? (ex-cause e)) "no cause chain")
  (let [text (str (ex-message e) (pr-str (ex-data e)))]
    (doseq [s secrets :when s]
      (is (not (str/includes? text s)) "no secret or endpoint in the error"))))

(deftest an-unreachable-host-fails-and-is-never-an-absent-store
  (let [dir (temp-dir)
        pgm {:host "127.0.0.1" :port 1 :database "nodb" :user "nouser" :password "s3cret-pw"}
        store (state/postgresql-store dir pgm)]
    (doseq [[label f] {"runs" #(state/runs store)
                       "unfinished-run" #(state/unfinished-run store)
                       "begin-run!" #(state/begin-run! store {:run-id "r" :generation 0 :baseline-tree "t"})}]
      (testing label
        (assert-redacted (error-of f) "s3cret-pw" "127.0.0.1" "nouser")))
    (testing "nothing is bound or created locally, and nothing falls back"
      (is (nil? (state/read-binding dir)))
      (is (not (.exists (java.io.File. dir "db")))))))

(deftest library-logs-never-carry-the-password
  (let [seen (atom nil)
        f (pg/redacting-log-fn (fn [_ _ _ _ lazy_] (reset! seen (force lazy_))))]
    (f "ns" nil :error nil {:data {:config {:store {:password "s3cret-pw" :jdbcUrl "jdbc:postgresql://h/d"}}}})
    (is (not (re-find #"s3cret-pw" (pr-str @seen))))))
(deftest konserve-saying-false-does-not-make-a-store-absent
  ;; Konserve's existence check can answer false on error. The probe decides, so
  ;; a false there must not turn an unreachable server into absence.
  (with-redefs [dh/database-exists? (constantly false)]
    (let [store (state/postgresql-store (temp-dir) {:host "127.0.0.1" :port 1 :database "d" :user "u"
                                                    :password "pw"})]
      (assert-redacted (error-of #(state/runs store)) "pw"))))

(deftest a-failing-selected-credential-source-is-an-error-not-absence
  (let [store (state/postgresql-store (temp-dir) {:host "127.0.0.1" :port 1 :database "d" :user "u"
                                                  :password_env "SWITCHFIELD_SURELY_UNSET_VAR"
                                                  :password "fallback-must-not-be-used"})
        e (error-of #(state/runs store))]
    (is (= :credential-unavailable (:kind (ex-data e))))))

(defmacro ^:private pg-test [name & body]
  `(deftest ~name
     (if (pg-enabled?)
       (do ~@body)
       (println "SKIPPED [PG]" '~name "(SWITCHFIELD_TEST_PG_* unset)"))))

(pg-test bad-credentials-raise-the-redacted-error-not-absence
  (let [dir (temp-dir)
        pgm (-> (real-pg) (dissoc :password_env) (assoc :password "definitely-wrong-pw"))
        store (state/postgresql-store dir pgm)]
    (doseq [f [#(state/runs store) #(state/unfinished-run store)
               #(state/begin-run! store {:run-id "r" :generation 0 :baseline-tree "t"})]]
      (assert-redacted (error-of f) "definitely-wrong-pw" (:host pgm) (:user pgm)))
    (testing "Konserve's own check does not report an error as a raised failure"
      (let [{:keys [id table]} (sdh/scope-identity (#'state/h2-scope {:dir dir}))
            cfg (sdh/store-config (merge (select-keys pgm [:host :port :database :user :sslmode :sslrootcert])
                                         {:backend :datahike-postgresql :id id :table table}))
            exists (try (dh/database-exists? (assoc-in cfg [:store :password] "definitely-wrong-pw"))
                        (catch Exception _ :threw))]
        (is (not (true? exists)) (str "Konserve check returned " exists))))
    (is (nil? (state/read-binding dir)))))

(pg-test a-genuinely-absent-store-reads-empty-and-only-begin-run-creates-it
  (let [dir (temp-dir)
        pgm (real-pg)
        store (state/postgresql-store dir pgm)
        table (table-of dir)
        probe #(pg/table-state! (:store (:cfg (#'state/pg-config store))) (env "SWITCHFIELD_TEST_PG_PASSWORD") table)]
    (try
      (is (= [] (state/runs store)))
      (is (nil? (state/unfinished-run store)))
      (is (= :absent (probe)) "reads created nothing")
      (is (nil? (state/read-binding dir)) "reads bound nothing")
      (let [eid (state/begin-run! store {:run-id "r1" :generation 2 :worktree? true :baseline-tree "t0"})]
        (is (= :present (probe)))
        (is (= :datahike-postgresql (:backend (state/read-binding dir))))
        (testing "the stage and cursor round trip on the real store"
          (state/record-stage! store eid {:group 0 :fingerprint "f" :entering {:g 0} :after-tree "t1"}
                               {:g 1 :redirects {} :context {}})
          (let [run (state/unfinished-run store)]
            (is (= [eid "r1" 2 1] [(:eid run) (:run-id run) (:generation run) (:g (:cursor run))]))
            (is (= [0] (mapv :group (:stages run)))))))
      (finally (drop-table! pgm table)))))

(pg-test the-probe-distinguishes-present-from-absent-with-a-parameterized-lookup
  (let [pgm (real-pg)
        cfg (:store (sdh/store-config (merge (select-keys pgm [:host :port :database :user :sslmode :sslrootcert])
                                             {:backend :datahike-postgresql :id (random-uuid) :table "sf_x"})))
        pw (env "SWITCHFIELD_TEST_PG_PASSWORD")]
    (is (= :absent (pg/table-state! cfg pw "sf_00000000000000000000000000000000")))
    (testing "a hostile table name is a value, not SQL, and matches nothing"
      (is (= :absent (pg/table-state! cfg pw "x\"; DROP TABLE y; --"))))
    (is (= :absent (pg/table-state! cfg pw "%")))))

;; ---- TLS (task 3.8) ----

(defn- pg-cfg [host mode]
  (:store (sdh/store-config (merge {:backend :datahike-postgresql :id (random-uuid) :table "sf_x"
                             :host host :port (:port (real-pg)) :database (env "SWITCHFIELD_TEST_PG_DATABASE")
                             :user (env "SWITCHFIELD_TEST_PG_USER") :sslmode mode}
                                                   (select-keys (real-pg) [:sslrootcert])))))

(deftest verify-full-is-the-default-and-reaches-the-driver-url
  (let [cfg (:store (sdh/store-config {:backend :datahike-postgresql :id (random-uuid) :table "sf_x"
                                       :host "h" :port 5432 :database "d" :user "u"}))]
    (is (str/includes? (:jdbcUrl cfg) "ssl=true&sslmode=verify-full"))
    (is (not (contains? cfg :password)))
    (is (not (str/includes? (:jdbcUrl cfg) "password")))
    (is (= "verify-full" (re-find #"(?<=sslmode=)[a-z-]+" (:jdbcUrl cfg))))
    (is (some? (error-of #(sdh/store-config {:backend :datahike-postgresql :id (random-uuid) :table "sf_x"
                                             :host "h" :port 5432 :database "d" :user "u" :sslmode "bogus"}))))))

;; SWITCHFIELD_TEST_PG_WRONG_HOST: an address of the same server that is not in
;; its certificate (for example the IP when the certificate names a DNS name).
(pg-test a-wrong-hostname-fails-verify-full-but-the-documented-override-connects
  (let [wrong (env "SWITCHFIELD_TEST_PG_WRONG_HOST")
        pw (env "SWITCHFIELD_TEST_PG_PASSWORD")
        none "sf_00000000000000000000000000000000"
        mode (env "SWITCHFIELD_TEST_PG_SSLMODE")
        override (if (contains? #{nil "verify-ca" "verify-full"} mode) "require" mode)]
    (if-not wrong
      (println "SKIPPED [PG] wrong-hostname (SWITCHFIELD_TEST_PG_WRONG_HOST unset)")
      (do
        (testing "override (no hostname check) reaches the server on the wrong name"
          (is (= :absent (pg/table-state! (pg-cfg wrong override) pw none))))
        (testing "verify-full on the same wrong name fails, redacted"
          (let [e (error-of #(pg/table-state! (pg-cfg wrong "verify-full") pw none))]
            (assert-redacted e pw wrong)))
        (testing "an explicit disable is refused by the server"
          (is (some? (error-of #(pg/table-state! (pg-cfg (:host (real-pg)) "disable") pw none)))))))))

;; ---- sslrootcert (task 10.1) ----
(defn- direct-connect-error
  "Connect with plain JDBC to `host` using `url-tail`; return the SQLException message or nil."
  [host url-tail]
  (try
    (with-open [_ (DriverManager/getConnection
                   (str "jdbc:postgresql://" host ":" (:port (real-pg)) "/" (:database (real-pg)) url-tail)
                   (doto (java.util.Properties.)
                     (.setProperty "user" (:user (real-pg)))
                     (.setProperty "password" (env "SWITCHFIELD_TEST_PG_PASSWORD"))))]
      nil)
    (catch java.sql.SQLException e (ex-message e))))
(pg-test verify-full-with-a-private-root-succeeds-and-the-wrong-host-name-fails
  (let [root (env "SWITCHFIELD_TEST_PG_SSLROOTCERT")
        wrong (env "SWITCHFIELD_TEST_PG_WRONG_HOST")
        pw (env "SWITCHFIELD_TEST_PG_PASSWORD")
        none "sf_00000000000000000000000000000000"]
    (if-not root
      (println "SKIPPED [PG] sslrootcert (SWITCHFIELD_TEST_PG_SSLROOTCERT unset)")
      (do
        (testing "verify-full on the real host name with the root succeeds"
          (is (= :absent (pg/table-state! (pg-cfg (:host (real-pg)) "verify-full") pw none))))
        (testing "verify-full without any root fails for the missing root, not the name"
          (let [msg (direct-connect-error (:host (real-pg)) "?ssl=true&sslmode=verify-full&sslrootcert=%2Fnonexistent%2Froot.crt")]
            (is (some-> msg (str/includes? "root certificate")))))
        (if-not wrong
          (println "SKIPPED [PG] sslrootcert wrong host (SWITCHFIELD_TEST_PG_WRONG_HOST unset)")
          (do
            (testing "the wrong host fails through the product with the redacted error"
              (assert-redacted (error-of #(pg/table-state! (pg-cfg wrong "verify-full") pw none))
                               pw wrong root))
            (testing "a direct JDBC check shows the failure is the host name, with the root accepted"
              (let [msg (direct-connect-error wrong (str "?ssl=true&sslmode=verify-full" (root-param)))]
                (is (some? msg) "connection refused")
                (is (not (str/includes? msg "root certificate")) "the root was read and trusted")
                (is (re-find #"(?i)host ?name|subject alternative|verification" msg))
                (is (not (some->> (direct-connect-error wrong (str "?ssl=true&sslmode=verify-ca" (root-param)))
                                  (re-find #"(?i)ssl|certificate|host ?name")))
                    "the same host passes the TLS handshake under verify-ca, so only the name differs")))))))))
;; ---- contract suites and scope isolation (task 3.10) ----

(defn- with-dropped-tables
  "Run `f` with every branch dir that opens a PostgreSQL store recorded, then
  drop those scopes' tables, whatever happened."
  [f]
  (let [dirs (atom #{}) open state/postgresql-store]
    (try
      (with-redefs [state/postgresql-store (fn [dir pgm] (swap! dirs conj dir) (open dir pgm))]
        (f))
      (finally
        (doseq [dir @dirs] (drop-table! (real-pg) (table-of dir)))))))

(pg-test persistence-and-runner-contracts-on-datahike-postgresql
  ;; Each contract test gets its own uniquely named scopes (fresh temp dirs) and
  ;; its tables are dropped afterwards.
  (doseq [var (for [ns ['selfdidactic.state-test 'selfdidactic.runner-test]
                    var (vals (ns-interns ns)) :when (:test (meta var))]
                var)]
    (with-dropped-tables
      #(binding [state-tests/*backend* "datahike-postgresql" state-tests/*postgresql* (real-pg)
                 runner-tests/*backend* "datahike-postgresql" runner-tests/*postgresql* (real-pg)]
         (t/test-vars [var])))))

(pg-test two-scopes-in-one-database-do-not-see-each-other
  (let [a (temp-dir) b (temp-dir)
        sa (state/postgresql-store a (real-pg))
        sb (state/postgresql-store b (real-pg))]
    (try
      (state/begin-run! sa {:run-id "run-a" :generation 0 :baseline-tree "ta"})
      (is (= [] (state/runs sb)) "b sees nothing of a")
      (state/begin-run! sb {:run-id "run-b" :generation 0 :baseline-tree "tb"})
      (is (= ["run-a"] (mapv :run-id (state/runs sa))))
      (is (= ["run-b"] (mapv :run-id (state/runs sb))))
      (state/finish-run! sa (:eid (state/unfinished-run sa)) :success)
      (is (nil? (state/unfinished-run sa)))
      (is (= "run-b" (:run-id (state/unfinished-run sb))) "finishing a leaves b untouched")
      (is (not= (table-of a) (table-of b)))
      (finally (drop-table! (real-pg) (table-of a)) (drop-table! (real-pg) (table-of b))))))
;; ---- Run lock (task 4.3) ----
(defn- scope-key [scope] (pg/lock-key (sdh/scope-digest (pg/run-lock-scope scope))))
(deftest the-run-lock-key-is-derived-from-the-scope-and-distinct-per-scope
  (let [scopes (mapv #(pr-str ["host" (str "/branches/" %)]) (range 200))
        keys* (mapv scope-key scopes)]
    (is (= (scope-key (first scopes)) (scope-key (first scopes))) "deterministic")
    (is (= (count keys*) (count (set keys*))) "distinct scopes, distinct keys")
    (is (every? int? keys*))
    (is (not= (pg/lock-key (sdh/scope-digest (first scopes))) (first keys*))
        "the domain tag keeps it apart from the bare scope digest")))
(deftest a-lock-key-splits-into-the-classid-and-objid-pg-locks-reports
  (doseq [k [0 1 -1 Long/MAX_VALUE Long/MIN_VALUE 0x123456789abcdef0]]
    (let [[c o] (#'pg/key-parts k)]
      (is (<= 0 c 0xFFFFFFFF)) (is (<= 0 o 0xFFFFFFFF))
      (is (= k (unchecked-long (bit-or (bit-shift-left c 32) o)))))))
(deftest an-unreachable-server-makes-the-run-lock-the-redacted-error
  (let [e (error-of #(pg/try-lock! {:jdbcUrl "jdbc:postgresql://127.0.0.1:1/nodb?ssl=true&sslmode=require"
                                    :user "nouser"} "s3cret-pw" 1))]
    (assert-redacted e "s3cret-pw" "127.0.0.1" "nouser")))
(deftest a-closed-lock-session-is-not-held
  (is (false? (pg/lock-held? {:conn (java.lang.reflect.Proxy/newProxyInstance
                                           (.getClassLoader java.sql.Connection) (into-array [java.sql.Connection])
                                           (reify java.lang.reflect.InvocationHandler
                                             (invoke [_ _ m _] (if (= "isClosed" (.getName m)) true nil))))
                              :key 1 :pid 1}))))
(defn- real-store [dir] (state/postgresql-store dir (real-pg)))
(pg-test the-run-lock-is-exclusive-per-scope-parallel-across-scopes-and-released-on-close
  (let [d1 (temp-dir) d2 (temp-dir)
        s1 (real-store d1) s1b (real-store d1) s2 (real-store d2)
        a (state/run-lock! s1)]
    (try
      (is (:conn a) "first run takes the lock")
      (is (state/run-lock-held? a))
      (is (= {:held? false} (state/run-lock! s1b)) "a second run on the same scope is refused")
      (let [b (state/run-lock! s2)]
        (try (is (:conn b) "a distinct scope runs in parallel")
             (finally (state/release-run-lock! b))))
      (state/release-run-lock! a)
      (is (not (state/run-lock-held? a)) "a released lock reads as lost")
      (let [c (state/run-lock! s1b)]
        (try (is (:conn c) "the scope can be locked again after release")
             (finally (state/release-run-lock! c))))
      (finally (state/release-run-lock! a)))))
(pg-test a-terminated-lock-session-is-detected-and-frees-the-scope
  (let [d (temp-dir)
        store (real-store d)
        a (state/run-lock! store)]
    (try
      (is (state/run-lock-held? a))
      (with-open [c (DriverManager/getConnection
                     (str "jdbc:postgresql://" (:host (real-pg)) ":" (:port (real-pg)) "/" (:database (real-pg))
                          "?ssl=true&sslmode=" (:sslmode (real-pg)) (root-param))
                     (doto (java.util.Properties.)
                       (.setProperty "user" (:user (real-pg)))
                       (.setProperty "password" (env "SWITCHFIELD_TEST_PG_PASSWORD"))))
                  ps (.prepareStatement c "SELECT pg_terminate_backend(?)")]
        (.setInt ps 1 (:pid a))
        (.close (.executeQuery ps)))
      (is (not (state/run-lock-held? a)) "the lost session is detectable")
      (let [b (state/run-lock! store)]
        (try (is (:conn b) "the server dropped the lock with the session")
             (finally (state/release-run-lock! b))))
      (finally (state/release-run-lock! a)))))
(pg-test a-displaced-runners-publish-is-rejected-by-the-epoch
  (let [dir (temp-dir)
        pgm (real-pg)
        store (state/postgresql-store dir pgm)
        table (table-of dir)]
    (try
      (let [old (state/acquire-epoch! store)
            eid (state/begin-run! old {:run-id "r1" :generation 0 :worktree? true :baseline-tree "t0"})
            new (state/acquire-epoch! store)
            stage {:group 0 :fingerprint "f" :entering {:g 0} :after-tree "t1"}]
        (is (= 1 (:epoch old)))
        (is (= 2 (:epoch new)))
        (is (= :ownership-lost
               (:kind (ex-data (error-of #(state/record-stage! old eid stage {:g 1 :redirects {} :context {}}))))))
        (state/record-stage! new eid stage {:g 1 :redirects {} :context {}})
        (is (= [0] (mapv :group (:stages (state/unfinished-run store))))))
      (finally (drop-table! pgm table)))))
;; ---- Ownership loss (task 4.6) ----
(pg-test terminating-the-lock-session-kills-the-agent-and-ends-the-run-ownership-lost
  ;; `env` is the string->env-var fn of this ns: never shadow it (a map there made setProperty NPE).
  ;; The Datahike connection stays open; only the advisory-lock session is terminated.
  (binding [runner-tests/*backend* "datahike-postgresql"
            runner-tests/*postgresql* (real-pg)]
    (let [renv (#'runner-tests/setup!)
          started (str (:dir renv) "/started")
          agent {:impl (#'runner-tests/script-agent (str "cat >/dev/null; touch " started "; sleep 30"))}
          run (future (#'runner-tests/run-it! renv agent [runner-tests/step-impl] {:lease-poll-ms 100}))
          [classid objid] (#'pg/key-parts (scope-key (#'state/h2-scope (real-store (:dir renv)))))]
      (try
        (with-stack-trace
        (while (not (.exists (java.io.File. ^String started))) (Thread/sleep 20))
        (with-open [c (DriverManager/getConnection
                       (str "jdbc:postgresql://" (:host (real-pg)) ":" (:port (real-pg)) "/" (:database (real-pg))
                            "?ssl=true&sslmode=" (:sslmode (real-pg)) (root-param))
                       (doto (java.util.Properties.)
                         (.setProperty "user" (:user (real-pg)))
                         (.setProperty "password" (env "SWITCHFIELD_TEST_PG_PASSWORD"))))
                    ps (.prepareStatement c "SELECT pg_terminate_backend(pid) FROM pg_locks WHERE locktype = 'advisory' AND classid::bigint = ? AND objid::bigint = ? AND granted")]
          (.setLong ps 1 classid) (.setLong ps 2 objid)
          (.close (.executeQuery ps)))
        (is (= :ownership-lost (:status (deref run 15000 :hung)))))
        (finally (drop-table! (real-pg) (table-of (:dir renv))))))))

;; ---- Feedback completion is one serialized read-modify-write (task 4.7) ----

(pg-test concurrent-feedback-completions-lose-no-update
  (let [dir (temp-dir)
        pgm (real-pg)
        table (table-of dir)]
    (try ((requiring-resolve 'selfdidactic.datahike-test/check-concurrent-feedback-writers!)
          (state/postgresql-store dir pgm))
         (finally (drop-table! pgm table)))))
