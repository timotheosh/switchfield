(ns selfdidactic.plugins.crush-test
  (:require [clojure.test :refer [deftest is]]
            [selfdidactic.plugins.crush :as sut]))

(def harness
  {:command "crush" :model {:parameter "-m"} :extra-params ["-y"]})

(deftest build-command-test
  (is (= {:argv ["crush" "run" "--quiet" "-m" "openrouter/deepseek/deepseek-v4.1-flash" "-y"] :stdin "-x"}
         (sut/build-command harness {:model "openrouter/deepseek/deepseek-v4.1-flash"} "-x")))
  (is (= ["crush" "run" "--quiet" "-y"] (:argv (sut/build-command harness {} "p"))))
  (is (thrown? clojure.lang.ExceptionInfo (sut/build-command harness {} "")))
  (is (thrown? clojure.lang.ExceptionInfo (sut/build-command harness {:skills [:acd]} "p"))))
