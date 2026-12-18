(ns selfdidactic.ui.flow-test
  (:require [clojure.test :refer [deftest is testing]]
            [selfdidactic.ui.flow :as flow]))

(def steps
  [{:agent :writer :prompt :p}
   {:agent :reviewer :prompt :p :concurrent true}
   {:agent :tester :prompt :p :concurrent true}
   {:agent :reviewer :prompt :p :redirect {:agent :writer}}
   {:command {:args ["mvn" "test"]}}])

(deftest step_names_use_the_agent_or_command_and_disambiguate_repeats
  (is (= ["writer" "reviewer (1)" "tester" "reviewer (2)" "mvn"] (flow/step-names steps)))
  (is (= ["a" "b"] (flow/step-names [{:agent :a} {:agent :b}]))))

(deftest sequential_steps_stack_with_one_arrow_between
  (let [{:keys [nodes edges redirects]} (flow/layout [{:agent :a} {:agent :b} {:agent :c}])]
    (is (= [0 1 2] (map :i nodes)))
    (is (apply < (map :y nodes)))
    (is (= 1 (count (set (map :x nodes)))))
    (is (= 2 (count edges)))
    (is (empty? redirects))))

(deftest concurrent_steps_sit_side_by_side_and_branch_then_converge
  (let [{:keys [nodes edges]} (flow/layout steps)
        [_ r t] (filter #(#{1 2} (:i %)) nodes)
        by-i (into {} (map (juxt :i identity)) nodes)]
    (is (= (:y (by-i 1)) (:y (by-i 2))))
    (is (< (:x (by-i 1)) (:x (by-i 2))))
    ;; writer -> 2 members (branch), 2 members -> reviewer (converge), reviewer -> mvn
    (is (= 5 (count edges)))))

(deftest redirects_get_their_own_path_and_keep_content_clear_of_it
  (let [{:keys [nodes redirects]} (flow/layout steps)]
    (is (= 1 (count redirects)))
    (is (every? #(<= (+ (:x %) (:w %)) 264) nodes))))

(deftest labels_are_clipped_to_the_node_but_kept_in_full
  (let [{[n] :nodes} (flow/layout [{:agent :a-very-long-agent-name-indeed-yes}])]
    (is (= "a-very-long-agent-name-indeed-yes" (:label n)))
    (is (<= (count (:text n)) (count (:label n))))))

(deftest empty_pipeline_has_no_nodes
  (is (empty? (:nodes (flow/layout [])))))
