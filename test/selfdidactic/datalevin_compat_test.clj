(ns selfdidactic.datalevin-compat-test
  (:require [clojure.test :refer [deftest is]]
            [datalevin.protocol :as protocol]
            [selfdidactic.datalevin-compat :as compat]))

(deftest uncompressed-connections-ignore-the-unused-codec-range
  (compat/enable!)
  (doseq [options [nil {} {:wire-compression :none}]]
    (is (nil? (:compression (protocol/client-wire-opts options)))))
  (is (= 1000000 (:compression-level
                  (protocol/client-wire-opts {:wire-compression-level 1000000}))))
  (compat/enable!)
  (is (nil? (:compression (protocol/client-wire-opts nil)))))

(deftest wire-option-validation-is-retained
  (compat/enable!)
  (doseq [options [{:wire-compression :unknown}
                   {:wire-compression-level nil}
                   {:wire-compression-level "3"}
                   {:wire-compression-threshold -1}
                   {:max-message-size 0}]]
    (is (thrown? clojure.lang.ExceptionInfo (protocol/client-wire-opts options)))))

(deftest enabled-compression-keeps-datalevins-range-validation
  (compat/enable!)
  (is (= :zstd (:compression (protocol/client-wire-opts {:wire-compression :zstd}))))
  (is (thrown? clojure.lang.ExceptionInfo
               (protocol/client-wire-opts {:wire-compression :zstd
                                           :wire-compression-level 1000000}))))
