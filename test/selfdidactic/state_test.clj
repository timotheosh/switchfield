(ns selfdidactic.state-test
  (:require [clojure.test :refer [deftest is testing]]
            [selfdidactic.state :as sut])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *backend* "datalevin")

(defn- temp-dir []
  (sut/local-store *backend*
                   (str (Files/createTempDirectory "switchfield-state-" (make-array FileAttribute 0)))))

(def ^:private start {:g 0 :redirects {} :context {}})

(defn- begin! [dir]
  (sut/begin-run! dir {:run-id "r1" :generation 0 :worktree? true :baseline-tree "t0"}))

(deftest a-branch-that-never-ran-has-no-state-and-no-database
  (let [dir (temp-dir)]
    (is (nil? (sut/unfinished-run dir)))
    (is (= [] (sut/runs dir)))
    (is (not (.exists (java.io.File. (if (map? dir) (:dir dir) dir) "db"))) "reading creates nothing")))

(deftest a-stage-and-its-cursor-are-committed-together
  (let [dir (temp-dir)
        eid (begin! dir)
        ok  {:group 0 :fingerprint "f0" :entering start :after-tree "t1"}]
    (sut/record-stage! dir eid ok {:g 1 :redirects {} :context {}})
    (testing "both facts are there"
      (let [run (sut/unfinished-run dir)]
        (is (= [ok] (:stages run)))
        (is (= 1 (:g (:cursor run))))))
    (testing "a transaction that fails leaves neither the stage nor the cursor move"
      (is (thrown? Exception
                   (sut/record-stage! dir eid (assoc ok :group "not a number")
                                      {:g 2 :redirects {} :context {}})))
      (let [run (sut/unfinished-run dir)]
        (is (= 1 (count (:stages run))))
        (is (= 1 (:g (:cursor run))))))))

(deftest only-the-latest-run-that-did-not-succeed-is-unfinished
  (let [dir (temp-dir)
        e1  (begin! dir)]
    (is (= "r1" (:run-id (sut/unfinished-run dir))))
    (sut/finish-run! dir e1 :step-failed)
    (is (= :step-failed (:status (sut/unfinished-run dir))) "a failed run is resumable")
    (sut/finish-run! dir e1 :success)
    (is (nil? (sut/unfinished-run dir)))
    (let [e2 (begin! dir)]
      (sut/finish-run! dir e2 :superseded)
      (is (nil? (sut/unfinished-run dir)))
      (is (= [:success :superseded] (map :status (sut/runs dir))) "history is kept"))))

(def feedback-steps [{:agent :impl}
                     {:agent :review :redirect {:agent :impl}}])

(defn- publish! [dir eid value]
  (let [interval (:interval (sut/open-interval! dir eid 1))]
    (sut/complete-interval! dir eid feedback-steps
                            {:interval interval :step 1 :step-status :redirect :verdict [value]})
    interval))

(deftest intervals-attach-pending-findings-and-acknowledge-only-on-success
  (let [dir (temp-dir) eid (begin! dir)
        source (publish! dir eid "first")
        first-input (sut/pending-findings dir eid)
        failed (sut/open-interval! dir eid 0)]
    (testing "opening saves interval input while leaving it pending"
      (is (= first-input (:findings failed)))
      (is (= :open (:interval/status (last (:intervals (sut/unfinished-run dir))))))
      (is (= first-input (sut/pending-findings dir eid))))
    (sut/complete-interval! dir eid feedback-steps
                            (assoc failed :step 0 :step-status :step-failed))
    (let [retry (sut/open-interval! dir eid 0)]
      (is (not= (:interval failed) (:interval retry)))
      (is (= first-input (:findings retry)))
      (publish! dir eid "later")
      (sut/complete-interval! dir eid feedback-steps
                              (assoc retry :step 0 :step-status :ok))
      (is (= ["later"] (mapv :value (sut/pending-findings dir eid))))
      (let [intervals (:intervals (sut/unfinished-run dir))]
        (is (= [:succeeded :failed :succeeded :succeeded] (mapv :interval/status intervals)))
        (is (= [[source 0]] (mapv :id (:interval/findings (second intervals)))))))
    (testing "checkpoint restoration restores pending facts, retaining interval history"
      (sut/restore-feedback! dir eid first-input)
      (is (= first-input (sut/pending-findings dir eid)))
      (is (= 4 (count (:intervals (sut/unfinished-run dir))))))))
