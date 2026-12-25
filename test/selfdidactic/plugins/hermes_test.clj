(ns selfdidactic.plugins.hermes-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.plugins.events :as e]
            [selfdidactic.plugins.hermes :as sut]))

(def harness
  {:command "hermes"
   :model {:parameter "-m"}
   :skill {:parameter "--skills" :plural true}})

(def base ["hermes" "chat" "--query-file" "-" "--format" "stream-json" "--yolo"])

(deftest build-command-test
  (testing "model and skills map to their CLI flags; the prompt is delivered on stdin"
    (doseq [[label agent prompt flags]
            [["model and skill" {:model "m" :skills [:acd]} "p" ["-m" "m" "--skills" "acd"]]
             ["multiple skills" {:model "m" :skills [:acd :clojure]} "p"
              ["-m" "m" "--skills" "acd" "--skills" "clojure"]]
             ["empty skills" {:model "m" :skills []} "p" ["-m" "m"]]
             ["model absent" {} "p" []]
             ["namespaced keyword model keeps its namespace"
              {:model :anthropic/claude-sonnet-4.6} "p" ["-m" "anthropic/claude-sonnet-4.6"]]
             ["prompt starting with - cannot be mistaken for a flag" {:model "m"} "-x" ["-m" "m"]]]]
      (testing label
        (is (= {:argv (into base flags) :stdin prompt}
               (sut/build-command harness agent prompt))))))

  (testing "extra params pass through"
    (is (= (into base ["-m" "m" "--accept-hooks"])
           (:argv (sut/build-command (assoc harness :extra-params ["--accept-hooks"]) {:model "m"} "p")))))

  (testing "a nil or empty prompt throws"
    (is (thrown? clojure.lang.ExceptionInfo (sut/build-command harness {:model "m"} nil)))
    (is (thrown? clojure.lang.ExceptionInfo (sut/build-command harness {:model "m"} ""))))

  (testing "a value with no harness mapping throws"
    (is (thrown? clojure.lang.ExceptionInfo
                 (sut/build-command (dissoc harness :model) {:model "m"} "p")))))

(deftest exit-reasons-test
  (is (= {1 :failed 130 :interrupted} sut/exit-reasons)))

(deftest translates-a-real-run
  (let [evs (e/events sut/translate (slurp "test/fixtures/events/hermes.jsonl"))]
    (is (not-any? #(= :raw (:kind %)) evs))
    (is (some #(= :tool-call (:kind %)) evs))
    (is (some #(= :tool-result (:kind %)) evs))
    (is (str/includes? (e/reply evs) "4 and 29"))))

(deftest translate-edges
  (is (= [{:kind :tool-call :id "i" :name "read" :input {:path "p"}}]
         (sut/translate {:type "tool_use" :tool_call_id "i" :name "read" :input {:path "p"}})))
  (is (= [{:kind :tool-result :id nil :output "no" :error? true}]
         (sut/translate {:type "tool_result" :output "no" :is_error true})))
  (is (= [{:kind :reply :text ""} {:kind :error :text "boom"}]
         (sut/translate {:type "result" :text "" :error "boom"})))
  (is (nil? (sut/translate {:type "new"}))))
