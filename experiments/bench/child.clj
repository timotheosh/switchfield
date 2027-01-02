;; Benchmark child. One measurement per JVM; launched by bench.py, never by Switchfield.
;;   clojure.main child.clj populate <backend> <dir> <n>
;;   clojure.main child.clj restart  <backend> <dir> <n>
;; Prints one line: RESULT {json}. Uses only a temp dir passed in by the orchestrator.
(require '[clojure.data.json :as json]
         '[clojure.java.io :as io]
         '[selfdidactic.state :as state])
(def t-jvm-start (.getStartTime (java.lang.management.ManagementFactory/getRuntimeMXBean)))
(def ^:private steps [{:agent :impl} {:agent :review :redirect {:agent :impl}}])
(defn- ms [t0] (/ (- (System/nanoTime) t0) 1e6))
(defmacro ^:private timed [& body]
  `(let [t# (System/nanoTime) v# (do ~@body)] [(ms t#) v#]))
(defn- pct [sorted p] (nth sorted (min (dec (count sorted)) (long (* p (count sorted))))))
(defn- summary [xs]
  (let [v (vec (sort xs)) n (count v) k (max 1 (quot n 10))
        mean #(/ (reduce + 0.0 %) (max 1 (count %)))]
    {:count n :p50 (pct v 0.5) :p95 (pct v 0.95) :max (peek v)
     ;; Whole-history serialization would make the last tenth much slower than the first.
     :first-decile-mean (mean (take k xs)) :last-decile-mean (mean (take-last k xs))}))
(defn- heap-used-mb []
  (System/gc) (System/runFinalization) (System/gc)
  (/ (.getUsed (.getHeapMemoryUsage (java.lang.management.ManagementFactory/getMemoryMXBean))) 1048576.0))
(defn- heap-peak-mb []
  (/ (reduce + (for [p (java.lang.management.ManagementFactory/getMemoryPoolMXBeans)
                     :when (= java.lang.management.MemoryType/HEAP (.getType p))]
                 (.getUsed (.getPeakUsage p))))
     1048576.0))
(defn- dir-bytes [dir]
  (reduce + (for [f (file-seq (io/file dir)) :when (.isFile f)] (.length f))))
(defn- env [n] (System/getenv n))
(defn- store-of [backend dir]
  (state/configured-store
   {:storage {:backend backend}
    :postgresql (when (= backend "datahike-postgresql")
                  {:host (env "SWITCHFIELD_TEST_PG_HOST")
                   :port (Integer/parseInt (or (env "SWITCHFIELD_TEST_PG_PORT") "5432"))
                   :database (env "SWITCHFIELD_TEST_PG_DATABASE")
                   :user (env "SWITCHFIELD_TEST_PG_USER")
                   :sslmode (or (env "SWITCHFIELD_TEST_PG_SSLMODE") "require")
                   :password_env "SWITCHFIELD_TEST_PG_PASSWORD"})}
   dir))
(defn- payload [i]
  {:log (str "logs/interval-" i ".log") :duration-ms (+ 1000 i) :exit 0
   :summary (apply str (repeat 40 (str "interval " i " ok; ")))})
(defn- populate [store dir n]
  (let [[begin-ms eid] (timed (state/begin-run! store {:run-id "bench" :generation 0 :worktree? true
                                                       :baseline-tree "t0" :baseline-head "h0"}))
        open (java.util.ArrayList.) complete (java.util.ArrayList.)
        stage (java.util.ArrayList.) small-read (java.util.ArrayList.)]
    (doseq [i (range 1 (inc n))]
      (let [step (mod i 2)
            [o {:keys [interval]}] (timed (state/open-interval! store eid step))
            entry (cond-> {:interval interval :step step :payload (payload i)}
                    true (assoc :step-status (if (zero? step) :ok :redirect))
                    (= step 1) (assoc :verdict [(str "finding " i)]))
            [c _] (timed (state/complete-interval! store eid steps entry))]
        (.add open o) (.add complete c)
        ;; Progress survives a timeout: mean write latency of the last window, and size so far.
        (when (zero? (mod i (max 1 (quot n 20))))
          (let [w (max 1 (quot n 20)) tail #(/ (reduce + 0.0 (take-last w %)) w)]
            (println "PROGRESS" (json/write-str {:i i :window-mean-open-ms (tail (vec open))
                                                :window-mean-complete-ms (tail (vec complete))
                                                :storage-bytes (dir-bytes dir)}))
            (flush)))
        (when (zero? (mod i 10))
          (let [[s _] (timed (state/record-stage! store eid {:group (quot i 10) :fingerprint (str "f" i)
                                                             :entering {:g 0 :redirects {} :context {}}
                                                             :after-tree (str "t" i)}
                                                  {:g (quot i 10) :redirects {} :context {}}))]
            (.add stage s)))
        (when (zero? (mod i (max 10 (quot n 100))))
          (.add small-read (first (timed (state/pending-findings store eid)))))))
    (let [full (vec (for [_ (range 3)] (first (timed (state/unfinished-run store)))))
          run (state/unfinished-run store)]
      {:begin-run-ms begin-ms
       :open-interval-ms (summary (vec open))
       :complete-interval-ms (summary (vec complete))
       :record-stage-ms (summary (vec stage))
       :read-pending-findings-ms (summary (vec small-read))
       :read-full-run-ms (summary full)
       :intervals-read (count (:intervals run))
       :heap-used-after-gc-mb (heap-used-mb)
       :heap-peak-mb (heap-peak-mb)})))
(defn- restart [store n]
  (let [[first-ms run] (timed (state/unfinished-run store))
        [second-ms _] (timed (state/unfinished-run store))
        [small-ms _] (timed (state/pending-findings store (:eid run)))]
    {:restart-first-read-ms first-ms :second-read-ms second-ms :pending-findings-ms small-ms
     :intervals-read (count (:intervals run))
     :jvm-start-to-result-ms (- (System/currentTimeMillis) t-jvm-start)
     :heap-used-after-gc-mb (heap-used-mb) :heap-peak-mb (heap-peak-mb)}))
(defn- drop-pg-table!
  "Drop this scope's benchmark table (PostgreSQL only; name is derived, validated)."
  [dir]
  (let [table (:table ((requiring-resolve 'selfdidactic.datahike/scope-identity)
                       (#'state/h2-scope {:dir dir})))]
    (when-not (re-matches #"sf_[0-9a-f]{32}" table) (throw (ex-info "refusing to drop" {})))
    (with-open [c (java.sql.DriverManager/getConnection
                   (str "jdbc:postgresql://" (env "SWITCHFIELD_TEST_PG_HOST") ":"
                        (or (env "SWITCHFIELD_TEST_PG_PORT") "5432") "/" (env "SWITCHFIELD_TEST_PG_DATABASE")
                        "?ssl=true&sslmode=" (or (env "SWITCHFIELD_TEST_PG_SSLMODE") "require"))
                   (doto (java.util.Properties.)
                     (.setProperty "user" (env "SWITCHFIELD_TEST_PG_USER"))
                     (.setProperty "password" (env "SWITCHFIELD_TEST_PG_PASSWORD"))))
                st (.createStatement c)]
      (.execute st (str "DROP TABLE IF EXISTS \"" table "\"")))))
(let [[mode backend dir n] *command-line-args* n (Long/parseLong n)
      store (store-of backend dir)
      result (case mode
               "populate" (populate store dir n)
               "restart" (restart store n)
               "cleanup" (do (drop-pg-table! dir) {}))]
  (println "RESULT" (json/write-str (assoc result :mode mode :backend backend :n n
                                          :storage-bytes (dir-bytes dir))))
  (shutdown-agents)
  (System/exit 0))
