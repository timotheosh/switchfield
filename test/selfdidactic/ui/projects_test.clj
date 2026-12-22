(ns selfdidactic.ui.projects-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.git :as git]
            [selfdidactic.harness :as harness]
            [selfdidactic.ui.desktop-model :as model]
            [selfdidactic.ui.projects :as projects])
  (:import [java.util UUID]
           [java.util.prefs Preferences]))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory
        "switchfield-projects-" (make-array java.nio.file.attribute.FileAttribute 0))))

(deftest project-choice-and-recency-rules
  (is (= {:root "/current"}
         (model/startup-project {:root "/current" :managed? true} {:root "/last"})))
  (is (= {:root "/last"}
         (model/startup-project {:root "/current" :managed? false} {:root "/last"})))
  (is (= {} (model/startup-project {:error "outside Git"} nil)))
  (is (re-find #"/missing" (:explanation (model/startup-project nil {:path "/missing" :error "gone"}))))
  (is (= ["/b" "/a"] (model/opened-project ["/a" "/b" "/a" nil ""] "/b"))))

(deftest project-inspection-and-confirmed-initialization
  (let [root (temp-dir)
        sub (io/file root "sub")]
    (.mkdir sub)
    (is (:not-git? (projects/inspect-project root)))
    (is (not (.exists (io/file root ".git"))) "inspection never initializes a repository")
    (git/initialize! root)
    (let [project (projects/inspect-project (str sub))]
      (is (= (.getCanonicalPath (io/file root)) (:root project)))
      (is (false? (:managed? project))))
    (.mkdir (io/file root ".switchfield"))
    (is (:managed? (projects/inspect-project root)))
    (is (:error (projects/inspect-project (str root "/missing"))))))

(deftest current-project-short-circuits-last-project-validation
  (let [root (temp-dir)]
    (with-redefs [git/toplevel (fn [path]
                                (is (= root path) "must not inspect the last project")
                                root)]
      (.mkdir (io/file root ".switchfield"))
      (is (= {:root root} (projects/startup-selection root ["/unavailable"]))))))

(deftest last-project-does-not-require-switchfield
  (let [cwd (temp-dir) last (temp-dir)]
    (git/initialize! last)
    (is (= {:root last} (projects/startup-selection cwd [last])))
    (let [choice (projects/startup-selection cwd [(str last "/missing") last])]
      (is (:explanation choice))
      (is (nil? (:root choice)) "do not silently try older projects"))))

(deftest recent-preferences-round-trip
  (let [preferences (.node (Preferences/userRoot) (str "switchfield-tests/" (UUID/randomUUID)))]
    (try
      (is (= [] (projects/read-recents preferences)))
      (projects/remember-project! preferences "/a")
      (projects/remember-project! preferences "/b")
      (is (= ["/b" "/a"] (projects/read-recents preferences)))
      (projects/remember-project! preferences "/a")
      (is (= ["/a" "/b"] (projects/read-recents preferences)))
      (finally (.removeNode preferences)))))

(deftest git-dependency-preflight
  (doseq [[result expected] [[{:process :ok} nil]
                             [{:process :harness-error :err "no such file"} #"PATH"]
                             [{:process :timeout :err "timed out"} #"timed out"]]]
    (with-redefs [harness/start (fn [args _ options]
                                 (is (= ["git" "--version"] args))
                                 (is (pos? (:timeout-ms options)))
                                 result)]
      (let [problem (git/startup-problem)]
        (if expected (is (re-find expected problem)) (is (nil? problem)))))))
