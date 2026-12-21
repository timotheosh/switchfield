(ns selfdidactic.ui.drafts
  "Wizard drafts: <branch dir>/logs/drafts/<name>.edn. logs/ is ignored by the runner's
  snapshots and the timetable loader reads only the branch dir's own *.edn, so a draft
  is never a fragment and never an out-of-jurisdiction change."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [selfdidactic.pipeline :as pipeline]
            [selfdidactic.ui.model :as model]
            [selfdidactic.ui.timetable-service :as svc]))

(defn- drafts-rel [branch] (str ".switchfield/" (pipeline/encode-branch branch) "/logs/drafts"))

(defn- drafts-dir [root branch]
  (io/file (.getCanonicalFile (io/file root (str ".switchfield/" (pipeline/encode-branch branch)))) "logs/drafts"))

(defn- target
  "[file nil] for a valid name whose canonical parent is exactly the branch's logs/drafts,
  else [nil {:error}]."
  [root branch n]
  (let [nm (when (or (keyword? n) (string? n)) (if (keyword? n) (subs (str n) 1) n))]  ; (name :../x) would drop the "../"
    (cond
      (not (model/valid-item-name? nm)) [nil {:error (str "invalid draft name " (pr-str n))}]
      (not (svc/branch-dir-ok? root branch)) [nil {:error "branch dir outside .switchfield/"}]
      :else (let [f (io/file root (drafts-rel branch) (str nm ".edn"))]
              (if (= (drafts-dir root branch) (.getParentFile (.getCanonicalFile f)))
                [f nil]
                [nil {:error "refusing to touch a draft outside logs/drafts"}])))))

(defn read-all
  "{name-keyword {:value :original :saved-at}} or {name {:error msg}} per file.
  {} unless the canonical logs/drafts is the expected dir; files whose canonical parent
  differs (per-file symlinks) are skipped."
  [root branch]
  (let [dir (io/file root (drafts-rel branch))
        canon-dir (drafts-dir root branch)]
    (if-not (and (svc/branch-dir-ok? root branch) (.isDirectory dir)
                 (= canon-dir (.getCanonicalFile dir)))
      {}
      (into {} (for [f (sort-by #(.getName %) (.listFiles dir))
                     :when (and (.isFile f) (.endsWith (.getName f) ".edn")
                                (= canon-dir (.getParentFile (.getCanonicalFile f))))]
                 [(keyword (subs (.getName f) 0 (- (count (.getName f)) 4)))
                  (try (let [d (edn/read-string (slurp f))]
                         (if (map? d) d (throw (ex-info "not a map" {}))))
                       (catch Exception e {:error (or (ex-message e) (str e))}))])))))

(defn- ensure-gitignore!
  "Nested ignore file: keeps drafts out of git without touching the watched .switchfield/.gitignore."
  [dir]
  (try (java.nio.file.Files/writeString
        (.toPath (io/file dir ".gitignore")) "*\n"
        (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE_NEW
                                              java.nio.file.StandardOpenOption/WRITE]))
       (catch java.nio.file.FileAlreadyExistsException _ nil)))

(defn- tmp-of [f] (io/file (.getParentFile f) (str (.getName f) ".tmp")))

(defn write! [root branch n value original & [original-name]]
  (let [[f err] (target root branch n)]
    (or err
        (let [at (str (java.time.Instant/now))
              tmp (tmp-of f)
              move (fn [& opts] (java.nio.file.Files/move (.toPath tmp) (.toPath f)
                                                          (into-array java.nio.file.CopyOption opts)))]
          (io/make-parents f)
          (ensure-gitignore! (.getParentFile f))
          (try (java.nio.file.Files/deleteIfExists (.toPath tmp))
               (java.nio.file.Files/writeString
                (.toPath tmp) (pr-str (cond-> {:value value :original original :saved-at at}
                                        original-name (assoc :original-name original-name)))
                (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE_NEW
                                                      java.nio.file.StandardOpenOption/WRITE]))
               (try (move java.nio.file.StandardCopyOption/ATOMIC_MOVE
                          java.nio.file.StandardCopyOption/REPLACE_EXISTING)
                    (catch java.nio.file.AtomicMoveNotSupportedException _
                      (move java.nio.file.StandardCopyOption/REPLACE_EXISTING)))
               (finally (java.nio.file.Files/deleteIfExists (.toPath tmp))))
          {:saved-at at}))))

(defn discard! [root branch n]
  (let [[f err] (target root branch n)]
    (or err (do (io/delete-file f true) (io/delete-file (tmp-of f) true) {:ok true}))))
