(ns selfdidactic.plugins.opencode-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.plugins.events :as e]
            [selfdidactic.plugins.opencode :as sut]))

(def harness
  {:command "opencode"
   :model {:parameter "-m"}})

(deftest build-command-test
  (testing "model maps to -m and the prompt is delivered on stdin"
    (doseq [[label agent prompt expected]
            [["model and prompt"
              {:model "anthropic/claude-sonnet-4.6"}
              "do the thing"
              {:argv ["opencode" "run" "--standalone" "--format" "json" "--thinking" "-m" "anthropic/claude-sonnet-4.6"]
               :stdin "do the thing"}]
             ["model absent"
              {}
              "p"
              {:argv ["opencode" "run" "--standalone" "--format" "json" "--thinking"] :stdin "p"}]
             ["empty skills supply nothing"
              {:model "m" :skills []}
              "p"
              {:argv ["opencode" "run" "--standalone" "--format" "json" "--thinking" "-m" "m"] :stdin "p"}]
             ["prompt starting with - cannot be mistaken for a flag"
              {:model "m"}
              "-x"
              {:argv ["opencode" "run" "--standalone" "--format" "json" "--thinking" "-m" "m"] :stdin "-x"}]]]
      (testing label
        (is (= expected (sut/build-command harness agent prompt))))))

  (testing "extra params pass through"
    (is (= {:argv ["opencode" "run" "--standalone" "--format" "json" "--thinking" "-m" "m" "--auto" "--print-logs"] :stdin "p"}
           (sut/build-command (assoc harness :extra-params ["--auto" "--print-logs"])
                              {:model "m"}
                              "p"))))

  (testing "skills add no flag: they travel in the agent profile"
    (is (= ["opencode" "run" "--standalone" "--format" "json" "--thinking" "-m" "m"]
           (:argv (sut/build-command harness {:model "m" :skills [:acd]} "p")))))

  (testing "a nil prompt throws"
    (is (thrown? clojure.lang.ExceptionInfo
                 (sut/build-command harness {:model "m"} nil))))

  (testing "an empty-string prompt throws"
    (is (thrown? clojure.lang.ExceptionInfo
                 (sut/build-command harness {:model "m"} "")))))

(deftest translates-a-real-run
  (let [evs (e/events sut/translate (slurp "test/fixtures/events/opencode.jsonl"))]
    (is (not-any? #(= :raw (:kind %)) evs))
    (is (some #(= :thought (:kind %)) evs))
    (is (some #(= :tool-call (:kind %)) evs))
    (is (str/includes? (e/reply evs) "4 and 29"))))

(deftest translate-edges
  (is (= [{:kind :error :text "{\"name\":\"X\"}"}]
         (sut/translate {:type "error" :error {:name "X"}})))
  (is (= [{:kind :tool-call :id "i" :name "read" :input {:path "p"}}
          {:kind :tool-result :id "i" :output "no" :error? true}]
         (sut/translate {:type "tool_use"
                         :part {:id "i" :tool "read"
                                :state {:status "error" :input {:path "p"} :output "no"}}})))
  (is (= "boom" (:output (second (sut/translate {:type "tool_use"
                                                 :part {:id "i" :tool "read"
                                                        :state {:status "error" :error "boom"}}})))))
  (is (nil? (sut/translate {:type "new"}))))
