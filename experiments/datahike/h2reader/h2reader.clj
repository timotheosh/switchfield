(ns h2reader
  "Task 1.4 (R2.1, R6.3): how does an embedded H2 store serve a UI reader JVM
   while a pipeline child JVM writes?  Datahike 0.8.1804 / Konserve 0.9.378 / konserve-jdbc 0.2.101.
   Run: clojure -M -m h2reader
   Candidates (each scenario = fresh store, one writer JVM W, one reader JVM R, no shared state but the file):
     percall    plain embedded H2, W and R each connect/act/release per call
     held       plain embedded H2, W holds its connection for the whole run (baseline: the problem)
     autoserver H2 ;AUTO_SERVER=TRUE, W holds its connection for the whole run, R per call
     snapshot   plain embedded H2 for W (per call); W publishes an EDN snapshot file after each
                commit (atomic move); R reads the file and never opens H2."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
            [konserve-jdbc.core])
  (:import [java.io File]
           [java.nio.file Files StandardCopyOption]
           [java.util UUID]))

(defn config [dir mode]
  (let [id (UUID/randomUUID)]
    {:store {:backend :jdbc :dbtype "h2"
             :dbname (str dir "/db" (when (= mode "autoserver") ";AUTO_SERVER=TRUE"))
             :table (str "sf_h2r_" (str/replace (str id) "-" "")) :id id :user "sa" :password ""}
     :schema-flexibility :write :keep-history? false
     :writer {:backend :self :writer-ownership :shared :require-fencing :machine}}))

(def schema [{:db/ident :run/note :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])
(defn notes [conn] (set (d/q '[:find [?n ...] :where [_ :run/note ?n]] (d/db conn))))
(defn say [& xs] (println (str "@@" (pr-str (vec xs)))) (flush))
(defn err [t] (let [m (or (ex-message t) (str t))] (subs m 0 (min 90 (count m)))))

;; ---- snapshot read-through (writer side / reader side) ----
(defn publish-snapshot! [dir conn]
  (let [tmp (io/file dir "snap.tmp") dst (io/file dir "snap.edn")]
    (spit tmp (pr-str (notes conn)))
    (Files/move (.toPath tmp) (.toPath dst)
                (into-array [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))))

;; ---- child roles ----
(defn role-w [mode dir cfg]
  (let [held (when (#{"held" "autoserver"} mode) (d/connect cfg))
        commit! (fn [note]
                  (let [c (or held (d/connect cfg))]
                    (d/transact c {:tx-data [{:run/note note}]})
                    (when (= mode "snapshot") (publish-snapshot! dir c))
                    (when-not held (d/release c))))]
    (say :ready)
    (loop []
      (when-let [line (read-line)]
        (let [[cmd arg] (str/split line #" " 2)]
          (try
            (case cmd
              "commit" (do (commit! arg) (say :ack arg))
              "burst"  (let [t0 (System/nanoTime)]
                         (dotimes [i (Integer/parseInt arg)] (commit! (str "b" i)) (Thread/sleep 10))
                         (say :burst-done (long (/ (- (System/nanoTime) t0) 1e6))))
              "quit"   (do (when held (d/release held)) (shutdown-agents) (System/exit 0)))
            (catch Throwable t (say :error (err t)))))
        (recur)))))

(defn role-r [mode dir cfg]
  (say :ready)
  (loop []
    (when-let [line (read-line)]
      (case line
        "read" (let [t0 (System/nanoTime)]
                 (try
                   (let [v (if (= mode "snapshot")
                             (edn/read-string (slurp (io/file dir "snap.edn")))
                             (let [c (d/connect cfg)] (try (notes c) (finally (d/release c)))))]
                     (say :ok (count v) (contains? v "c1") (long (/ (- (System/nanoTime) t0) 1e6))))
                   (catch Throwable t (say :fail (err t)))))
        "quit" (do (shutdown-agents) (System/exit 0)))
      (recur))))

;; ---- orchestrator ----
(defn spawn [role mode dir cfg]
  (let [p (-> (ProcessBuilder. ^java.util.List
                ["java" "-cp" (System/getProperty "java.class.path") "clojure.main" "-m" "h2reader" role mode dir (pr-str cfg)])
              (.redirectError java.lang.ProcessBuilder$Redirect/INHERIT) (.start))]
    {:p p :in (io/writer (.getOutputStream p)) :out (io/reader (.getInputStream p))}))
(defn send! [{:keys [in]} s] (.write in (str s "\n")) (.flush in))
(defn recv [{:keys [out]}]
  (loop [l (.readLine out)]
    (cond (nil? l) [:eof]
          (str/starts-with? l "@@") (edn/read-string (subs l 2))
          :else (recur (.readLine out)))))
(defn ask [x s] (send! x s) (recv x))
(defn tmpdir [] (str (Files/createTempDirectory "h2r" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn init! [dir cfg]            ; create + schema in a throwaway JVM-free step: do it in W's JVM-independent way
  (d/create-database cfg)
  (let [c (d/connect cfg)] (d/transact c {:tx-data schema}) (d/release c)))

(defn scenario [mode]
  (let [dir (tmpdir) cfg (config dir mode)
        _ (when (not= mode "autoserver") (init! dir cfg))
        _ (when (= mode "autoserver") (init! dir (assoc-in cfg [:store :dbname] (str dir "/db;AUTO_SERVER=TRUE"))))
        w (spawn "w" mode dir cfg) _ (recv w)
        r (spawn "r" mode dir cfg) _ (recv r)
        res (atom {})]
    (try
      (println (str "\n== " mode))
      (println " W commit c1      :" (ask w "commit c1"))
      (let [rd (ask r "read")]
        (println " R read after c1  :" rd "(while W" (if (#{"held" "autoserver"} mode) "HOLDS the store" "is idle between calls") ")")
        (swap! res assoc :read-after-ack (= :ok (first rd)) :fresh (and (= :ok (first rd)) (nth rd 2 false))))
      ;; contention: W commits 60 times 10ms apart while R reads continuously
      (send! w "burst 60")
      (let [done (future (recv w))
            ;; read until the burst ends; a blocked reader (held mode) is capped at 3 reads
            cap (if (= mode "held") 3 1000)
            rs (loop [acc []] (if (or (realized? done) (>= (count acc) cap)) acc (recur (conj acc (ask r "read")))))
            fails (count (filter #(= :fail (first %)) rs))
            msgs (distinct (map second (filter #(= :fail (first %)) rs)))
            oks (filter #(= :ok (first %)) rs)]
        (println " W burst          :" @done)
        (println " R" (count rs) "reads under write load: failures =" fails
                 (when (seq msgs) (str "e.g. " (first msgs)))
                 "| median ok ms =" (when (seq oks) (nth (sort (map #(nth % 3) oks)) (quot (count oks) 2))))
        (swap! res assoc :reader-failures fails))
      ;; second writer: does H2 still exclude a concurrent opener?
      (when (#{"held" "autoserver"} mode)
        (let [w2 (spawn "w" "percall" dir cfg)
              r2 (recv w2)]
          (if (= r2 [:ready])
            (let [x (ask w2 "commit second")]
              (println " 2nd writer commit while W holds:" x "=> H2 file lock" (if (= :ack (first x)) "does NOT exclude" "excludes") "a second writer")
              (swap! res assoc :second-writer-allowed (= :ack (first x))))
            (println " 2nd writer start:" r2))
          (try (send! w2 "quit") (catch Throwable _)) (.destroy (:p w2))))
      ;; crash: kill -9 the writer holding/using the store, then reader must still read durably
      (.destroyForcibly (:p w))
      (Thread/sleep 500)
      (let [rd (ask r "read")]
        (println " R read after kill -9 of W:" rd)
        (swap! res assoc :after-kill (= :ok (first rd))))
      (println " leftover files:" (vec (sort (map #(.getName %) (.listFiles (io/file dir))))))
      (finally (try (send! r "quit") (catch Throwable _)) (.destroy (:p r))))
    (assoc @res :mode mode)))

(defn -main [& args]
  (if (#{"w" "r"} (first args))
    (let [[role mode dir cfg] args cfg (edn/read-string cfg)]
      ((if (= role "w") role-w role-r) mode dir cfg))
    (let [rs (mapv scenario ["percall" "held" "autoserver" "snapshot"])]
      (println "\nRESULT")
      (doseq [r rs] (println " " (pr-str r)))
      (shutdown-agents) (System/exit 0))))
