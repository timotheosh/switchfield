;; Storage-growth experiment child (task 5.2). One scenario per JVM; launched by growth.py.
;;   clojure.main growth.clj <backend> <dir> <ops>
;; <ops> is a comma separated script run in order, for example  w500,m,gc,m,compact,m,w500,m
;;   wN       N more intervals (open + complete; a stage every 10) through selfdidactic.state
;;   m        MEASURE line: logical rows and bytes in the konserve table, file size, growth per write
;;   gc       datahike gc-storage under the lock-equivalent (nothing else is running)
;;   compact  H2 SHUTDOWN COMPACT on the closed file (PostgreSQL: VACUUM FULL)
;;   gcstart  start gc on a thread and print GCSTART (growth.py --kill-after GCSTART --kill-delay S kills mid-gc)
;;   fp       fingerprint of the resumable state (hash of unfinished-run + pending findings + epoch)
;;   policy   run selfdidactic.state/maintain! (the adapter's automatic policy) and print its result
;; Env: GROWTH_BF branching factor, GROWTH_DIFF diff-buf-size (both optional index-config).
;;      PostgreSQL uses SWITCHFIELD_TEST_PG_* exactly as child.clj does.
(require '[clojure.data.json :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[datahike.api :as dh]
         '[selfdidactic.datahike :as sdh]
         '[selfdidactic.state :as state])
(import '[java.sql DriverManager])
(defn- env [n] (System/getenv n))
;; GROWTH_FEEDBACK=1: two reviewers redirect to impl and impl runs one interval in seven, so
;; 0 to 18 findings stay pending across intervals and impl attaches them (:interval/findings) and
;; acknowledges them. Default: one reviewer, impl every second interval (0 or 1 pending).
(def ^:private feedback? (= "1" (env "GROWTH_FEEDBACK")))
(def ^:private steps (if feedback?
                       [{:agent :impl} {:agent :review-a :redirect {:agent :impl}} {:agent :review-b :redirect {:agent :impl}}]
                       [{:agent :impl} {:agent :review :redirect {:agent :impl}}]))
(defn- step-of [i] (if feedback? (let [k (mod i 7)] (cond (zero? k) 0 (odd? k) 1 :else 2)) (mod i 2)))
(defn- expected-pending [d] (if feedback? (* 3 (mod d 7)) (mod d 2)))
(defn- out [tag m] (println tag (json/write-str m)) (flush))
(defn- ms [t0] (/ (- (System/nanoTime) t0) 1e6))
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
(defn- table-of [dir]
  (:table (sdh/scope-identity (#'state/h2-scope {:dir dir}))))
(defn- h2-file [dir] (str (#'state/h2-path {:dir dir}) ".mv.db"))
(defn- jdbc-conn [backend dir]
  (if (= backend "datahike-postgresql")
    (DriverManager/getConnection
     (str "jdbc:postgresql://" (env "SWITCHFIELD_TEST_PG_HOST") ":" (or (env "SWITCHFIELD_TEST_PG_PORT") "5432")
          "/" (env "SWITCHFIELD_TEST_PG_DATABASE") "?ssl=true&sslmode=" (or (env "SWITCHFIELD_TEST_PG_SSLMODE") "require"))
     (doto (java.util.Properties.)
       (.setProperty "user" (env "SWITCHFIELD_TEST_PG_USER"))
       (.setProperty "password" (env "SWITCHFIELD_TEST_PG_PASSWORD"))))
    (DriverManager/getConnection (str "jdbc:h2:" (#'state/h2-path {:dir dir})) "sa" "")))
(defn- row [st sql]
  (with-open [rs (.executeQuery st sql)] (.next rs) (vec (for [i (range 1 (inc (.. rs getMetaData getColumnCount)))] (.getObject rs (int i))))))
(defn- measure [backend dir w]
  (let [t (table-of dir)
        _ (when-not (re-matches #"sf_[0-9a-f]{32}" t) (throw (ex-info "bad table" {})))
        pg? (= backend "datahike-postgresql")
        len (if pg? "octet_length" "length")
        [rows hdr meta val big]
        (with-open [c (jdbc-conn backend dir) st (.createStatement c)]
          (row st (str "SELECT COUNT(*), COALESCE(SUM(" len "(header)),0), COALESCE(SUM(" len "(meta)),0), COALESCE(SUM("
                       len "(val)),0), COALESCE(SUM(CASE WHEN " len "(val) > 100000 THEN 1 ELSE 0 END),0) FROM " t)))
        logical (+ (long hdr) (long meta) (long val))
        physical (if pg?
                   (with-open [c (jdbc-conn backend dir) st (.createStatement c)]
                     (first (row st (str "SELECT pg_total_relation_size('" t "')"))))
                   (.length (io/file (h2-file dir))))]
    {:writes w :rows (long rows) :logical-bytes logical :big-rows (long big)
     :physical-bytes (long physical) :avg-row-bytes (when (pos? rows) (quot logical rows))
     :free-ratio (when (pos? physical) (- 1.0 (/ (double logical) physical)))}))
(defn- payload [i]
  {:log (str "logs/interval-" i ".log") :duration-ms (+ 1000 i) :exit 0
   :summary (apply str (repeat 40 (str "interval " i " ok; ")))})
(defn- entry-of [i interval]
  (let [step (step-of i)]
    (cond-> {:interval interval :step step :payload (payload i)
             :step-status (if (zero? step) :ok :redirect)}
      (and (pos? step) feedback?)
      (assoc :verdict (vec (for [j (range 3)] (str "finding " i "." j ": " (apply str (repeat 6 "the reviewer wants this changed; "))))))
      (and (pos? step) (not feedback?)) (assoc :verdict [(str "finding " i)]))))
(defn- stage! [store eid i]
  (state/record-stage! store eid {:group (quot i 10) :fingerprint (str "f" i)
                                  :entering {:g 0 :redirects {} :context {}} :after-tree (str "t" i)}
                       {:g (quot i 10) :redirects {} :context {}}))
(def ^:private kill-write (some-> (env "GROWTH_KILL_WRITE") Long/parseLong))
(defn- write! [store eid from n lat]
  (doseq [i (range (inc from) (+ from n 1))]
    (when (= i kill-write) (out "KILLPOINT" {:at :write :interval i}))
    (let [t0 (System/nanoTime)
          {:keys [interval]} (state/open-interval! store eid (step-of i))]
      (state/complete-interval! store eid steps (entry-of i interval))
      (when (zero? (mod i 10)) (stage! store eid i))
      (swap! lat conj (ms t0))
      (when (env "GROWTH_ACK") (out "ACK" {:i i})))))
(defn- reconcile!
  "Resume like the runner: an interval left open by a crash is completed with the same result,
  and a stage boundary whose stage was not recorded records it. Returns the interval count."
  [store eid]
  (let [{:keys [intervals stages]} (state/unfinished-run store)
        n (count intervals)
        last-iv (peek intervals)]
    (when (= :open (:interval/status last-iv))
      (state/complete-interval! store eid steps (entry-of n (:db/id last-iv))))
    (when (and (pos? n) (zero? (mod n 10)) (< (count stages) (quot n 10)))
      (stage! store eid n))
    {:intervals n :completed-open (= :open (:interval/status last-iv))
     :stage-added (and (pos? n) (zero? (mod n 10)) (< (count stages) (quot n 10)))}))
(defn- fingerprint [store eid]
  (let [run (state/unfinished-run store)]
    {:status (:status run) :intervals (count (:intervals run)) :stages (count (:stages run))
     :cursor (:cursor run) :pending (count (state/pending-findings store eid))
     :epoch-held (state/epoch-held? store) :hash (hash (pr-str (dissoc run :eid)))}))
(defn- integrity
  "Everything the user needs after a crash, read fresh: returns a map of problems (empty when intact)."
  [store eid done]
  (let [run (state/unfinished-run store)
        ivs (:intervals run)
        pend (state/pending-findings store eid)
        checks {:intervals [(count ivs) done]
                :succeeded [(count (filter #(= :succeeded (:interval/status %)) ivs)) done]
                :stages [(count (:stages run)) (quot done 10)]
                :pending [(count pend) (expected-pending done)]
                :cursor [(:g (:cursor run)) (quot done 10)]
                :steps [(mapv :interval/step ivs) (mapv step-of (range 1 (inc done)))]
                :results [(mapv #(get-in % [:interval/result :payload :duration-ms]) ivs) (mapv #(+ 1000 %) (range 1 (inc done)))]
                :pending-content [(set (map :source pend)) (set (map :db/id (take-last (mod done 7) ivs)))]
                :epoch [(state/epoch-held? store) true]}]
    (into {} (remove (fn [[_ [a b]]] (= a b))) checks)))
(defn- diag
  "Forensics after a failure: the epoch and the interval count read through each index, in a fresh connection."
  [store]
  (try
    (#'state/with-conn store
      (fn [conn]
        (let [db (dh/db conn) sid (:store-id store)
              safe (fn [f] (try (f) (catch Throwable t (str "ERR " (ex-message t)))))]
          {:held (:epoch store)
           :epoch-q (safe #(dh/q '[:find ?e . :in $ ?id :where [?s :store/id ?id] [?s :store/epoch ?e]] db sid))
           :epoch-avet (safe #(mapv (fn [d] [(:e d) (:v d)]) (dh/datoms db :avet :store/epoch)))
           :epoch-aevt (safe #(mapv (fn [d] [(:e d) (:v d)]) (dh/datoms db :aevt :store/epoch)))
           :store-eavt (safe #(let [e (:e (first (dh/datoms db :aevt :store/id)))] [e (mapv (fn [d] [(:a d) (:v d)]) (dh/datoms db :eavt e))]))
           :iv-aevt (safe #(count (dh/datoms db :aevt :interval/run)))
           :iv-avet (safe #(count (dh/datoms db :avet :interval/run)))
           :iv-eavt (safe #(count (filter (fn [d] (= :interval/run (:a d))) (dh/datoms db :eavt))))
           :eavt (safe #(count (dh/datoms db :eavt))) :aevt (safe #(count (dh/datoms db :aevt))) :avet (safe #(count (dh/datoms db :avet)))
           :max-eid (:max-eid db) :max-tx (:max-tx db)
           :head (safe #(select-keys (:meta db) [:datahike/commit-id :datahike/updated-at :datahike/parents]))})))
    (catch Throwable t {:diag-error (str (type t) " " (ex-message t))})))
(defn- gc! [store]
  (let [t0 (System/nanoTime)
        r (#'state/with-conn store (fn [conn] (let [r (dh/gc-storage conn (java.util.Date.) {:min-age-ms 0})] (if (instance? clojure.lang.IDeref r) (deref r 600000 ::timeout) r))))]
    {:gc-ms (ms t0)   :gc-result-count (when (coll? r) (count r)) :gc-result (when-not (coll? r) (pr-str r))}))
(defn- compact! [backend dir]
  (let [t0 (System/nanoTime)]
    (with-open [c (jdbc-conn backend dir) st (.createStatement c)]
      (if (= backend "datahike-postgresql")
        (.execute st (str "VACUUM FULL " (table-of dir)))
        (.execute st "SHUTDOWN COMPACT")))
    {:compact-ms (ms t0)}))
(let [[backend dir ops] *command-line-args*
      bf (some-> (env "GROWTH_BF") Long/parseLong)
      diff (some-> (env "GROWTH_DIFF") Long/parseLong)
      ]
  (alter-var-root #'state/h2-config ; experiment-only: index-config knobs
                  (fn [f] (fn [s i] (cond-> (f s i)
                                    (env "GROWTH_H2OPTS") (update-in [:store :dbname] str (env "GROWTH_H2OPTS"))
                                    (or bf diff) (assoc :index-config (cond-> {} bf (assoc :branching-factor bf)
                                                                                 diff (assoc :diff-buf-size diff)))))))
  (when-let [g (env "GROWTH_GCEVERY")] (alter-var-root #'state/gc-every-publishes (constantly (Long/parseLong g))))
  (when (env "GROWTH_DEBUG_BUSY")
    (alter-var-root #'state/busy? (fn [f] (fn [e] (let [r (f e)] (when r (binding [*out* *err*] (println "BUSY-CAUSE" (pr-str (map (juxt type ex-message) (take-while some? (iterate ex-cause e)))))))  r)))))
  (let [store0 (store-of backend dir)
        store (state/acquire-epoch! store0)
        resume? (= "1" (env "GROWTH_RESUME"))
        prior (when resume? (state/unfinished-run store))
        eid (if resume?
              (:eid prior)
              (state/begin-run! store {:run-id "growth" :generation 0 :worktree? true
                                       :baseline-tree "t0" :baseline-head "h0"}))
        _ (when resume? (out "RECONCILE" (reconcile! store (:eid prior))))
        done (atom (if resume? (count (:intervals prior)) 0)) lat (atom []) last-m (atom nil)]
    (out "CONFIG" {:backend backend :bf bf :diff diff :ops ops})
    (doseq [op (str/split ops #",")]
      (cond
        (re-matches #"w\d+" op)
        (let [n (Long/parseLong (subs op 1)) c0 (count @lat)]
          (write! store eid @done n lat) (swap! done + n)
          (let [l (subvec @lat c0)]
            (out "WRITES" {:n n :done @done :mean-ms (/ (reduce + 0.0 l) (max 1 (count l))) :last-ms (peek l)})))
        (re-matches #"p\d+" op) ; writes with the adapter's policy applied at each stage boundary, like the runner
        (let [n (Long/parseLong (subs op 1)) maintain! (requiring-resolve 'selfdidactic.state/maintain!) c0 (count @lat)
              collected (atom []) gcs (atom 0)]
          (doseq [_ (range (quot n 10))] ; chunks end on stage boundaries, also after a resume mid-stage
            (let [k (- 10 (mod @done 10))]
              (try (write! store eid @done k lat)
                   (catch Throwable t
                     (out "FAIL" {:done @done :error (str (type t) " " (ex-message t)) :kind (:kind (ex-data t))
                                  :collected-at (take-last 3 @collected) :diag (diag store)})
                     (shutdown-agents) (System/exit 4)))
              (swap! done + k))
            (when (>= (get @@#'state/publish-counts (:dir store) 0) @#'state/gc-every-publishes)
              (let [k (swap! gcs inc)]
                (when (= (str k) (env "GROWTH_KILL_GC")) (out "KILLPOINT" {:at :gc :collection k :done @done}))))
            (let [r (if (= "0" (env "GROWTH_POLICY")) {:status :off} (maintain! store {}))]
              (when (= :collected (:status r))
                (swap! collected conj @done)
                (when (env "GROWTH_QUICK") ; cheap check right after each collection: epoch and interval count
                  (let [d (diag store)]
                    (when-not (and (= (:epoch-q d) (:held d)) (= (:iv-aevt d) @done) (= (:iv-eavt d) @done))
                      (out "LOST" {:written @done :after-gc true :removed (:removed r) :diag d})
                      (shutdown-agents) (System/exit 3))))))
            (when (and (env "GROWTH_CHECK") (zero? (mod @done (Long/parseLong (or (env "GROWTH_CHECK_EVERY") "50")))))
              (let [c (#'state/with-conn store #(count (dh/q '[:find ?i :where [?i :interval/run _]] (dh/db %))))
                    bad (integrity store eid @done)]
                (when (or (not= c @done) (seq bad))
                  (out "LOST" {:written @done :read c :bad bad :collected-at (take-last 3 @collected) :diag (diag store)
                               :connections (count @@(requiring-resolve 'datahike.connections/*connections*))})
                  (shutdown-agents) (System/exit 3))))
            (when (zero? (mod @done 250)) (out "MEASURE" (measure backend dir @done))))
          (let [l (subvec @lat c0)]
            (out "WRITES" {:n n :done @done :mean-ms (/ (reduce + 0.0 l) (max 1 (count l))) :collected-at @collected})))
        (= op "m") (let [m (measure backend dir @done)
                         prev @last-m]
                     (reset! last-m m)
                     (out "MEASURE" (cond-> m
                                      (and prev (> (:writes m) (:writes prev)))
                                      (assoc :physical-bytes-per-write
                                             (quot (- (:physical-bytes m) (:physical-bytes prev)) (- (:writes m) (:writes prev)))
                                             :logical-bytes-per-write
                                             (quot (- (:logical-bytes m) (:logical-bytes prev)) (- (:writes m) (:writes prev)))))))
        (= op "gc") (out "GC" (gc! store))
        (= op "compact") (out "COMPACT" (compact! backend dir))
        (= op "gcstart") (do (future (out "GC" (gc! store))) (out "GCSTART" {}) (Thread/sleep 60000))
        (= op "t") (out "OPEN" {:raw-jdbc-open-close-ms (vec (for [_ (range 3)] (let [t0 (System/nanoTime)] (.close (jdbc-conn backend dir)) (ms t0))))
                                :adapter-read-ms (vec (for [_ (range 3)] (let [t0 (System/nanoTime)] (state/pending-findings store eid) (ms t0))))})
        (= op "die") (.halt (Runtime/getRuntime) 137)
        (= op "fp") (out "FP" (assoc (fingerprint store eid) :integrity (integrity store eid @done)))
        (= op "verify") (out "VERIFY" {:done @done :problems (integrity store eid @done)})
        (= op "policy") (out "POLICY" ((requiring-resolve 'selfdidactic.state/maintain!) store {}))
        :else (throw (ex-info "bad op" {:op op}))))
    (out "DONE" {:writes @done}))
  (shutdown-agents)
  (System/exit 0))
