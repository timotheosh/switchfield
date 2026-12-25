(ns selfdidactic.plugins.events-test
  (:require [clojure.test :refer [deftest is]]
            [selfdidactic.plugins.events :as e]))

(defn- tr [{:keys [t x]}] (case t "m" [{:kind :message :text x}] "skip" [] "boom" (throw (Exception.)) nil))

(deftest translation
  (is (= [{:kind :message :text "a"}] (e/events tr "{\"t\":\"m\",\"x\":\"a\"}\n{\"t\":\"skip\"}\n")))
  (is (= [{:kind :raw :text "Warning: x"}] (e/events tr "Warning: x\n")))
  (is (= [{:kind :raw :text "{\"t\":\"new\"}"}] (e/events tr "{\"t\":\"new\"}\n")))
  (is (= [{:kind :raw :text "{\"t\":\"boom\"}"}] (e/events tr "{\"t\":\"boom\"}\n")))
  (is (= [{:kind :raw :text "plain"}] (e/events nil "plain\n"))))

(deftest lazy-throwing-translator
  (is (= [{:kind :raw :text "{}"}] (e/events (fn [_] (map (fn [_] (throw (Exception.))) [1])) "{}"))))

(deftest trailing-data-is-raw
  (is (= [{:kind :raw :text "{} x"}] (e/events (constantly []) "{} x"))))

(deftest blank-lines
  (is (= [{:kind :raw :text "a"} {:kind :raw :text "b"}] (e/events nil "a\n\n  \nb\n")))
  (is (= [] (e/events (constantly nil) "\n"))))

(deftest empty-output
  (is (= [] (e/events nil "")))
  (is (= [] (e/events nil nil))))

(deftest non-objects-are-raw
  (is (= [{:kind :raw :text "42"} {:kind :raw :text "[1]"}] (e/events (constantly []) "42\n[1]\n"))))

(deftest coalescing
  (is (= [{:kind :thought :text "ab"} {:kind :message :text "cd"} {:kind :raw :text "e"} {:kind :raw :text "f"}]
         (e/coalesce [{:kind :thought :text "a"} {:kind :thought :text "b"}
                      {:kind :message :text "c"} {:kind :message :text "d"}
                      {:kind :raw :text "e"} {:kind :raw :text "f"}]))))

(deftest replies
  (is (= "ab" (e/reply [{:kind :message :text "a"} {:kind :message :text "b"}])))
  (is (= "a\nb" (e/reply [{:kind :message :text "a"} {:kind :tool-call} {:kind :message :text "b"}])))
  (is (= "final" (e/reply [{:kind :message :text "a"} {:kind :reply :text "final"}])))
  (is (nil? (e/reply [{:kind :raw :text "x"}]))))

(deftest replies-ignore-thoughts-and-raw-lines
  (is (= "ab" (e/reply [{:kind :message :text "a"} {:kind :thought :text "t"}
                        {:kind :raw :text "Warning"} {:kind :message :text "b"}]))))

(deftest blank-replies-fall-back-to-the-messages
  (is (= "a" (e/reply [{:kind :message :text "a"} {:kind :reply :text ""}])))
  (is (nil? (e/reply [{:kind :reply :text " \n"}]))))

(deftest blank-messages-are-no-reply
  (is (nil? (e/reply [{:kind :message :text nil}])))
  (is (nil? (e/reply [{:kind :message :text "\n"}]))))

(deftest non-string-replies-are-ignored
  (is (= "a" (e/reply [{:kind :message :text "a"} {:kind :reply :text {:o 1}}])))
  (is (nil? (e/reply [{:kind :reply :text [1]}]))))
