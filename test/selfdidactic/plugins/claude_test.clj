(ns selfdidactic.plugins.claude-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.plugins.claude :as sut]
            [selfdidactic.plugins.events :as e]))

(def harness
  {:command "claude" :model {:parameter "--model"} :extra-params ["--permission-mode" "acceptEdits"]})

(deftest build-command-test
  (is (= {:argv ["claude" "-p" "--output-format" "stream-json" "--verbose"
                 "--model" "haiku" "--permission-mode" "acceptEdits"]
          :stdin "-x"}
         (sut/build-command harness {:model "haiku"} "-x")))
  (is (thrown? clojure.lang.ExceptionInfo (sut/build-command harness {} ""))))

(deftest agent-profile-test
  (let [{:keys [directory skills-directory suffix contents]}
        (sut/agent-profile :impl {:model "m" :description "Does: things" :skills [:acd]} harness)]
    (is (= [[".claude" "agents"] [".claude" "skills"] ".md"] [directory skills-directory suffix]))
    (testing "the file is named as the command selects it"
      (is (str/starts-with? contents "---\nname: switchfield-impl\ndescription: \"Does: things\"\n")))
    (is (str/includes? contents "skills: [\"acd\"]\n"))
    (is (str/includes? contents "Skill tool: acd")))
  (is (not (str/includes? (:contents (sut/agent-profile :impl {:model "m"} harness)) "skill"))))

(deftest translate-captured-output
  (let [events (e/events sut/translate (slurp (io/file "test/fixtures/events/claude.jsonl")))]
    (is (= [:thought :message :tool-call :tool-result :message :error :reply] (map :kind events)))
    (is (= {:kind :tool-result :id "toolu_1" :output "hello" :error? false} (nth events 3)))
    (is (str/includes? (:text (nth events 5)) "Bash"))
    (is (= "Done." (e/reply events)))))

(deftest translate-edges
  (is (= [{:kind :error :text "Failed to authenticate"}]
         (sut/translate {:type "result" :is_error true :result "Failed to authenticate"})))
  (is (= [{:kind :error :text "error_max_turns"}]
         (sut/translate {:type "result" :is_error true :subtype "error_max_turns"})))
  (is (= [] (sut/translate {:type "user" :message {:content "text"}})))
  (is (= [] (sut/translate {:type "user" :message {:content [{:type "text" :text "skill body"}]}})))
  (is (nil? (sut/translate {:type "something-new"}))))
