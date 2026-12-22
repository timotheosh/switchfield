(ns selfdidactic.ui.projects
  "Desktop project filesystem and preference actions. No runner policy lives here."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [selfdidactic.git :as git]
            [selfdidactic.ui.desktop-model :as model])
  (:import [java.util.prefs Preferences]))

(defn preferences []
  (.node (Preferences/userRoot) "selfdidactic/switchfield/desktop"))

(defn inspect-project [path]
  (try
    (when-not (.isDirectory (io/file path))
      (throw (ex-info "The folder does not exist or is not accessible." {})))
    (let [root (.getCanonicalPath (io/file (git/toplevel path)))]
      {:root root :managed? (.isDirectory (io/file root ".switchfield"))})
    (catch Exception error
      {:path path :error (ex-message error)
       :not-git? (str/includes? (str/lower-case (or (ex-message error) "")) "not a git repository")})))

(defn read-recents [^Preferences preferences]
  (let [node (.node preferences "recent-projects")]
    (model/recent-projects
     (for [key (sort-by #(Long/parseLong %) (filter #(re-matches #"\d+" %) (.keys node)))]
       (.get node key "")))))

(defn remember-project! [^Preferences preferences root]
  (let [paths (model/opened-project (read-recents preferences) root)
        node (.node preferences "recent-projects")]
    (.clear node)
    (doseq [[i path] (map-indexed vector paths)] (.put node (str i) path))
    (.flush node)
    paths))

(defn startup-selection [cwd paths]
  (let [current (inspect-project cwd)]
    ;; Do not inspect the last project when the current project wins.
    (model/startup-project current
                          (when-not (and (:root current) (:managed? current))
                            (when-let [last-path (first paths)]
                              (inspect-project last-path))))))
