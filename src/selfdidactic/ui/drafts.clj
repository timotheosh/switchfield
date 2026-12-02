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

(defn- target
  "[file nil] for a valid name whose canonical parent is exactly the branch's logs/drafts,
  else [nil {:error}]."
  [root branch n]
  (let [nm (when (or (keyword? n) (string? n)) (if (keyword? n) (subs (str n) 1) n))]  ; (name :../x) would drop the "../"
    (cond
      (not (model/valid-item-name? nm)) [nil {:error (str "invalid draft name " (pr-str n))}]
      (not (svc/branch-dir-ok? root branch)) [nil {:error "branch dir outside .switchfield/"}]
      :else (let [f (io/file root (drafts-rel branch) (str nm ".edn"))]
              (if (= (io/file (.getCanonicalFile (io/file root (str ".switchfield/" (pipeline/encode-branch branch)))) "logs/drafts")
                     (.getParentFile (.getCanonicalFile f)))
                [f nil]
                [nil {:error "refusing to touch a draft outside logs/drafts"}])))))

(defn read-all
  "{name-keyword {:value :original :saved-at}} or {name {:error msg}} per file."
  [root branch]
  (into {} (for [f (sort-by #(.getName %) (.listFiles (io/file root (drafts-rel branch))))
                 :when (and (.isFile f) (.endsWith (.getName f) ".edn"))]
             [(keyword (subs (.getName f) 0 (- (count (.getName f)) 4)))
              (try (let [d (edn/read-string (slurp f))]
                     (if (map? d) d (throw (ex-info "not a map" {}))))
                   (catch Exception e {:error (or (ex-message e) (str e))}))])))

(defn write! [root branch n value original]
  (let [[f err] (target root branch n)]
    (or err
        (let [at (str (java.time.Instant/now))]
          (io/make-parents f)
          (spit f (pr-str {:value value :original original :saved-at at}))
          {:saved-at at}))))

(defn discard! [root branch n]
  (let [[f err] (target root branch n)]
    (or err (do (io/delete-file f true) {:ok true}))))
