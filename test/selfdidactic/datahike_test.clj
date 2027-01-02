(ns selfdidactic.datahike-test
  (:require [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [selfdidactic.datahike :as dh]
            [selfdidactic.feedback :as feedback]
            [selfdidactic.git-test :as gt]
            [selfdidactic.harness :as harness]
            [selfdidactic.runner-test :as runner-tests]
            [selfdidactic.state :as state]
            [selfdidactic.state-test :as state-tests])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- round-trip [v] (dh/decode :run/cursor (dh/encode :run/cursor v)))

(defrecord Secret [token])

(defn- error-of [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e e)))

(deftest round-trips-runner-shaped-values
  (testing "keyword and integer keys, sets, lists, nil and empties"
    (let [v {:g 0 :redirects {1 :a "x" nil} :context {}
             :feedback [{:id "f1" :sources #{:a :b} :items '(1 2 3) :none nil :empty []}]
             'sym 1N 2.5 0.0 -7 3}
          out (round-trip v)]
      (is (= v out))
      (is (list? (get-in out [:feedback 0 :items])))
      (is (vector? (get-in out [:feedback 0 :empty])))
      (is (set? (get-in out [:feedback 0 :sources])))
      (is (contains? (:redirects out) 1))))
  (testing "nil and scalar roots"
    (is (nil? (round-trip nil)))
    (is (= "" (round-trip "")))
    (is (= :k (round-trip :k))))
  (testing "Unicode and large strings"
    (let [uni "héllo \u2603 \uD83D\uDE00 \"quoted\" \\ \n\t"
          big (apply str (repeat 2000000 "ab\u00e9"))]
      (is (= uni (round-trip uni)))
      (is (= big (round-trip big))))))

(deftest rejects-unsupported-values-without-leaking-them
  (doseq [[label v] {"object" (Object.) "uuid" (random-uuid) "inst" (java.util.Date.)
                     "nan" Double/NaN "fn" inc "record" (->Secret "secret-token")}]
    (let [e (error-of #(dh/encode :interval/result {:nested [v]}))]
      (is (some? e) label)
      (is (= {:kind :unsupported-value :field :interval/result}
             (select-keys (ex-data e) [:kind :field])) label)
      (is (str/includes? (ex-message e) ":interval/result") label)
      (is (not (str/includes? (str (ex-message e) (pr-str (ex-data e))) "secret-token")) label))))

(deftest decode-is-strict
  (doseq [s ["[1 #inst \"2020-01-01\"]" "[1 #uuid \"00000000-0000-0000-0000-000000000000\"]"
             "[1 #user/tag 1]" "[2 :x]" "[1]" "{:a 1}" "[1 :x" "#=(+ 1 2)"]]
    (let [e (error-of #(dh/decode :run/feedback s))]
      (is (= {:kind :corrupt-value :field :run/feedback} (select-keys (ex-data e) [:kind :field])) s)
      (is (not (str/includes? (ex-message e) "tag")) s))))

(deftest schema-is-strict-and-covers-encoded-attributes
  (let [by-ident (into {} (map (juxt :db/ident identity)) dh/schema)]
    (is (= (count dh/schema) (count by-ident)))
    (is (every? :db/valueType dh/schema))
    (is (every? #(= :db.type/string (:db/valueType (by-ident %))) dh/encoded-attrs))))

(deftest store-config-is-a-secret-free-calculation
  (let [id (random-uuid)
        h2 (dh/store-config {:backend :datahike-h2 :path "/tmp/x/db/state" :id id :table "sf_abc"})
        pg {:backend :datahike-postgresql :host "db.example.com" :port 5432 :database "sf"
            :user "u" :id id :table "sf_abc"}
        cfg (dh/store-config pg)]
    (is (= :machine (get-in h2 [:writer :require-fencing])))
    (is (= :write (:schema-flexibility h2)))
    (is (false? (:keep-history? h2)))
    (testing "PostgreSQL defaults to verify-full, TLS only in the URL, no password"
      (is (= :global (get-in cfg [:writer :require-fencing])))
      (is (str/ends-with? (get-in cfg [:store :jdbcUrl]) "?ssl=true&sslmode=verify-full"))
      (is (not-any? #(contains? (:store cfg) %) [:ssl :sslmode :password])))
    (testing "invalid inputs fail before any I/O"
      (doseq [bad [(assoc pg :sslmode "bogus") (assoc pg :table "x; drop table y") (assoc pg :port 0)
                   (assoc pg :host "h/../x") (assoc pg :database "d?x=1") {:backend :mvstore}]]
        (is (= :invalid-config (:kind (ex-data (error-of #(dh/store-config bad))))))))))

(deftest sslrootcert-is-url-encoded-into-the-jdbc-url-and-validated
  (let [f (java.io.File/createTempFile "root ca" ".crt")
        pg {:backend :datahike-postgresql :host "db.example.com" :port 5432 :database "sf"
            :user "u" :id (random-uuid) :table "sf_abc"}
        url (get-in (dh/store-config (assoc pg :sslrootcert (.getPath f))) [:store :jdbcUrl])]
    (try
      (is (str/ends-with? url (str "?ssl=true&sslmode=verify-full&sslrootcert="
                                   (java.net.URLEncoder/encode (.getPath f) "UTF-8"))))
      (is (str/includes? url "%2F"))
      (doseq [bad [(str (.getPath f) "&sslmode=disable") (str (.getPath f) "?x=1") (str (.getPath f) "#")
                   (str (.getPath f) "%26") "" "  " "/nonexistent/root.crt" (.getParent f) 5]]
        (let [e (error-of #(dh/store-config (assoc pg :sslrootcert bad)))]
          (is (= :sslrootcert (:field (ex-data e))) (pr-str bad))
          (is (not (str/includes? (ex-message e) "nonexistent")))))
      (finally (.delete f)))))
(def ^:private leaf
  (gen/one-of [(gen/return nil) gen/boolean gen/small-integer gen/string gen/keyword gen/keyword-ns
               (gen/double* {:NaN? false :infinite? false})]))

(def ^:private value
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of [(gen/vector inner) (gen/fmap #(apply list %) (gen/vector inner))
                  (gen/set inner {:max-elements 4})
                  (gen/map (gen/one-of [gen/small-integer gen/keyword gen/string]) inner)]))
   leaf))

(defspec codec-round-trips-supported-values 200
  (prop/for-all [v value] (= v (round-trip v))))

(deftest h2-adapter-reopens-ids-and-reports-a-held-file-as-busy
  (let [store (state/local-store "datahike-h2"
                                 (str (Files/createTempDirectory "sf-dh-" (make-array FileAttribute 0))))
        eid (state/begin-run! store {:run-id "r1" :generation 0 :worktree? true :baseline-tree "t0"})
        file (str (java.io.File. (:dir store) "db/datahike/state"))
        holder (-> (ProcessBuilder. ["java" "-cp" (System/getProperty "java.class.path") "clojure.main" "-e"
                                     (str "(with-open [c (java.sql.DriverManager/getConnection "
                                          (pr-str (str "jdbc:h2:" file))
                                          " \"sa\" \"\")] (println :held) (flush) (read-line))")])
                   (.redirectErrorStream true) .start)
        out (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream holder)))]
    (try
      (is (= eid (:eid (state/unfinished-run store))) "ids are stable across reopen")
      (is (= eid (:eid (state/unfinished-run store))))
      (while (not= ":held" (.readLine out)))
      (is (= :state-busy (:kind (ex-data (error-of #(state/unfinished-run store))))))
      (finally (.destroy holder)))
    (is (= "r1" (:run-id (state/unfinished-run store))) "readable again once released")))

(defn- h2-store []
  (state/local-store "datahike-h2" (str (Files/createTempDirectory "sf-dh-" (make-array FileAttribute 0)))))
(def ^:private start {:g 0 :redirects {} :context {}})
(def ^:private stage0 {:group 0 :fingerprint "f0" :entering start :after-tree "t1"})
(deftest h2-stage-and-cursor-roll-back-together-on-an-invalid-value
  (let [store (h2-store)
        eid (state/begin-run! store {:run-id "r1" :generation 0 :worktree? true :baseline-tree "t0"})]
    (state/record-stage! store eid stage0 {:g 1 :redirects {} :context {}})
    (testing "an unencodable cursor and a mistyped stage both leave stages and cursor untouched"
      (is (some? (error-of #(state/record-stage! store eid (assoc stage0 :group 1)
                                                 {:g 2 :context {:bad (Object.)}}))))
      (is (thrown? Exception (state/record-stage! store eid (assoc stage0 :group "x") {:g 2})))
      (let [run (state/unfinished-run store)]
        (is (= [stage0] (:stages run)))
        (is (= 1 (:g (:cursor run))))))))
(deftest h2-ids-are-stable-across-reopen
  (let [store (h2-store)
        eid (state/begin-run! store {:run-id "r1" :generation 0 :worktree? true :baseline-tree "t0"})
        iv (:interval (state/open-interval! store eid 0))]
    (dotimes [_ 2]
      (let [run (state/unfinished-run store)]
        (is (= eid (:eid run)))
        (is (= [iv] (mapv :db/id (:intervals run))))))
    (is (= [eid] (mapv :eid (state/runs store))))))
(deftest h2-run-resumes-in-a-separate-jvm-with-its-run-id-and-completed-stages
  (let [store (h2-store)
        eid (state/begin-run! store {:run-id "r-resume" :generation 3 :worktree? true :baseline-tree "t0"})
        _ (state/record-stage! store eid stage0 {:g 1 :redirects {} :context {}})
        _ (state/record-stage! store eid (assoc stage0 :group 1 :fingerprint "f1") {:g 2 :redirects {} :context {}})
        expr (str "(require 'selfdidactic.state) (let [r (selfdidactic.state/unfinished-run "
                  "(selfdidactic.state/local-store \"datahike-h2\" " (pr-str (:dir store)) "))] "
                  "(println \"RESULT\" (pr-str [(select-keys r [:eid :run-id :generation :cursor]) (mapv :group (:stages r))])))")
        p (-> (ProcessBuilder. ["java" "-cp" (System/getProperty "java.class.path") "clojure.main" "-e" expr])
              (.redirectErrorStream true) .start)
        lines (vec (line-seq (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream p)))))
        done? (.waitFor p 90 java.util.concurrent.TimeUnit/SECONDS)]
    (is done? "child JVM finished")
    (is (zero? (.exitValue p)) (str/join "\n" (map #(subs % 0 (min 300 (count %))) lines)))
    (let [[run groups] (some->> lines (filter #(str/starts-with? % "RESULT ")) last (#(subs % 7)) read-string)]
      (is (= {:eid eid :run-id "r-resume" :generation 3 :cursor {:g 2 :redirects {} :context {}}} run))
      (is (= [0 1] groups) "stages the parent completed are skipped on resume"))))
(deftest persistence-and-runner-contracts-on-datahike-h2
  (binding [state-tests/*backend* "datahike-h2" runner-tests/*backend* "datahike-h2"]
    (t/test-vars (for [ns ['selfdidactic.state-test 'selfdidactic.runner-test]
                       var (vals (ns-interns ns)) :when (:test (meta var))]
                   var))))
(deftest h2-interval-is-durably-readable-from-another-jvm-once-opened
  (let [store (h2-store)
        eid (state/begin-run! store {:run-id "r-iv" :generation 0 :worktree? true :baseline-tree "t0"})
        iv (:interval (state/open-interval! store eid 0))
        expr (str "(require 'selfdidactic.state) (println \"RESULT\" (pr-str (mapv (juxt :db/id :interval/status) "
                  "(:intervals (selfdidactic.state/unfinished-run (selfdidactic.state/local-store \"datahike-h2\" "
                  (pr-str (:dir store)) "))))))")
        p (-> (ProcessBuilder. ["java" "-cp" (System/getProperty "java.class.path") "clojure.main" "-e" expr])
              (.redirectErrorStream true) .start)
        lines (vec (line-seq (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream p)))))
        done? (.waitFor p 90 java.util.concurrent.TimeUnit/SECONDS)]
    (is done? "child JVM finished")
    (is (= [[iv :open]] (some->> lines (filter #(str/starts-with? % "RESULT ")) last (#(subs % 7)) read-string)))))
(deftest h2-runner-opens-the-interval-durably-before-dispatching-the-agent
  (binding [runner-tests/*backend* "datahike-h2"]
    (let [env (#'runner-tests/setup!)
          seen (atom nil)
          start harness/start]
      (with-redefs [harness/start (fn [argv dir & [opts]]
                                    (when (:stdin opts)
                                      (reset! seen (mapv :interval/status
                                                         (:intervals (state/unfinished-run
                                                                      (state/local-store "datahike-h2" (:dir env)))))))
                                    (start argv dir opts))]
        (#'runner-tests/run-it! env {:impl (#'runner-tests/script-agent "cat >/dev/null")} [runner-tests/step-impl]))
      (is (= [:open] @seen) "a second connection saw the open interval at dispatch"))))
(deftest h2-busy-store-aborts-the-run-before-dispatch-and-releases-the-lock
  (binding [runner-tests/*backend* "datahike-h2"]
    (let [env (#'runner-tests/setup!)
          store (state/local-store "datahike-h2" (:dir env))
          _ (state/begin-run! store {:run-id "r1" :generation 0 :worktree? false :baseline-tree "t0"})
          file (str (java.io.File. (:dir store) "db/datahike/state"))
          holder (-> (ProcessBuilder. ["java" "-cp" (System/getProperty "java.class.path") "clojure.main" "-e"
                                       (str "(with-open [c (java.sql.DriverManager/getConnection "
                                            (pr-str (str "jdbc:h2:" file))
                                            " \"sa\" \"\")] (println :held) (flush) (read-line))")])
                     (.redirectErrorStream true) .start)
          out (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream holder)))
          launched? (atom false)]
      (try
        (while (not= ":held" (.readLine out)))
        (with-redefs [harness/start (fn [& _] (reset! launched? true) (throw (ex-info "dispatched" {})))]
          (is (= :state-busy
                 (:kind (ex-data (error-of #(#'runner-tests/run-it! env {:impl (#'runner-tests/script-agent "true")}
                                                                    [runner-tests/step-impl])))))))
        (is (false? @launched?))
        (is (not (.exists (java.io.File. (str (:dir env)) "lock"))))
        (finally (.destroy holder))))))
(deftest h2-reading-a-branch-that-never-ran-creates-no-db-directory
  (let [store (h2-store)
        db-dir (java.io.File. (str (:dir store)) "db")]
    (is (= [] (state/runs store)))
    (is (nil? (state/unfinished-run store)))
    (is (not (.exists db-dir)) "no db/ after reads on an unused branch")))

(deftest scope-identity-is-deterministic-isolated-and-safe
  (let [a (dh/scope-identity (pr-str ["h" "/a"]))]
    (is (= a (dh/scope-identity (pr-str ["h" "/a"]))))
    (is (not= (:id a) (:id (dh/scope-identity (pr-str ["h" "/b"])))))
    (is (not= (:table a) (:table (dh/scope-identity (pr-str ["h2" "/a"])))))
    (is (re-matches #"sf_[0-9a-f]{32}" (:table a)))
    (is (= (pr-str ["h" "/a"]) (:scope a)))
    (is (some? (dh/store-config {:backend :datahike-h2 :path "/p" :id (:id a) :table (:table a)})))
    (let [e (error-of #(dh/check-scope! "x" "y"))]
      (is (= :scope-mismatch (:kind (ex-data e)))))))

(deftest h2-store-rejects-a-recorded-scope-that-differs-on-open
  ;; Identity collisions or a copied store file: same id and table, other scope.
  (let [store (h2-store)
        real  (#'state/h2-scope store)]
    (state/begin-run! store {:run-id "r" :generation 1 :baseline-tree "t"})
    (with-redefs-fn {#'state/h2-scope (constantly "foreign")
                     #'dh/scope-identity (constantly (assoc (dh/scope-identity real) :scope "foreign"))}
      #(is (= :scope-mismatch (:kind (ex-data (error-of (fn [] (state/runs store))))))))))

(deftest local-binding-records-backend-and-uuid-without-secrets-and-refuses-a-change
  (let [store (h2-store) dir (:dir store)]
    (is (= [] (state/runs store)))
    (is (nil? (state/read-binding dir)) "reads bind nothing")
    (state/begin-run! store {:run-id "r" :generation 0 :baseline-tree "t"})
    (let [b (state/read-binding dir)]
      (is (= #{:backend :store-id :format} (set (keys b))))
      (is (= :datahike-h2 (:backend b)))
      (is (= (str (:id (dh/scope-identity (#'state/h2-scope store)))) (:store-id b)))
      (is (= dh/format-version (:format b))))
    (testing "another backend is refused before any connection, and nothing changes"
      (let [other (state/postgresql-store dir {:host "h" :port 5432 :database "d" :user "u"})]
        (is (= :backend-change-refused
               (:kind (ex-data (error-of #(state/begin-run! other {:run-id "x" :generation 0 :baseline-tree "t"})))))))
      (is (= ["r"] (mapv :run-id (state/runs store)))))))
(deftest h2-epoch-acquire-increments-and-publishes-carry-it
  (let [store (h2-store)
        s1 (state/acquire-epoch! store)
        eid (state/begin-run! s1 {:run-id "r1" :generation 0 :worktree? true :baseline-tree "t0"})]
    (is (= 1 (:epoch s1)))
    (is (true? (state/epoch-held? s1)))
    (state/record-stage! s1 eid stage0 {:g 1 :redirects {} :context {}})
    (is (= 2 (:epoch (state/acquire-epoch! store))) "each acquisition increments")
    (is (nil? (:epoch store)) "a handle that never acquired carries no epoch")
    (is (= [0] (mapv :group (:stages (state/unfinished-run store)))))))
(deftest h2-displaced-runner-publish-is-rejected-with-a-healthy-connection
  (let [store (h2-store)
        old (state/acquire-epoch! store)
        eid (state/begin-run! old {:run-id "r1" :generation 0 :worktree? true :baseline-tree "t0"})
        new (state/acquire-epoch! store)]
    (is (false? (state/epoch-held? old)))
    (doseq [[label f] {"record-stage" #(state/record-stage! old eid stage0 {:g 1 :redirects {} :context {}})
                       "open-interval" #(state/open-interval! old eid 0)
                       "finish-run" #(state/finish-run! old eid :success)
                       "begin-run" #(state/begin-run! old {:run-id "r2" :generation 1 :worktree? true :baseline-tree "t"})}]
      (is (= :ownership-lost (:kind (ex-data (error-of f)))) label))
    (let [run (state/unfinished-run store)]
      (is (= [] (:stages run)) "the rejected publishes wrote nothing")
      (is (= [] (:intervals run)))
      (is (= [eid] (mapv :eid (state/runs store)))))
    (state/record-stage! new eid stage0 {:g 1 :redirects {} :context {}})
    (is (= [0] (mapv :group (:stages (state/unfinished-run store)))) "the new owner publishes")))
;; -- Lease watch (task 4.5) ---------------------------------------------------
(defn- displaced-run
  "Run one hanging agent on H2 with a fast lease poll. `displace!` is called
  with the env once the agent has started. Returns [result elapsed-ms]."
  [displace!]
  (binding [runner-tests/*backend* "datahike-h2"]
    (let [env (#'runner-tests/setup!)
          started (str (:dir env) "/started")
          agent {:impl (#'runner-tests/script-agent (str "cat >/dev/null; touch " started "; sleep 30"))}
          t0 (System/currentTimeMillis)
          run (future (#'runner-tests/run-it! env agent [runner-tests/step-impl] {:lease-poll-ms 100}))]
      (while (not (.exists (java.io.File. ^String started))) (Thread/sleep 20))
      (displace! env)
      [(deref run 15000 :hung) (- (System/currentTimeMillis) t0) env])))
(deftest h2-replaced-lock-file-stops-the-agent-and-ends-the-run-displaced
  (let [[r ms env] (displaced-run #(spit (str (:dir %) "/lock") (pr-str {:pid 1 :host "other" :since "x"})))]
    (is (= :ownership-lost (:status r)))
    (is (< ms 12000) "the 30 s agent was killed promptly")
    (is (str/includes? (:message r) "Ownership"))
    (is (.exists (java.io.File. (str (:dir env) "/lock"))) "the new owner's lock is left alone")))
(deftest h2-epoch-bump-stops-the-agent-and-ends-the-run-displaced
  (let [[r ms env] (displaced-run #(state/acquire-epoch! (state/local-store "datahike-h2" (:dir %))))]
    (is (= :ownership-lost (:status r)))
    (is (< ms 12000))
    (is (not (.exists (java.io.File. (str (:dir env) "/lock")))) "our own lock is released")
    (is (= [] (:stages (state/unfinished-run (state/local-store "datahike-h2" (:dir env))))))))
(deftest h2-closed-run-lock-connection-ends-the-run-ownership-lost
  ;; Non-PG half of the terminated-lock-session test: the run-lock session dies
  ;; (here: its connection is closed) while an agent runs. H2 has no pg_locks, so
  ;; run-lock! and run-lock-held? are stubbed; the real release-run-lock! runs.
  (let [conn (java.sql.DriverManager/getConnection "jdbc:h2:mem:lockstub" "sa" "")
        lock {:conn conn :key 1 :pid 1}]
    (try
      (with-redefs [state/run-lock! (fn [_] lock)
                    state/run-lock-held? (fn [l] (not (.isClosed ^java.sql.Connection (:conn l))))]
        (let [[r ms] (displaced-run (fn [_] (.close conn)))]
          (is (= :ownership-lost (:status r)) "no exception, the run ends as lost")
          (is (< ms 12000) "the 30 s agent was killed promptly")))
      (finally (.close conn)))))
;; -- Ownership loss (task 4.6) ------------------------------------------------
(deftest h2-ownership-loss-kills-the-whole-tree-and-the-next-run-repairs-the-worktree
  (binding [runner-tests/*backend* "datahike-h2"]
    (let [env     (#'runner-tests/setup!)
          started (str (:dir env) "/started")
          late    (str (:dir env) "/late")
          hang    (str "cat >/dev/null; echo partial > c/file; (sleep 3; touch " late ") & touch " started "; sleep 30")
          agents  (#'runner-tests/three-agents hang)
          run     (future (#'runner-tests/resume-run env agents {:lease-poll-ms 100}))]
      (while (not (.exists (java.io.File. ^String started))) (Thread/sleep 20))
      (spit (str (:dir env) "/lock") (pr-str {:pid 1 :host "other" :since "x"}))
      (let [r (deref run 15000 :hung)
            wt (->> (str/split-lines (gt/sh! (:root env) "git" "worktree" "list" "--porcelain"))
                    (keep #(second (re-find #"^worktree (.*)" %)))
                    (remove #{(:root env)}) first)]
        (is (= :ownership-lost (:status r)))
        (is (= "partial\n" (slurp (str wt "/c/file"))) "the killed agent left the worktree changed")
        (Thread/sleep 3500)
        (is (not (.exists (java.io.File. ^String late))) "the grandchild died with the tree")
        (.delete (java.io.File. (str (:dir env) "/lock")))
        (let [r2 (#'runner-tests/resume-run
                  env (#'runner-tests/three-agents "cat >/dev/null; test ! -e c/file && echo clean > c/done") {})]
          (is (= :success (:status r2)))
          (is (= "clean\n" (slurp (str wt "/c/done"))) "reconciliation rolled the partial edit back"))))))
(deftest h2-a-rejected-publish-ends-the-run-ownership-lost-without-dispatch
  (binding [runner-tests/*backend* "datahike-h2"]
    (let [env (#'runner-tests/setup!)
          ran (str (:dir env) "/ran")
          r (with-redefs [state/open-interval!
                          (fn [& _] (throw (ex-info "lost" {:kind :ownership-lost})))]
              (#'runner-tests/run-it! env {:impl (#'runner-tests/script-agent (str "touch " ran))}
                                      [runner-tests/step-impl]))]
      (is (= :ownership-lost (:status r)))
      (is (not (.exists (java.io.File. ^String ran)))))))

;; -- Feedback completion is one serialized read-modify-write (task 4.7) --------
(def ^:private fb-steps [{:agent :impl} {:agent :review :redirect {:agent :impl}}])

(defn- publish-finding! [store eid value]
  (let [iv (:interval (state/open-interval! store eid 1))]
    (state/complete-interval! store eid fb-steps
                              {:interval iv :step 1 :step-status :redirect :verdict [value]})))

(defn check-concurrent-feedback-writers!
  "Repeatedly run concurrent writers on `store`; every published finding must
  survive. Also forces a write between a completion's read and its write and
  checks that the completion recomputes from the new value instead of losing it."
  [store]
  (let [eid (state/begin-run! store {:run-id "r-fb" :generation 0 :worktree? true :baseline-tree "t0"})
        writers 6 rounds 3 expected (atom #{})]
    (dotimes [round rounds]
      (let [vals (mapv #(str "r" round "w" %) (range writers))
            fs (mapv #(future (publish-finding! store eid %)) vals)]
        (run! deref fs)
        (swap! expected into vals)
        (is (= @expected (set (map :value (state/pending-findings store eid))))
            "no concurrent completion lost another's finding")))
    (testing "an interleaved commit forces a retry, not a lost update"
      (let [real feedback/complete
            fired (atom false)
            iv (:interval (state/open-interval! store eid 1))
            injected [{:id [:x 0] :source :x :position 0 :from "x" :target 0 :value "injected"}]]
        (with-redefs [feedback/complete
                      (fn [pending & more]
                        (when (compare-and-set! fired false true)
                          (state/restore-feedback! store eid (into (vec pending) injected)))
                        (apply real pending more))]
          (state/complete-interval! store eid fb-steps
                                    {:interval iv :step 1 :step-status :redirect :verdict ["mine"]}))
        (let [values (set (map :value (state/pending-findings store eid)))]
          (is (contains? values "injected"))
          (is (contains? values "mine") "the completion's own finding is published"))))))

(deftest h2-concurrent-feedback-completions-lose-no-update
  (check-concurrent-feedback-writers! (h2-store)))
