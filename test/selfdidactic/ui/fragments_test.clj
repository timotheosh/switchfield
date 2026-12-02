(ns selfdidactic.ui.fragments-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.ui.fragments :as fragments]))

(def src (slurp "test/resources/ui/commented.edn"))

(defn- reading [text]
  (edn/read-string {:default tagged-literal} text))

(defn- step-lines [text]
  (str/split-lines text))

(defn- dissoc-in-steps [m]
  (update-in m [:pipelines :development] dissoc :steps))

(deftest move-preserves-unrelated-text
  (let [{:keys [text]} (fragments/apply-op
                        src {:op :move :path [:pipelines :development :steps] :from 0 :to 2})
        before (reading src)
        after (reading text)
        steps (get-in before [:pipelines :development :steps])]
    (is (= [(steps 1) (steps 2) (steps 0)]
           (get-in after [:pipelines :development :steps])))
    (is (= (dissoc-in-steps before) (dissoc-in-steps after)))
    (testing "every comment stays exactly where it was"
      (is (= (re-seq #";.*" src) (re-seq #";.*" text))))
    (testing "lines outside the steps vector are byte-identical and in place"
      (is (= (take 6 (step-lines src)) (take 6 (step-lines text))))
      (is (= (drop-while #(not (str/includes? % ":created")) (step-lines src))
             (drop-while #(not (str/includes? % ":created")) (step-lines text)))))))

(deftest assoc-redirect-preserves-text
  (let [{:keys [text]} (fragments/apply-op
                        src {:op :assoc-in
                             :path [:pipelines :development :steps 2 :redirect]
                             :value {:agent :implementer}})]
    (is (= {:agent :implementer}
           (get-in (reading text) [:pipelines :development :steps 2 :redirect])))
    (is (= src (str/replace text " :redirect {:agent :implementer}" ""))
        "text is identical except the inserted key")
    (is (str/includes? text ";; trailing comment"))))

(deftest assoc-creates-missing-maps
  (let [{:keys [text]} (fragments/apply-op src {:op :assoc-in :path [:skills :new :deep] :value 1})]
    (is (= 1 (get-in (reading text) [:skills :new :deep])))))

(deftest dissoc-in
  (let [{:keys [text]} (fragments/apply-op
                        src {:op :dissoc-in :path [:pipelines :development :steps 2 :verdict]})]
    (is (nil? (get-in (reading text) [:pipelines :development :steps 2 :verdict])))
    (is (= :reviewer (get-in (reading text) [:pipelines :development :steps 2 :agent])))
    (is (str/includes? text ";; second step, with   odd   spacing"))))

(deftest unsupported-leaves-text
  (is (:unsupported (fragments/apply-op src {:op :assoc-in :path [:pipelines :development :created :x] :value 1})))
  (is (:unsupported (fragments/apply-op src {:op :assoc-in :path [:pipelines :development :tagged :a] :value 2})))
  (is (:unsupported (fragments/apply-op src {:op :move :path [:skills] :from 0 :to 1}))))
