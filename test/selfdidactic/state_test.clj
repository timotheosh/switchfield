(ns selfdidactic.state-test
  (:require [clojure.test :refer [deftest is testing]]
            [selfdidactic.state :as sut])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *backend* "datahike-h2")
(def ^:dynamic *postgresql* nil)

(defn- temp-dir []
  (sut/configured-store {:storage {:backend *backend*} :postgresql *postgresql*}
                   (str (Files/createTempDirectory "switchfield-state-" (make-array FileAttribute 0)))))

(def ^:private start {:g 0 :redirects {} :context {}})

(defn- begin! [dir]
  (sut/begin-run! dir {:run-id "r1" :generation 0 :worktree? true :baseline-tree "t0"}))

(deftest a-branch-that-never-ran-has-no-state-and-no-database
  (let [dir (temp-dir)]
    (is (nil? (sut/unfinished-run dir)))
    (is (= [] (sut/runs dir)))
    (is (not (.exists (java.io.File. (if (map? dir) (:dir dir) dir) "db"))) "reading creates nothing")))

(deftest a-stage-and-its-cursor-are-committed-together
  (let [dir (temp-dir)
        eid (begin! dir)
        ok  {:group 0 :fingerprint "f0" :entering start :after-tree "t1"}]
    (sut/record-stage! dir eid ok {:g 1 :redirects {} :context {}})
    (testing "both facts are there"
      (let [run (sut/unfinished-run dir)]
        (is (= [ok] (:stages run)))
        (is (= 1 (:g (:cursor run))))))
    (testing "a transaction that fails leaves neither the stage nor the cursor move"
      (is (thrown? Exception
                   (sut/record-stage! dir eid (assoc ok :group "not a number")
                                      {:g 2 :redirects {} :context {}})))
      (let [run (sut/unfinished-run dir)]
        (is (= 1 (count (:stages run))))
        (is (= 1 (:g (:cursor run))))))))

(deftest only-the-latest-run-that-did-not-succeed-is-unfinished
  (let [dir (temp-dir)
        e1  (begin! dir)]
    (is (= "r1" (:run-id (sut/unfinished-run dir))))
    (sut/finish-run! dir e1 :step-failed)
    (is (= :step-failed (:status (sut/unfinished-run dir))) "a failed run is resumable")
    (sut/finish-run! dir e1 :success)
    (is (nil? (sut/unfinished-run dir)))
    (let [e2 (begin! dir)]
      (sut/finish-run! dir e2 :superseded)
      (is (nil? (sut/unfinished-run dir)))
      (is (= [:success :superseded] (map :status (sut/runs dir))) "history is kept"))))

(def feedback-steps [{:agent :impl}
                     {:agent :review :redirect {:agent :impl}}])

(defn- publish! [dir eid value]
  (let [interval (:interval (sut/open-interval! dir eid 1))]
    (sut/complete-interval! dir eid feedback-steps
                            {:interval interval :step 1 :step-status :redirect :verdict [value]})
    interval))

(deftest intervals-attach-pending-findings-and-acknowledge-only-on-success
  (let [dir (temp-dir) eid (begin! dir)
        source (publish! dir eid "first")
        first-input (sut/pending-findings dir eid)
        failed (sut/open-interval! dir eid 0)]
    (testing "opening saves interval input while leaving it pending"
      (is (= first-input (:findings failed)))
      (is (= :open (:interval/status (last (:intervals (sut/unfinished-run dir))))))
      (is (= first-input (sut/pending-findings dir eid))))
    (sut/complete-interval! dir eid feedback-steps
                            (assoc failed :step 0 :step-status :step-failed))
    (let [retry (sut/open-interval! dir eid 0)]
      (is (not= (:interval failed) (:interval retry)))
      (is (= first-input (:findings retry)))
      (publish! dir eid "later")
      (sut/complete-interval! dir eid feedback-steps
                              (assoc retry :step 0 :step-status :ok))
      (is (= ["later"] (mapv :value (sut/pending-findings dir eid))))
      (let [intervals (:intervals (sut/unfinished-run dir))]
        (is (= [:succeeded :failed :succeeded :succeeded] (mapv :interval/status intervals)))
        (is (= [[source 0]] (mapv :id (:interval/findings (second intervals)))))))
    (testing "checkpoint restoration restores pending facts, retaining interval history"
      (sut/restore-feedback! dir eid first-input)
      (is (= first-input (sut/pending-findings dir eid)))
      (is (= 4 (count (:intervals (sut/unfinished-run dir))))))))

;; --- Legacy state detection (R7, task 6.2) --------------------------------------
(defn- tree-hashes
  "Calculate {relative-path sha256} for every regular file under `dir`."
  [dir]
  (let [root (java.io.File. (str dir))]
    (into (sorted-map)
          (for [^java.io.File f (file-seq root) :when (.isFile f)]
            [(str (.relativize (.toPath root) (.toPath f)))
             (format "%064x" (BigInteger. 1 (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                                      (java.nio.file.Files/readAllBytes (.toPath f)))))]))))
(defn- write! [dir rel content]
  (let [f (java.io.File. (str dir) rel)]
    (.mkdirs (.getParentFile f))
    (spit f content)))
(defn- legacy-kind [f]
  (:kind (ex-data (try (f) nil (catch clojure.lang.ExceptionInfo e e)))))
(def ^:private legacy-layouts
  {"datalevin"        {"db/data.mdb" "d" "db/lock.mdb" "l"}
   "mvstore"          {"db/state.mv.db" "m"}
   "unbound unknown"  {"db/stuff" "x"}
   "bound and legacy" {"db/binding.edn" "{}" "db/data.mdb" "d"}})

(deftest legacy-db-contents-are-refused-and-left-byte-identical
  (doseq [[label files] legacy-layouts
          backend [{:storage {:backend "datahike-h2"}}
                   {:storage {:backend "datahike-postgresql"}
                    :postgresql {:host "127.0.0.1" :port 1 :database "d" :user "u" :password "s3cret-pw"}}]]
    (let [dir (str (Files/createTempDirectory "switchfield-legacy-" (make-array FileAttribute 0)))
          store (sut/configured-store backend dir)]
      (doseq [[rel c] files] (write! dir rel c))
      (let [before (tree-hashes dir)]
        (doseq [[n f] {"runs" #(sut/runs store)
                       "unfinished-run" #(sut/unfinished-run store)
                       "begin-run!" #(begin! store)
                       "acquire-epoch!" #(sut/acquire-epoch! store)}]
          (is (= :legacy-state-detected (legacy-kind f)) (str label " " n)))
        (let [e (try (sut/runs store) (catch clojure.lang.ExceptionInfo e e))]
          (is (clojure.string/includes? (ex-message e) (str dir "/db")) "names the path")
          (is (clojure.string/includes? (ex-message e) "archive"))
          (is (not (clojure.string/includes? (str (ex-message e) (pr-str (ex-data e))) "s3cret-pw"))))
        (is (= before (tree-hashes dir)) (str label ": source byte-identical, nothing added"))))))

(deftest current-layout-and-never-run-branches-are-not-legacy
  (let [dir (str (Files/createTempDirectory "switchfield-legacy-" (make-array FileAttribute 0)))]
    (is (= [] (sut/legacy-entries dir)) "no db/")
    (is (not (.exists (java.io.File. dir "db"))))
    (write! dir "db/binding.edn" "{}")
    (write! dir "db/datahike/state.mv.db" "h2")
    (is (= [] (sut/legacy-entries dir)))
    (is (nil? (sut/check-legacy! dir)))))

(deftest legacy-entries-are-listed-sorted
  (let [dir (str (Files/createTempDirectory "switchfield-legacy-" (make-array FileAttribute 0)))]
    (write! dir "db/lock.mdb" "l") (write! dir "db/data.mdb" "d")
    (is (= ["data.mdb" "lock.mdb"] (sut/legacy-entries dir)))))
