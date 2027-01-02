(ns selfdidactic.maintenance-test
  "Automatic collection of superseded index nodes (task 5.2, design.md 'Storage growth')."
  (:require [clojure.test :refer [deftest is testing]]
            [selfdidactic.datahike :as sdh]
            [selfdidactic.state :as state])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:private steps [{:agent :impl} {:agent :review :redirect {:agent :impl}}])
(defn- store [] (state/local-store "datahike-h2" (str (Files/createTempDirectory "sf-mt-" (make-array FileAttribute 0)))))
(defn- rows
  "Rows in the Konserve table of the (closed) H2 store."
  [{:keys [dir]}]
  (let [table (:table (sdh/scope-identity (#'state/h2-scope {:dir dir})))]
    (with-open [c (java.sql.DriverManager/getConnection (str "jdbc:h2:" (#'state/h2-path {:dir dir})) "sa" "")
                st (.createStatement c)
                rs (.executeQuery st (str "SELECT COUNT(*) FROM " table))]
      (.next rs) (.getLong rs 1))))
(defn- write-intervals! [s eid from n]
  (doseq [i (range from (+ from n))]
    (let [{:keys [interval]} (state/open-interval! s eid 0)]
      (state/complete-interval! s eid steps {:interval interval :step 0 :step-status :ok
                                             :payload {:summary (apply str (repeat 200 "x")) :i i}}))))
(defn- snapshot [s eid]
  {:run (dissoc (state/unfinished-run s) :eid) :pending (state/pending-findings s eid)
   :epoch-held (state/epoch-held? s)})

(deftest maintain-collects-superseded-nodes-and-keeps-the-state
  (let [s (state/acquire-epoch! (store))
        eid (state/begin-run! s {:run-id "r1" :generation 0 :worktree? true :baseline-tree "t0"})]
    (write-intervals! s eid 0 15)
    (let [before (snapshot s eid) rows-before (rows s)
          r (state/maintain! s {:force? true})]
      (is (= :collected (:status r)))
      (is (pos? (:removed r)))
      (is (< (rows s) (/ rows-before 2)) "most rows were superseded nodes")
      (is (= before (snapshot s eid)) "run, intervals, feedback and epoch are unchanged")
      (testing "writes and reads keep working, and a second collection finds little"
        (write-intervals! s eid 15 3)
        (is (= 18 (count (:intervals (state/unfinished-run s)))))
        (is (= :collected (:status (state/maintain! s {:force? true}))))))))

(deftest maintain-runs-only-at-the-threshold-and-never-without-ownership
  (let [s (state/acquire-epoch! (store))
        eid (state/begin-run! s {:run-id "r1" :generation 0 :worktree? true :baseline-tree "t0"})]
    (is (= :skipped (:status (state/maintain! s {}))) "one publish is below the threshold")
    (with-redefs [state/gc-every-publishes 3]
      (write-intervals! s eid 0 2) ; four more publishes
      (is (= :collected (:status (state/maintain! s {})))))
    (is (= :skipped (:status (state/maintain! s {:force? true}))) "the count restarts after a collection")
    (write-intervals! s eid 2 1)
    (let [rows-before (rows s)]
      (state/acquire-epoch! (dissoc s :epoch :store-id)) ; a newer owner displaces this runner
      (is (= {:status :skipped :reason :ownership-lost} (state/maintain! s {:force? true})))
      (is (<= rows-before (+ 2 (rows s))) "a displaced runner collects nothing"))))

(deftest maintain-is-a-no-op-on-other-backends
  (is (= :skipped (:status (state/maintain! (str (Files/createTempDirectory "sf-mt-" (make-array FileAttribute 0))) {:force? true})))))
