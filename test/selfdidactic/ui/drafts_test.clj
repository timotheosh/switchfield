(ns selfdidactic.ui.drafts-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [selfdidactic.ui.drafts :as drafts]
            [selfdidactic.ui.timetable-service :as svc]))

(defn- project []
  (let [root (str (java.nio.file.Files/createTempDirectory
                   "dr" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (.mkdirs (io/file root ".switchfield"))
    (doseq [f (.listFiles (io/file "resources/timetable")) :when (.isFile f)]
      (spit (io/file root ".switchfield" (.getName f)) (slurp f)))
    root))

(defn- all-files [root] (set (map str (filter #(.isFile %) (file-seq (io/file root))))))

(deftest round-trip
  (let [root (project)
        r (drafts/write! root "feat/x" :wip {:steps []} {:steps [1]})]
    (is (string? (:saved-at r)))
    (is (.exists (io/file root ".switchfield/feat%2Fx/logs/drafts/wip.edn")))
    (is (= {:wip {:value {:steps []} :original {:steps [1]} :saved-at (:saved-at r)}}
           (drafts/read-all root "feat/x")))
    (is (= {:ok true} (drafts/discard! root "feat/x" :wip)))
    (is (= {} (drafts/read-all root "feat/x")))
    (is (= {:ok true} (drafts/discard! root "feat/x" :wip)))))

(deftest invalid-names-write-nothing
  (let [root (project) before (all-files root)]
    (doseq [n [(keyword "../x") (keyword "a b") "a/b" 42 nil]]
      (is (:error (drafts/write! root "main" n {} nil)) (pr-str n))
      (is (:error (drafts/discard! root "main" n)) (pr-str n)))
    (is (= before (all-files root)))))

(deftest refuses-when-logs-is-a-symlink-out
  (let [root (project)
        out (str (java.nio.file.Files/createTempDirectory
                  "out" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (.mkdirs (io/file root ".switchfield/main"))
    (java.nio.file.Files/createSymbolicLink
     (.toPath (io/file root ".switchfield/main/logs")) (.toPath (io/file out))
     (make-array java.nio.file.attribute.FileAttribute 0))
    (is (:error (drafts/write! root "main" :wip {} nil)))
    (is (empty? (.listFiles (io/file out))))))

(deftest corrupt-draft-is-isolated
  (let [root (project)]
    (drafts/write! root "main" :good 1 nil)
    (spit (io/file root ".switchfield/main/logs/drafts/bad.edn") "{:value")
    (spit (io/file root ".switchfield/main/logs/drafts/vec.edn") "[1 2]")
    (let [m (drafts/read-all root "main")]
      (is (= 1 (get-in m [:good :value])))
      (is (string? (get-in m [:bad :error])))
      (is (string? (get-in m [:vec :error]))))))

(deftest draft-does-not-affect-view
  (let [root (project) before (svc/view root "main")]
    (drafts/write! root "main" :wip {:agents {:zzz {}}} nil)
    (is (= before (svc/view root "main")))))
