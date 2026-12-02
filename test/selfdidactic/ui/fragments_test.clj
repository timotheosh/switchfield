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

(defn- move [from to]
  (:text (fragments/apply-op
          src {:op :move :path [:pipelines :development :steps] :from from :to to})))

(defn- steps-of [text] (get-in (reading text) [:pipelines :development :steps]))

(defn- outside-steps [text]
  (concat (take 6 (step-lines text))
          (drop-while #(not (str/includes? % ":created")) (step-lines text))))

(def ^:private second-unit
  "    ;; second step, with   odd   spacing\n    {:agent   :implementer    :prompt :implementer}   ; trailing note\n")

(def ^:private third-unit
  "    ;; third step\n    {:agent :reviewer\n     :prompt :correctness-review\n     :verdict :findings}")

(deftest move-preserves-unrelated-text
  (doseq [[from to] [[0 2] [1 0] [2 0] [1 2]]]
    (let [text (move from to)
          orig (steps-of src)
          without (into (subvec orig 0 from) (subvec orig (inc from)))]
      (testing (str from " -> " to)
        (is (= (vec (concat (take to without) [(orig from)] (drop to without)))
               (steps-of text)))
        (is (= (outside-steps src) (outside-steps text))
            "lines outside the moved range are byte-identical")
        (is (str/includes? text "   [;; first step\n") "header comment stays put")
        (is (str/includes? text second-unit)
            "own-line comment above and same-line trailing comment travel with the step")
        (is (str/includes? text third-unit) "own-line comment travels with the step")
        (is (str/includes? text "]   ;; end of steps\n"))))))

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
  (is (:unsupported (fragments/apply-op src {:op :move :path [:skills] :from 0 :to 1})))
  (doseq [op [{:op :assoc-in :path [:pipelines :development :created :x] :value 1}
              {:op :assoc-in :path [:pipelines :development :tagged :a] :value 2}
              {:op :move :path [:skills] :from 0 :to 1}
              {:op :dissoc-in :path [:pipelines :development :steps 0]}
              {:op :assoc-in :path [:skills :f] :value inc}]]
    (let [r (fragments/apply-op src op)]
      (is (:unsupported r) (pr-str op))
      (is (not (contains? r :text)) (pr-str op)))))
