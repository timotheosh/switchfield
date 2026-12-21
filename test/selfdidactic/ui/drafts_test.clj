(ns selfdidactic.ui.drafts-test
  (:require [clojure.java.io :as io]
            [clojure.java.shell]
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

(deftest renamed-draft-retains-the-original-pipeline-identity
  (let [root (project)
        value {:steps [{:agent :implementer}]}
        original [{:agent :test-writer}]]
    (drafts/write! root "main" :renamed value original :development)
    (is (= {:value value :original original :original-name :development}
           (dissoc (get (drafts/read-all root "main") :renamed) :saved-at)))
    (is (contains? (get-in (svc/view root "main") [:merged :pipelines]) :development))
    (drafts/discard! root "main" :renamed)
    (is (contains? (get-in (svc/view root "main") [:merged :pipelines]) :development))))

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

(def ^:private no-attrs (make-array java.nio.file.attribute.FileAttribute 0))
(defn- tmpdir [] (str (java.nio.file.Files/createTempDirectory "t" no-attrs)))
(defn- link! [from to] (java.nio.file.Files/createSymbolicLink (.toPath (io/file from)) (.toPath (io/file to)) no-attrs))

(deftest atomic-write
  (let [root (project) d (io/file root ".switchfield/main/logs/drafts")]
    (drafts/write! root "main" :a 1 nil)
    (drafts/write! root "main" :a 2 nil)
    (is (= 2 (get-in (drafts/read-all root "main") [:a :value])))
    (is (not-any? #(.endsWith (.getName %) ".tmp") (.listFiles d)))
    (spit (io/file d "x.edn.tmp") "{:value 9}")
    (is (= [:a] (keys (drafts/read-all root "main"))))
    (drafts/discard! root "main" :x)
    (is (not (.exists (io/file d "x.edn.tmp"))))))

(deftest drafts-are-git-ignored
  (let [root (project)
        git (fn [& a] (:out (apply clojure.java.shell/sh "git" "-C" root a)))]
    (git "init" "-q")
    (git "config" "user.email" "t@t") (git "config" "user.name" "t")
    (spit (io/file root "f") "x") (git "add" "f") (git "commit" "-qm" "i" "--no-gpg-sign")
    (io/delete-file (io/file root ".switchfield/.gitignore") true)
    (drafts/write! root "main" :wip 1 nil)
    (is (= "*\n" (slurp (io/file root ".switchfield/main/logs/drafts/.gitignore"))))
    (is (not (re-find #"drafts" (git "status" "--porcelain" "--untracked-files=all"))))))

(deftest read-all-is-confined
  (let [root (project) out (tmpdir)]
    (spit (io/file out "x.edn") "{:value 1}")
    (.mkdirs (io/file root ".switchfield/main"))
    (link! (io/file root ".switchfield/main/logs") out)
    (is (= {} (drafts/read-all root "main"))))
  (let [root (project) out (tmpdir)]
    (spit (io/file out "x.edn") "{:value 1}")
    (.mkdirs (io/file root ".switchfield/main/logs"))
    (link! (io/file root ".switchfield/main/logs/drafts") out)
    (is (= {} (drafts/read-all root "main"))))
  (let [root (project) out (tmpdir)]
    (drafts/write! root "main" :real 1 nil)
    (spit (io/file out "o.edn") "{:value 1}")
    (link! (io/file root ".switchfield/main/logs/drafts/evil.edn") (io/file out "o.edn"))
    (is (= [:real] (keys (drafts/read-all root "main"))))))
