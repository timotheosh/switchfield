(ns selfdidactic.plugins.kiro-test
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.plugins.events :as e]
            [selfdidactic.plugins.kiro :as sut]))

(def harness
  {:command "kiro-cli"
   :model {:parameter "--model"}})

(def base ["kiro-cli" "chat" "--no-interactive" "--output-format" "stream-json"])

(deftest build-command-test
  (testing "model maps to --model and the prompt is delivered on stdin"
    (doseq [[label agent prompt expected]
            [["model and prompt"
              {:model "claude-sonnet-5.5"}
              "do the thing"
              {:argv (into base ["--model" "claude-sonnet-5.5"]) :stdin "do the thing"}]
             ["model absent"
              {}
              "p"
              {:argv base :stdin "p"}]
             ["empty skills supply nothing"
              {:model "m" :skills []}
              "p"
              {:argv (into base ["--model" "m"]) :stdin "p"}]
             ["prompt starting with - cannot be mistaken for a flag"
              {:model "m"}
              "-x"
              {:argv (into base ["--model" "m"]) :stdin "-x"}]]]
      (testing label
        (is (= expected (sut/build-command harness agent prompt))))))

  (testing "extra params pass through"
    (is (= {:argv (into base ["--model" "m" "--trust-tools=fs_read,fs_write"]) :stdin "p"}
           (sut/build-command
            (assoc harness :extra-params ["--trust-tools=fs_read,fs_write"])
            {:model "m"} "p"))))

  (testing "--agent in extra params lands after chat --no-interactive and the model flag"
    (is (= {:argv (into base ["--model" "m" "--agent" "reviewer"]) :stdin "p"}
           (sut/build-command
            (assoc harness :extra-params ["--agent" "reviewer"])
            {:model "m"} "p"))))

  (testing "skills add no flag: they travel in the agent profile"
    (is (= (into base ["--model" "m"])
           (:argv (sut/build-command harness {:model "m" :skills [:acd]} "p")))))

  (testing "a nil prompt throws"
    (is (thrown? clojure.lang.ExceptionInfo
                 (sut/build-command harness {:model "m"} nil))))

  (testing "an empty-string prompt throws"
    (is (thrown? clojure.lang.ExceptionInfo
                 (sut/build-command harness {:model "m"} "")))))

(defn- profile-of [extra-params]
  (json/read-str (:contents (sut/agent-profile :impl {:model "m" :description "d"}
                                               {:extra-params extra-params}))
                 :key-fn keyword))

(deftest agent-profile-test
  (testing "every tool is visible; with no trust flag none is pre-approved"
    (is (= {:name "switchfield-impl" :model "m" :description "d" :prompt "" :tools ["*"]}
           (profile-of nil))))

  (testing "allowedTools mirrors the harness's --trust-tools, and nothing more"
    (doseq [[extra expected]
            [[["--trust-tools=fs_read,fs_write"] ["fs_read" "fs_write"]]
             [["--trust-tools" "fs_read,fs_write"] ["fs_read" "fs_write"]]
             [["--trust-tools=fs_read,execute_bash"] ["fs_read" "shell"]]
             [["--trust-tools="] nil]
             [["--trust-all-tools"] nil]]]
      (testing (pr-str extra)
        (is (= expected (:allowedTools (profile-of extra))))))))

(deftest exit-reasons-test
  (is (= {1 :error 3 :mcp-startup-failed 4 :agent-not-found 143 :interrupted}
         sut/exit-reasons)))

(deftest translates-a-real-run
  (let [evs (e/events sut/translate (slurp "test/fixtures/events/kiro.jsonl"))]
    (is (not-any? #(= :raw (:kind %)) evs))
    (is (some #(= :thought (:kind %)) evs))
    (is (some #(= :tool-call (:kind %)) evs))
    (is (str/includes? (e/reply evs) "33"))))

(deftest translate-edges
  (let [update (fn [m] (sut/translate {:type "sessionUpdate" :data {:update m}}))]
    (is (= [{:kind :tool-result :id "i" :output "no" :error? true}]
           (update {:sessionUpdate "tool_call_update" :toolCallId "i" :status "failed" :rawOutput "no"})))
    (is (= [] (update {:sessionUpdate "tool_call_update" :status "in_progress"})))
    (is (nil? (update {:sessionUpdate "new"}))))
  (is (nil? (sut/translate {:type "new"}))))
