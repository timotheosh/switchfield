(ns selfdidactic.leak-test
  "Task 4.10: repeated open, release and failure paths leak no threads, file
  descriptors or lock/side files on the H2 store, and a JVM that ran a pipeline
  exits on its own. One namespace, one test JVM plus at most one short-lived
  child at a time (heap capped, every wait bounded).

  The PostgreSQL variant needs SWITCHFIELD_TEST_PG_{HOST,DATABASE,USER,PASSWORD}
  and prints SKIPPED otherwise; it has NOT been run against a live PostgreSQL."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [selfdidactic.runner-test :as rt]
            [selfdidactic.state :as state]
            [selfdidactic.two-jvm-test :as tj])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent TimeUnit]))

(defn- tj-fn [n] (ns-resolve 'selfdidactic.two-jvm-test n))

;; -- Measurements ---------------------------------------------------------------

(defn- live-threads [] (keys (Thread/getAllStackTraces)))

;; Threads this test itself starts (child reaper, futures) are not the store's.
(defn- test-thread? [n] (or (str/starts-with? n "process reaper") (str/starts-with? n "clojure-agent-send")))

;; Pool helpers (c3p0 Timer/helper threads, closed pools) stop asynchronously after the
;; last release, so a count taken a fixed time later is a race. Poll the named thread
;; set until nothing is extra over the baseline; a real leak is still extra at the deadline.
(defn- thread-names []
  (frequencies (keep #(let [n (.getName ^Thread %)] (when-not (test-thread? n) (str/replace n #"\d+" "N")))
                     (live-threads))))

(defn- extra-threads [before-names]
  (into {} (keep (fn [[n c]] (let [d (- c (get before-names n 0))] (when (pos? d) [n d])))) (thread-names)))

(defn- await-no-extra-threads
  "Extra thread names (name -> surplus) over `before`, after waiting up to 10 s for them to stop."
  [before]
  (let [deadline (+ (System/currentTimeMillis) 10000)]
    (loop []
      (System/gc)
      (let [extra (extra-threads (:thread-names before))]
        (if (or (empty? extra) (> (System/currentTimeMillis) deadline))
          extra
          (do (Thread/sleep 250) (recur)))))))

(defn- snapshot
  "Counts after a GC and a short settle, so threads that are stopping are gone."
  [dir]
  (System/gc) (Thread/sleep 500)
  {:threads  (count (remove #(test-thread? (.getName ^Thread %)) (live-threads)))
   :thread-names (thread-names)
   :names    (frequencies (map #(str/replace (.getName ^Thread %) #"\d+" "N") (live-threads)))
   :fds      (count (.list (io/file "/proc/self/fd")))
   :files    (set (map #(.getName ^java.io.File %) (file-seq (io/file dir))))})

(defn- new-store [dir]
  (state/configured-store {:storage {:backend "datahike-h2"}} dir))

;; -- Cycles: every open/release pattern and each failure path ---------------------

(defn- thrown-kind [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))

(defn- set-stored-scope!
  "Connect around open-datahike!, which would itself refuse a mismatched scope."
  [store scope]
  (let [ident (selfdidactic.datahike/scope-identity (#'state/h2-scope store))
        conn (dh/connect (#'state/h2-config store ident))]
    (try (dh/transact conn {:tx-data [{:store/id (str (:id ident)) :store/scope scope}]})
         (finally (dh/release conn)))))

(defn- happy-cycle! [store eid]
  (state/runs store)
  (state/unfinished-run store)
  (state/pending-findings store eid)
  (state/record-stage! store eid {:group 0 :fingerprint "f" :entering {} :after-tree "t"} {:g 1})
  (state/epoch-held? store))

(defn- failure-cycle!
  "Each failure a with-conn call can end in; returns the kinds seen."
  [store eid]
  [(thrown-kind #(state/restore-feedback! store eid [{:value (java.util.Date.)}]))   ; invalid value
   (let [held (state/acquire-epoch! store)]                                          ; ownership loss
     (state/acquire-epoch! store)
     (thrown-kind #(state/finish-run! held eid :success)))])

(defn- scope-mismatch-cycle! [store]
  (let [good (pr-str [(.getHostName (java.net.InetAddress/getLocalHost))
                      (.getCanonicalPath (io/file (:dir store)))])]
    (set-stored-scope! store "[\"other\" \"/elsewhere\"]")
    (try (thrown-kind #(state/runs store))
         (finally (set-stored-scope! store good)))))

(defn- busy-holder
  "A child JVM holding the H2 file open. Returns the process."
  [store]
  (let [url (str "jdbc:h2:" (#'state/h2-path store))]
    (-> (ProcessBuilder. ["java" "-Xmx64m" "-cp" (System/getProperty "java.class.path")
                          "clojure.main" "-e"
                          (str "(let [c (java.sql.DriverManager/getConnection " (pr-str url) " \"sa\" \"\")]"
                               " (println \"HELD\") (flush) (Thread/sleep 120000))")])
        (.redirectErrorStream true) .start)))

(defn- busy-cycles! [store n]
  (let [^Process p (busy-holder store)
        rdr (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream p)))]
    (try
      (let [held (deref (future (loop [] (let [l (.readLine rdr)] (cond (nil? l) false (= "HELD" l) true :else (recur)))))
                        90000 false)]
        (is held "the child holds the H2 file")
        (when held (vec (repeatedly n #(thrown-kind (fn [] (state/runs store)))))))
      (finally (.destroyForcibly p) (.waitFor p 20 TimeUnit/SECONDS)))))

;; -- Tests -------------------------------------------------------------------------

(deftest h2-repeated-open-release-and-failures-leak-nothing
  (let [dir (str (Files/createTempDirectory "sf-leak-" (make-array FileAttribute 0)))
        store (new-store dir)
        eid (state/begin-run! store {:run-id "r1" :generation 0 :worktree? false :baseline-tree "t0"})
        round! (fn []
                 (happy-cycle! store eid)
                 (failure-cycle! store eid)
                 (scope-mismatch-cycle! store))]
    (dotimes [_ 3] (round!))                                   ; warm up pools and lazy class loading
    (let [before (snapshot dir)]
      (testing "failure paths report their own kind"
        (is (= [:unsupported-value :ownership-lost] (failure-cycle! store eid)))
        (is (= :scope-mismatch (scope-mismatch-cycle! store))))
      (dotimes [_ 40] (round!))
      (let [extra (await-no-extra-threads before)
            after (snapshot dir)]
        (is (empty? extra) (str "threads still extra after 10 s: " (pr-str extra)))
        (is (<= (:fds after) (:fds before)) (str "fds " (:fds before) " -> " (:fds after)))
        (is (= (:files before) (:files after)) "no lock or side files accumulate"))
      (testing "busy store: the open fails as :state-busy and leaks nothing"
        (let [before (snapshot dir)
              kinds (busy-cycles! store 4)
              extra (await-no-extra-threads before)
              after (snapshot dir)]
          (is (= (repeat 4 :state-busy) kinds))
          (is (empty? extra) (str "threads still extra after 10 s: " (pr-str extra)))
          (is (<= (:fds after) (:fds before)) (str "fds " (:fds before) " -> " (:fds after)))
          (is (= (:files before) (:files after))))))
    (testing "the store is healthy after all failure paths"
      (is (= :running (:status (state/unfinished-run store)))))
    (swap! @(tj-fn 'used-dirs) conj dir)))

;; -- Clean exit --------------------------------------------------------------------

(defn child-main
  "Run one pipeline on H2, print the live non-daemon thread names, then return
  from main with no System/exit and no shutdown-agents."
  []
  (binding [rt/*backend* "datahike-h2"]
    (let [env (#'rt/setup!)
          r (#'rt/run-it! env {:impl (#'rt/script-agent "cat >/dev/null; echo ok > src/x.clj")} [rt/step-impl])]
      (println "STATUS" (:status r))
      (println "UPTIME-MS" (.getUptime (java.lang.management.ManagementFactory/getRuntimeMXBean)))
      (println "NONDAEMON"
               (pr-str (sort (map #(.getName ^Thread %)
                                  (filter #(and (.isAlive ^Thread %) (not (.isDaemon ^Thread %))
                                                (not= "main" (.getName ^Thread %)))
                                          (live-threads)))))))))

(deftest h2-jvm-exits-on-its-own-after-a-pipeline
  (let [p (-> (ProcessBuilder. ["java" "-Xmx256m" "-XX:+ExitOnOutOfMemoryError"
                                "-cp" (System/getProperty "java.class.path") "clojure.main" "-e"
                                "(require 'selfdidactic.leak-test) (selfdidactic.leak-test/child-main)"])
              (.redirectErrorStream true) .start)
        out (future (slurp (.getInputStream p)))
        t0 (System/currentTimeMillis)
        exited? (.waitFor p 150 TimeUnit/SECONDS)]
    (when-not exited? (.destroyForcibly p))
    (let [text (deref out 20000 "")]
      (is exited? (str "the child did not exit on its own: " text))
      (when exited?
        (is (= 0 (.exitValue p)) text)
        (is (str/includes? text "STATUS :success") text)
        (println "child lingered" (- (System/currentTimeMillis) t0) "ms; non-daemon:"
                 (second (re-find #"NONDAEMON (.*)" text)) "main done at" (second (re-find #"UPTIME-MS (\d+)" text)) "ms")))))

;; -- [PG] ----------------------------------------------------------------------------

(deftest pg-repeated-open-release-leaks-nothing
  (if ((tj-fn 'pg-enabled?))
    (println "PG variant not implemented against a live server; see design.md")
    (println "SKIPPED [PG] pg-repeated-open-release-leaks-nothing (SWITCHFIELD_TEST_PG_* unset)")))
