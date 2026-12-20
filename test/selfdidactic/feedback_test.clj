(ns selfdidactic.feedback-test
  (:require [clojure.test :refer [deftest is testing]]
            [selfdidactic.feedback :as sut]
            [selfdidactic.pipeline :as pipeline]))

(def steps
  [{:agent :tw} {:agent :impl}
   {:agent :review-a :concurrent true :redirect {:agent :impl :max 2}}
   {:agent :review-b :concurrent true :redirect {:agent :tw :max 1}}])

(def reports
  [{:interval 10 :step 2 :step-status :redirect :verdict ["a" "b"]}
   {:interval 11 :step 3 :step-status :redirect :verdict {:problem "c"}}])

(deftest mixed-targets-preserve-every-finding-and-select-one-redirect
  (let [pending (reduce #(sut/complete %1 [] steps %2) [] reports)]
    (is (= [[10 0] [10 1] [11 0]] (mapv :id pending)))
    (is (= [1 1 0] (mapv :target pending)))
    (is (= {:target 0 :redirects {2 1 3 1} :sources [2 3]}
           (sut/routing steps {} reports)))
    (is (= ["a" "b"] (mapv :value (sut/pending-for pending 1))))
    (is (= [{:problem "c"}] (mapv :value (sut/pending-for pending 0))))
    (let [prompt (pipeline/render-context {:findings pending})]
      (is (every? #(.contains prompt %) [":review-a" ":review-b" "interval 10" "interval 11" "a" "b" "c"])))))

(deftest budgets-are-checked-for-every-reporting-member-before-charging
  (is (= {:exhausted 3} (sut/routing steps {3 1} reports)))
  (is (= {:target 1 :redirects {2 1 3 1} :sources [2]}
         (sut/routing steps {3 1} [(first reports) {:step 3 :step-status :ok}]))))

(deftest acknowledgement-is-limited-to-successful-interval-input
  (let [pending (sut/findings steps (first reports))
        attached [(first pending)]
        finish #(sut/complete pending attached steps %)]
    (is (= pending (finish {:step-status :step-failed})))
    (is (= pending (finish {:step-status :ok :restored? true})))
    (is (= [(second pending)] (finish {:step-status :ok})))
    (testing "a saved review with issues succeeds, acknowledges input and publishes output"
      (let [result (finish (second reports))]
        (is (= [[10 1] [11 0]] (mapv :id result)))))
    (testing "saving the same source result again does not duplicate findings"
      (is (= pending (sut/complete pending [] steps (first reports)))))))
