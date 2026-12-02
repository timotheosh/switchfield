(ns selfdidactic.ui.timetable-service
  "Reads and edits the timetable fragments of a project for one branch."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [selfdidactic.pipeline :as pipeline]
            [selfdidactic.timetable :as timetable]
            [selfdidactic.ui.fragments :as fragments]))

(defn- parse [frag]
  (try
    (let [d (edn/read-string (:text frag))]
      (if (map? d) (assoc frag :data d) (assoc frag :error "not a single EDN map")))
    (catch Exception e (assoc frag :error (ex-message e)))))

(defn- order [frags]
  (vec (sort-by (juxt #(if (= :repo (:dir %)) 0 1) :file) frags)))

(defn fragment-files
  "Read the fragments in precedence order: repo-wide, then the branch's."
  [root branch]
  (vec (for [[kind rel] [[:repo ".switchfield"]
                         [:branch (str ".switchfield/" (pipeline/encode-branch branch))]]
             f (sort-by #(.getName %) (.listFiles (io/file root rel)))
             :when (and (.isFile f) (.endsWith (.getName f) ".edn"))]
         {:file (str rel "/" (.getName f)) :dir kind :text (slurp f)})))

(defn- defines? [{:keys [data]} path]
  (not= ::none (get-in data path ::none)))

(defn- owners [frags]
  (reduce (fn [acc {:keys [file data]}]
            (reduce (fn [acc [k v]]
                      (reduce #(update-in %1 [[k %2] :defined-in] (fnil conj []) file)
                              acc (when (map? v) (keys v))))
                    acc data))
          {} frags))

(defn- view* [frags]
  (let [frags (map parse frags)
        merged (apply timetable/merge-timetables (keep :data frags))]
    {:merged    merged
     :problems  (vec (timetable/problems merged))
     :fragments (mapv #(select-keys % [:file :dir :text :error]) frags)
     :owners    (update-vals (owners frags) #(assoc % :winner (peek (:defined-in %))))}))

(defn view [root branch] (view* (fragment-files root branch)))

(defn- write! [root frags files]
  (doseq [f frags :when (files (:file f))]
    (io/make-parents (io/file root (:file f)))
    (spit (io/file root (:file f)) (:text f))))

(defn- apply-op-to [frags {:keys [path] :as op}]
  (let [frags (mapv parse frags)
        item (vec (take 2 path))
        file (or (:file (last (filter #(defines? % path) frags)))
                 (peek (:defined-in (get (owners frags) item)))
                 (str ".switchfield/" (name (first path)) ".edn"))
        frag (or (first (filter #(= file (:file %)) frags))
                 {:file file :dir :repo :text "{}"})
        {:keys [text unsupported]} (fragments/apply-op (:text frag) op)]
    (if unsupported
      {:error unsupported}
      {:file file :frags (order (conj (vec (remove #(= file (:file %)) frags))
                                      (assoc frag :text text)))})))

(defn apply-ops!
  "Apply ops in order to the fragment that owns each path; write only if all apply."
  [root branch ops]
  (let [frags0 (fragment-files root branch)
        r (reduce (fn [{:keys [frags files]} op]
                    (let [r (apply-op-to frags op)]
                      (if (:error r)
                        (reduced r)
                        {:frags (:frags r) :files (conj files (:file r))})))
                  {:frags frags0 :files #{}} ops)]
    (if (:error r)
      r
      (do (write! root (:frags r) (:files r))
          (view* (:frags r))))))

(defn save-text!
  "Replace one fragment's text; it must be a single EDN map."
  [root branch file text]
  (let [frags (fragment-files root branch)
        bad (:error (parse {:text text}))]
    (cond
      (not-any? #(= file (:file %)) frags) {:error (str "unknown fragment " file)}
      bad {:error bad}
      :else (let [frags (mapv #(if (= file (:file %)) (assoc % :text text) %) frags)]
              (write! root frags #{file})
              (view* frags)))))

(defn- branch-file [branch root-key]
  (str ".switchfield/" (pipeline/encode-branch branch) "/" (name root-key) ".edn"))

(defn create-override!
  "Copy the item's merged value into the branch's own fragment for its root."
  [root branch [root-key name :as item]]
  (let [frags (fragment-files root branch)
        file (branch-file branch root-key)
        frag (or (first (filter #(= file (:file %)) frags))
                 {:file file :dir :branch :text "{}"})
        {:keys [text unsupported]}
        (fragments/apply-op (:text frag)
                            {:op :assoc-in :path item
                             :value (get-in (:merged (view* frags)) item)})]
    (if unsupported
      {:error unsupported}
      (let [frags (order (conj (vec (remove #(= file (:file %)) frags)) (assoc frag :text text)))]
        (write! root frags #{file})
        (view* frags)))))

(defn remove-override!
  "Remove the item from every branch fragment that defines it."
  [root branch item]
  (let [frags (mapv parse (fragment-files root branch))
        hit? #(and (= :branch (:dir %)) (defines? % item))
        out (mapv #(if (hit? %)
                     (assoc % :text (:text (fragments/apply-op (:text %) {:op :dissoc-in :path item})))
                     %)
                  frags)]
    (write! root out (set (map :file (filter hit? frags))))
    (view* out)))
