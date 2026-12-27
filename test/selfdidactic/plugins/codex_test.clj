(ns selfdidactic.plugins.codex-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [selfdidactic.plugins.codex :as sut]
            [selfdidactic.plugins.events :as e]))

(def harness
  {:command "codex" :model {:parameter "-m"} :extra-params ["--sandbox" "workspace-write"]})

(deftest build-command-test
  (is (= {:argv ["codex" "exec" "--json" "-m" "gpt-5.6-luna" "--sandbox" "workspace-write" "-"]
          :stdin "-x"}
         (sut/build-command harness {:model "gpt-5.6-luna"} "-x")))
  (is (thrown? clojure.lang.ExceptionInfo (sut/build-command harness {} "")))
  (is (thrown? clojure.lang.ExceptionInfo (sut/build-command harness {:skills [:acd]} "p"))))

(deftest translate-captured-output
  (let [events (e/events sut/translate (slurp (io/file "test/fixtures/events/codex.jsonl")))]
    (is (= [:error :message :reply
            :tool-call :tool-result :tool-call :tool-result :tool-call :tool-result
            :message :reply]
           (map :kind events)))
    (is (= {:kind :tool-result :id "item_2" :output "hello\n" :error? false} (nth events 4)))
    (is (= "Done." (e/reply events)) "the last message, not the narration")))

(deftest translate-edges
  (is (= [{:kind :thought :text "why\n"}]
         (sut/translate {:type "item.completed" :item {:type "reasoning" :text "why"}})))
  (is (= [{:kind :error :text "nope"}]
         (sut/translate {:type "turn.failed" :error {:message "nope"}})))
  (is (= [{:kind :tool-result :id "i" :output "boom" :error? true}]
         (sut/translate {:type "item.completed"
                         :item {:type "command_execution" :id "i" :aggregated_output "boom"
                                :exit_code 1 :status "failed"}})))
  (is (= [] (sut/translate {:type "item.updated" :item {:type "todo_list"}})))
  (is (nil? (sut/translate {:type "item.completed" :item {:type "something-new"}})))
  (is (nil? (sut/translate {:type "something-new"}))))
