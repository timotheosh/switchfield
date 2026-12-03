(ns selfdidactic.ui.item-files
  "Reads and writes the Markdown file behind a timetable prompt (its :path) or
  skill (<:path>/SKILL.md), confined to the timetable directories (repo-wide
  .switchfield/, then the branch's)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [selfdidactic.pipeline :as pipeline]
            [selfdidactic.ui.timetable-service :as svc]))

(def ^:private reserved #{"worktrees" "db" "logs"})

(defn- target
  "{:file File :rel \"prompts/x.md\"} or {:error}. kind is :prompts or :skills.
  Like the runner: the last timetable dir holding the file wins; a missing file
  goes beside the item's winning fragment."
  [root branch kind nm]
  (let [{:keys [merged owners]} (svc/view root branch)
        item   (get-in merged [kind nm :path])
        path   (when (string? item) (cond-> item (= :skills kind) (str "/SKILL.md")))
        dirs   (cond-> [".switchfield"]
                 (svc/branch-dir-ok? root branch)
                 (conj (str ".switchfield/" (pipeline/encode-branch branch))))
        canon  #(.getCanonicalFile (io/file root %))
        inside (fn [d] (let [base (canon d) f (.getCanonicalFile (io/file base path))]
                         (when (str/starts-with? (.getPath f) (str (.getPath base) java.io.File/separator))
                           {:file f :base base :rel path})))
        winner (:winner (get owners [kind nm]))
        home   (if (and winner (str/starts-with? winner (str (last dirs) "/"))) (last dirs) (first dirs))]
    (cond
      (not (string? path)) {:error (str "no such " (name kind) " item " nm)}
      (or (reserved (first (str/split path #"/"))) (str/ends-with? path ".edn"))
      {:error (str "refusing prompt path " path)}
      :else
      (or (some->> dirs reverse (keep inside) (filter #(.isFile ^java.io.File (:file %))) first)
          (inside home)
          {:error (str "prompt path escapes .switchfield/: " path)}))))

(defn read-file
  "{:path rel :text s :exists? bool} or {:error}."
  [root branch kind nm]
  (let [{:keys [^java.io.File file rel error]} (target root branch kind nm)]
    (cond error {:error error}
          (.isFile file) {:path rel :text (slurp file) :exists? true}
          :else {:path rel :text "" :exists? false})))

(defn write-file!
  "Write text to the item's file; {:path rel :text text :exists? true} or {:error}."
  [root branch kind nm text]
  (let [{:keys [^java.io.File file rel error]} (target root branch kind nm)]
    (if error
      {:error error}
      (do (io/make-parents file) (spit file text) {:path rel :text text :exists? true}))))
