(ns selfdidactic.ui.model-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.ui.model :as m]))

(def steps (:steps (get-in (edn/read-string (slurp "resources/timetable/example-pipeline.edn"))
                           [:pipelines :development])))

;; entry shapes as the runner appends them (runner.clj run-stage!/finish!)
(def header {:entry :header :pipeline :development :writes [] :resumed? true})
(defn attempt [i n & [kw]]
  (merge {:entry :attempt :step i :agent :x :attempt n :process :ok :verdict nil
          :violations [] :log (str "logs/r/step-" i ".log")} kw))
(def redirect {:entry :redirect :from 2 :to 1 :count 1})

(deftest run-view-statuses
  (let [entries [header (attempt 0 1) (attempt 1 1) (attempt 2 1 {:verdict {:findings [1]}})
                 redirect (attempt 1 2) (attempt 2 2)
                 (attempt 3 1 {:violations [{:kind :x}]})
                 {:entry :terminal :status :violations :step 3}
                 ]
        v (m/run-view entries steps)]
    (is (= [:ok :ok :ok :violations :pending] (map :status (:steps v))))
    (is (= [1 2 2 1 0] (map :attempts (:steps v))))
    (is (= [0 0 1 0 0] (map :redirects (:steps v))))
    (is (= [{:kind :x}] (:violations (nth (:steps v) 3))))
    (is (= {:state :failed :exit-status :violations :resumed? true}
           (select-keys v [:state :exit-status :resumed?])))
    (testing "redirected, failed, success and running"
      (is (= :redirected (:status (nth (:steps (m/run-view [(attempt 2 1) redirect] steps)) 2))))
      (let [f (m/run-view [(attempt 0 1) {:entry :terminal :status :step-failed :step 0}] steps)]
        (is (= :failed (:status (first (:steps f))))))
      (let [s (m/run-view [{:entry :terminal :status :success :step nil :worktree "/w"}] steps)]
        (is (= [:success "/w"] ((juxt :state :worktree) s))))
      (is (= :running (:state (m/run-view [header] steps))))
      (is (= :interrupted (:state (m/run-view [header] steps :stale)))))))

(deftest unfinished
  (let [rec (fn [& es] {:entries (vec es)})]
    (is (m/unfinished? (rec header {:entry :terminal :status :violations}) :none))
    (is (not (m/unfinished? (rec header {:entry :terminal :status :success}) :none)))
    (is (m/unfinished? (rec header (attempt 0 1)) :stale))
    (is (m/unfinished? (rec header (attempt 0 1)) :none))
    (is (not (m/unfinished? (rec header (attempt 0 1)) :running)))
    (is (not (m/unfinished? nil :none)))))

(deftest layout-and-edges
  (let [s [{:agent :a} {:agent :b :concurrent true} {:agent :c :concurrent true} {:agent :d}]]
    (is (= [{:group 0 :members [{:index 0 :step {:agent :a}}] :concurrent? false}
            {:group 1 :members [{:index 1 :step (s 1)} {:index 2 :step (s 2)}] :concurrent? true}
            {:group 2 :members [{:index 3 :step {:agent :d}}] :concurrent? false}]
           (m/steps->layout s))))
  (is (= [{:from 2 :to 1} {:from 3 :to 1}] (m/redirect-edges steps))))
