(ns selfdidactic.mvstore-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t :refer [deftest is testing]]
            [selfdidactic.runner-test :as runner-tests]
            [selfdidactic.state :as state]
            [selfdidactic.state-test :as state-tests])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir []
  (str (Files/createTempDirectory "switchfield-mvstore-" (make-array FileAttribute 0))))

(defn- begin! [store id]
  (state/begin-run! store {:run-id id :generation 0 :worktree? true :baseline-tree "t0"}))

(deftest persistence-and-runner-contracts-on-mvstore
  (binding [state-tests/*backend* "mvstore" runner-tests/*backend* "mvstore"]
    (t/test-vars (for [ns ['selfdidactic.state-test 'selfdidactic.runner-test]
                       var (vals (ns-interns ns)) :when (:test (meta var))]
                   var))))

(deftest backend-selection-retains-default-and-refuses-mixed-history
  (is (= "branch" (state/local-store nil "branch")))
  (is (= "branch" (state/local-store "datalevin" "branch")))
  (let [dir (temp-dir) mv (state/local-store "mvstore" dir)]
    (begin! mv "mv")
    (is (.isFile (io/file dir "db/state.mv.db")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"MVStore history" (state/runs dir)))
    (is (not (.exists (io/file dir "db/data.mdb"))))
    (is (= ["mv"] (mapv :run-id (state/runs mv)))))
  (let [dir (temp-dir) mv (state/local-store "mvstore" dir)]
    (begin! dir "native")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Datalevin history" (state/runs mv)))
    (is (not (.exists (io/file dir "db/state.mv.db"))))
    (is (= ["native"] (mapv :run-id (state/runs dir))))))

(deftest concurrent-state-actions-retain-all-runs
  (let [store (state/local-store "mvstore" (temp-dir))
        writes (mapv #(future (begin! store (str "run-" %))) (range 8))]
    (doseq [write writes] @write)
    (is (= (set (map #(str "run-" %) (range 8)))
           (set (map :run-id (state/runs store)))))))
