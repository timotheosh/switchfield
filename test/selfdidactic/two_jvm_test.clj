(ns selfdidactic.two-jvm-test
  "Task 4.8: two JVMs on one scope (the second fails before dispatch), on
  distinct scopes (both succeed), and fresh reads in a second JVM right after
  each acknowledged commit, for every read/write pattern of state.clj.

  One child JVM per test (heap capped, every wait bounded) is driven over
  stdin/stdout with one EDN command per line, so children run one at a time.
  The H2 tests always run. The [PG] variants need
  SWITCHFIELD_TEST_PG_{HOST,DATABASE,USER,PASSWORD} and print SKIPPED
  otherwise; the password is only read from the environment."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [selfdidactic.datahike :as sdh]
            [selfdidactic.runner-test :as rt]
            [selfdidactic.state :as state])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.sql DriverManager]
           [java.util.concurrent TimeUnit]))

;; -- Child side ---------------------------------------------------------------

(defn- store-of [{:keys [backend dir postgresql]}]
  (state/configured-store {:storage {:backend backend} :postgresql postgresql} dir))

(def ^:private fb-steps [{:agent :impl} {:agent :review :redirect {:agent :impl}}])
(def ^:private cursor0 {:g 0 :redirects {} :context {}})

(defn- child-op [{:keys [op eid script] :as cmd}]
  (case op
    :runs (state/runs (store-of cmd))
    :unfinished-run (state/unfinished-run (store-of cmd))
    :pending-findings (state/pending-findings (store-of cmd) eid)
    :run-lock (let [l (state/run-lock! (store-of cmd))]
                (state/release-run-lock! l)
                (boolean (:conn l)))
    ;; Task 4.9: begin a run, then hang just before or just after the database
    ;; acknowledges the target commit, so the parent can kill -9 the JVM there.
    :commit-and-hang
    (let [{:keys [target phase signals]} cmd
          store (store-of cmd)
          eid (state/begin-run! store {:run-id "r1" :generation 0 :worktree? false :baseline-tree "t0"})
          iv (when (= :complete-interval target) (:interval (state/open-interval! store eid 1)))
          armed (atom false)
          real dh/transact
          hang (fn [] (spit (io/file signals "at-commit") "") (Thread/sleep 300000))]
      (with-redefs [dh/transact (fn [conn arg]
                                  (if-not @armed
                                    (real conn arg)
                                    (do (when (= :before phase) (hang))
                                        (real conn arg))))]
        (reset! armed true)
        (case target
          :record-stage (state/record-stage! store eid {:group 0 :fingerprint "f0" :entering cursor0 :after-tree "t1"}
                                             (assoc cursor0 :g 1))
          :complete-interval (state/complete-interval! store eid fb-steps
                                                       {:interval iv :step 1 :step-status :redirect :verdict ["found"]}))
        ;; :after is the caller's view of an acknowledged commit: the state call returned.
        (hang)))
    ;; Run a pipeline on the given env, or on a fresh repo of the child's own.
    :run-pipeline (binding [rt/*backend* (:backend cmd) rt/*postgresql* (:postgresql cmd)]
                    (let [env (or (:env cmd) (#'rt/setup!))
                          r (#'rt/run-it! env {:impl (#'rt/script-agent script)} [rt/step-impl])]
                      {:env env :status (:status r) :problems (mapv :problem (:problems r))}))))

(defn child-loop
  "Read EDN commands from stdin until EOF; print `RESULT <edn>` for each."
  []
  (doseq [line (line-seq (java.io.BufferedReader. *in*))]
    (println "RESULT"
             (pr-str (try {:ok (child-op (edn/read-string line))}
                          (catch Throwable t {:error (or (:kind (ex-data t)) (class t))}))))
    (flush))
  (shutdown-agents))

;; -- Parent side --------------------------------------------------------------

(defn- start-child []
  (let [p (-> (ProcessBuilder. ["java" "-Xmx256m" "-XX:+ExitOnOutOfMemoryError"
                                "-cp" (System/getProperty "java.class.path") "clojure.main" "-e"
                                "(require 'selfdidactic.two-jvm-test) (selfdidactic.two-jvm-test/child-loop)"])
              (.redirectErrorStream true) .start)]
    {:proc p
     :in (java.io.PrintWriter. (.getOutputStream p) true)
     :out (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream p)))}))

(defn- stop-child! [{:keys [^Process proc in]}]
  (.close ^java.io.PrintWriter in)
  (when-not (.waitFor proc 20 TimeUnit/SECONDS) (.destroyForcibly proc)))

(defn- ask!
  "Send one command and return the child's result, or fail after `timeout-ms`."
  [{:keys [^java.io.PrintWriter in ^java.io.BufferedReader out ^Process proc]} cmd & [timeout-ms]]
  (.println in (pr-str cmd))
  (let [f (future (loop [] (let [l (.readLine out)]
                             (cond (nil? l) {:error :child-exited}
                                   (str/starts-with? l "RESULT ") (edn/read-string (subs l 7))
                                   :else (recur)))))
        r (deref f (or timeout-ms 240000) ::timeout)]
    (when (= ::timeout r) (.destroyForcibly proc) (future-cancel f))
    (if (= ::timeout r) {:error :timeout} r)))

(defn- temp-dir [] (str (Files/createTempDirectory "sf-2jvm-" (make-array FileAttribute 0))))

(def ^:private used-dirs
  "Branch dirs whose scope may own a PostgreSQL table, for cleanup."
  (atom []))

(defn- exists? [& parts] (.exists (apply io/file parts)))

(defn- hang-script
  "Agent script: note that it started, then wait (at most 300 s) for `go`.
  `signals` lies outside the repository, so the markers are not writes the
  runner would undo."
  [signals]
  (str "cat >/dev/null; touch " signals "/started; i=0; "
       "while [ ! -e " signals "/go ] && [ $i -lt 3000 ]; do sleep 0.1; i=$((i+1)); done"))

(defn check-scope-exclusion!
  "Parent holds a run on scope A (its agent hangs). A second JVM then (1) tries
  A: refused before dispatch, (2) runs distinct scope B: succeeds. `backend` and
  `pgm` select the store. The run-lock variant runs only when `pg?`."
  [backend pgm pg?]
  (binding [rt/*backend* backend rt/*postgresql* pgm]
    (let [env (#'rt/setup!)
          dir (:dir env)
          _ (swap! used-dirs conj dir)
          signals (temp-dir)
          child (start-child)
          run (future (#'rt/run-it! env {:impl (#'rt/script-agent (hang-script signals))} [rt/step-impl]))]
      (try
        (loop [n 0] (when (and (not (exists? signals "started")) (< n 1200))
                      (Thread/sleep 100) (recur (inc n))))
        (is (exists? signals "started") "the first run dispatched its agent")
        (testing "same scope: the second JVM fails before dispatch"
          (let [marker (str signals "/second-dispatched")
                r (ask! child {:op :run-pipeline :backend backend :postgresql pgm :env env
                               :script (str "cat >/dev/null; touch " marker)})]
            (is (= :problems (get-in r [:ok :status])) (pr-str r))
            (is (= [:run-in-progress] (get-in r [:ok :problems])))
            (is (not (exists? marker)) "the second agent never ran")))
        (when pg?
          (testing "same scope: the PostgreSQL run lock is held against a second session"
            (is (= {:ok false} (ask! child {:op :run-lock :backend backend :postgresql pgm :dir dir}))))
          (testing "another scope's run lock is free"
            (is (= {:ok true} (ask! child {:op :run-lock :backend backend :postgresql pgm :dir (temp-dir)})))))
        (testing "distinct scope: the second JVM's run succeeds while the first is live"
          (let [r (ask! child {:op :run-pipeline :backend backend :postgresql pgm
                               :script "cat >/dev/null; echo ok > src/two.clj"})]
            (swap! used-dirs conj (get-in r [:ok :env :dir]))
            (is (= :success (get-in r [:ok :status])) (pr-str r))
            (is (= "ok\n" (slurp (io/file (get-in r [:ok :env :root]) "src/two.clj"))))))
        (finally
          (spit (io/file signals "go") "")
          (let [r (deref run 120000 :hung)]
            (is (= :success (:status r)) (str "the first run finished: " (pr-str (if (map? r) (dissoc r :record) r)))))
          (stop-child! child))))))


(defn check-fresh-reads!
  "After each acknowledged commit of every state.clj write pattern, a second
  JVM reads the same scope through every read pattern and sees the commit."
  [backend pgm]
  (let [dir (doto (temp-dir) (->> (swap! used-dirs conj)))
        store (state/configured-store {:storage {:backend backend} :postgresql pgm} dir)
        child (start-child)
        spec {:backend backend :postgresql pgm :dir dir}
        ask (fn [op & [eid]] (:ok (ask! child (cond-> (assoc spec :op op) eid (assoc :eid eid)))))
        unfinished #(ask :unfinished-run)]
    (try
      (testing "begin-run!"
        (is (= [] (ask :runs)) "an absent store reads empty in the other JVM")
        (let [eid (state/begin-run! store {:run-id "r1" :generation 2 :worktree? true :baseline-tree "t0"})
              run (unfinished)]
          (is (= [eid "r1" 2 :running] ((juxt :eid :run-id :generation :status) run)))
          (is (= [eid] (mapv :eid (ask :runs))))
          (is (= [] (ask :pending-findings eid)))
          (testing "record-stage!"
            (state/record-stage! store eid {:group 0 :fingerprint "f0" :entering cursor0 :after-tree "t1"}
                                 (assoc cursor0 :g 1))
            (let [run (unfinished)]
              (is (= [0] (mapv :group (:stages run))))
              (is (= 1 (:g (:cursor run))))))
          (testing "restore-feedback!"
            (let [pending [{:id [:x 0] :source :x :position 0 :from "x" :target 0 :value "restored"}]]
              (state/restore-feedback! store eid pending)
              (is (= ["restored"] (mapv :value (ask :pending-findings eid))))))
          (testing "open-interval!"
            (let [iv (:interval (state/open-interval! store eid 1))
                  run (unfinished)]
              (is (= [[iv :open]] (mapv (juxt :db/id :interval/status) (:intervals run))))
              (testing "complete-interval!"
                (state/complete-interval! store eid fb-steps
                                          {:interval iv :step 1 :step-status :redirect :verdict ["found"]})
                (let [run (unfinished)
                      values (set (map :value (ask :pending-findings eid)))]
                  (is (= [[iv :succeeded]] (mapv (juxt :db/id :interval/status) (:intervals run)))
                      "the result is visible with the acknowledgement")
                  (is (contains? values "found"))
                  (is (= values (set (map :value (:feedback run)))))))))
          (testing "finish-run!"
            (state/finish-run! store eid :success)
            (is (nil? (unfinished)) "a finished run is no longer unfinished")
            (is (= [:success] (mapv :status (ask :runs)))))
          (testing "a second run appears at once"
            (let [eid2 (state/begin-run! store {:run-id "r2" :generation 3 :worktree? false :baseline-tree "t9"})]
              (is (= eid2 (:eid (unfinished))))
              (is (= ["r1" "r2"] (mapv :run-id (ask :runs))))))))
      (finally (stop-child! child)))))

;; -- H2 ------------------------------------------------------------------------

(deftest h2-two-jvms-same-scope-refused-distinct-scope-succeeds
  (check-scope-exclusion! "datahike-h2" nil false))

(deftest h2-second-jvm-reads-fresh-after-every-acknowledged-commit
  (check-fresh-reads! "datahike-h2" nil))

;; -- [PG] ----------------------------------------------------------------------

(defn- env [n] (let [v (System/getenv n)] (when-not (str/blank? v) v)))

(defn- pg-enabled? []
  (every? env ["SWITCHFIELD_TEST_PG_HOST" "SWITCHFIELD_TEST_PG_DATABASE"
               "SWITCHFIELD_TEST_PG_USER" "SWITCHFIELD_TEST_PG_PASSWORD"]))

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

(defn- drop-table! [dir]
  (let [pgm (real-pg)
        table (:table (sdh/scope-identity (#'state/h2-scope {:dir dir})))]
    (when (re-matches #"sf_[0-9a-f]{32}" table)
      (with-open [c (DriverManager/getConnection
                     (str "jdbc:postgresql://" (:host pgm) ":" (:port pgm) "/" (:database pgm)
                          "?ssl=true&sslmode=" (:sslmode pgm) (root-param))
                     (doto (java.util.Properties.)
                       (.setProperty "user" (:user pgm))
                       (.setProperty "password" (env "SWITCHFIELD_TEST_PG_PASSWORD"))))
                  st (.createStatement c)]
        (.execute st (str "DROP TABLE IF EXISTS \"" table "\""))))))

(defmacro ^:private pg-test [name & body]
  `(deftest ~name
     (if (pg-enabled?)
       (try ~@body
            (finally (run! drop-table! (distinct (remove nil? @used-dirs)))))
       (println "SKIPPED [PG]" '~name "(SWITCHFIELD_TEST_PG_* unset)"))))

(pg-test pg-two-jvms-same-scope-refused-distinct-scope-succeeds
  (check-scope-exclusion! "datahike-postgresql" (real-pg) true))

(pg-test pg-second-jvm-reads-fresh-after-every-acknowledged-commit
  (check-fresh-reads! "datahike-postgresql" (real-pg)))
