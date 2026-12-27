(ns selfdidactic.ui.timetable-service
  "Reads and edits the timetable fragments of a project for one branch."
  (:require [selfdidactic.harness :as harness]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [selfdidactic.pipeline :as pipeline]
            [selfdidactic.runner :as runner]
            [selfdidactic.timetable :as timetable]
            [selfdidactic.ui.fragments :as fragments]
            [selfdidactic.ui.model :as model]))

(defn- read-one-map
  "Read text that must hold exactly one EDN form, a map."
  [text]
  (with-open [r (java.io.PushbackReader. (java.io.StringReader. text))]
    (let [d (edn/read {:eof ::eof} r)]
      (if (and (map? d) (= ::eof (edn/read {:eof ::eof} r)))
        d
        (throw (ex-info "not a single EDN map" {}))))))

(defn- parse [frag]
  (try
    (assoc frag :data (read-one-map (:text frag)))
    (catch Exception e (assoc frag :error (ex-message e)))))

(defn- canon [root rel] (.getCanonicalFile (io/file root rel)))

(defn branch-dir-ok?
  "True when the branch's dir is a strict child of <root>/.switchfield/."
  [root branch]
  (= (canon root ".switchfield")
     (.getParentFile (canon root (str ".switchfield/" (pipeline/encode-branch branch))))))

(defn- order [frags]
  (vec (sort-by (juxt #(if (= :repo (:dir %)) 0 1) :file) frags)))

(defn fragment-files
  "Read the fragments in precedence order: repo-wide, then the branch's."
  [root branch]
  (vec (for [[kind rel] [[:repo ".switchfield"]
                         [:branch (str ".switchfield/" (pipeline/encode-branch branch))]]
             :when (or (= :repo kind) (branch-dir-ok? root branch))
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

(defn- dirs-of
  "The directories prompt and skill paths are relative to, lowest first."
  [root branch]
  (cond-> [(str (io/file root ".switchfield"))]
    (branch-dir-ok? root branch)
    (conj (str (io/file root ".switchfield" (pipeline/encode-branch branch))))))

(defn- view* [root branch frags]
  (let [frags (map parse frags)
        merged (apply timetable/merge-timetables timetable/builtin (keep :data frags))]
    {:merged    merged
     :found     (into {} (for [[k h] (:harnesses merged)]
                           [k (harness/command-found? root (str (:command h)))]))
     :builtin   (vec (sort timetable/builtin-harnesses))
     :problems  (into (vec (timetable/problems merged))
                      (for [{:keys [file error]} frags :when error]
                        {:problem :unreadable-fragment :file file :message error}))
     :fragments (mapv #(select-keys % [:file :dir :text :error]) frags)
     :pipeline-problems
     (vec (for [[pname {:keys [steps]}] (:pipelines merged)
                p (try (doall (concat (mapcat #(pipeline/reference-problems merged {} %1 %2) (range) steps)
                                      (let [facts (runner/readiness-facts
                                                   root (dirs-of root branch) merged pname)]
                                        (mapcat #(pipeline/readiness-problems merged facts %1 %2) (range) steps))
                                      (mapcat #(pipeline/redirect-problems steps %1 %2) (range) steps)
                                      (mapcat #(pipeline/concurrent-problems merged %1 %2) (range) steps)
                                      (pipeline/agent-problems merged steps)))
                       ;; spec-invalid shapes can crash these checks; :problems already reports them
                       (catch Exception _ nil))]
            (assoc p :pipeline pname)))
     :owners    (update-vals (owners frags) #(assoc % :winner (peek (:defined-in %))))}))

(defn view [root branch] (view* root branch (fragment-files root branch)))

(defn- write!
  "Write the named fragments; nil on success, or {:error} with nothing written
  when a target is not directly inside <root>/.switchfield/ (or the branch's dir)."
  [root branch frags files]
  (let [fs (filter #(files (:file %)) frags)
        ok? (fn [{:keys [file dir]}]
              (and (or (= :repo dir) (branch-dir-ok? root branch))
                   (= (canon root (if (= :repo dir)
                                    ".switchfield"
                                    (str ".switchfield/" (pipeline/encode-branch branch))))
                      (.getParentFile (canon root file)))))]
    (if-let [bad (first (remove ok? fs))]
      {:error (str "refusing to write outside .switchfield/: " (:file bad))}
      (doseq [f fs]
        (io/make-parents (io/file root (:file f)))
        (spit (io/file root (:file f)) (:text f))))))

(defn- apply-op-to
  "The op goes to the last fragment defining its path. A merged vector (or
  scalar) is replaced whole by one fragment, so a path into one is cut there
  first: the fragment that wins that value gets the edit."
  [frags {:keys [path] :as op}]
  (let [frags (mapv parse frags)
        merged (apply timetable/merge-timetables (keep :data frags))
        cut (first (for [n (range 1 (inc (count path)))
                         :let [p (subvec (vec path) 0 n)]
                         :when (not (map? (get-in merged p)))]
                     p))
        last-defining (fn [p] (:file (last (filter #(defines? % p) frags))))
        item (vec (take 2 path))
        file (or (some-> cut last-defining)
                 (last-defining path)
                 (peek (:defined-in (get (owners frags) item)))
                 (str ".switchfield/" (name (first path)) ".edn"))
        frag (or (first (filter #(= file (:file %)) frags))
                 {:file file :dir :repo :text "{}"})
        {:keys [text unsupported]} (fragments/apply-op (:text frag) op)]
    (if unsupported
      {:error unsupported}
      {:file file :frags (order (conj (vec (remove #(= file (:file %)) frags))
                                      (assoc frag :text text)))})))

(defn- run-ops
  "Fold ops over the fragments: {:frags :files} or {:error}. Ops on a built-in
  harness are refused, except on its :command, which points it at an installed tool."
  [root branch ops]
  (if-let [op (first (filter #(and (= :harnesses (first (:path %)))
                                   (timetable/builtin-harnesses (second (:path %)))
                                   (not= [:command] (drop 2 (:path %))))
                             ops))]
    {:error (str "built-in harness " (name (second (:path op))) " is read-only")}
    (reduce (fn [{:keys [frags files]} op]
            (let [r (apply-op-to frags op)]
              (if (:error r)
                (reduced r)
                {:frags (:frags r) :files (conj files (:file r))})))
          {:frags (fragment-files root branch) :files #{}} ops)))

(defn- in-use-message [root nm refs]
  (str (name nm) " is in use by " (if (= :agents root) "pipelines" "agents")
       ": " (clojure.string/join ", " (map name refs))))

(defn- removed-skill-error
  "A message when a skill defined before is gone after and an agent still
  uses it, else nil."
  [before after]
  (first (for [nm (when (map? (:skills before)) (keys (:skills before)))
               :when (not (contains? (:skills after) nm))
               :let [refs (model/used-by after :skills nm)]
               :when (seq refs)]
           (in-use-message :skills nm refs))))

(defn- in-use-error
  "A message when an op deletes a whole agent, prompt, skill or harness that a
  defined pipeline or agent still refers to, else nil."
  [merged ops]
  (first (for [{:keys [op path]} ops
               :when (and (= :dissoc-in op) (= 2 (count path)))
               :let [[root nm] path
                     refs (model/used-by merged root nm)]
               :when (seq refs)]
           (in-use-message root nm refs))))

(defn apply-ops!
  "Apply ops in order to the fragment that owns each path; write only if all apply."
  [root branch ops]
  (let [r (or (some->> (in-use-error (:merged (view root branch)) ops) (hash-map :error))
              (run-ops root branch ops))]
    (if (:error r)
      r
      (or (write! root branch (:frags r) (:files r))
          (view* root branch (:frags r))))))

(defn preview-ops
  "What apply-ops! would produce, without writing: {:view :files [rel ...]} or {:error}."
  [root branch ops]
  (let [r (run-ops root branch ops)]
    (if (:error r)
      r
      (let [v (view* root branch (:frags r))
            merged (:merged v)
            dirs (dirs-of root branch)
            prompt-problems
            (mapcat (fn [pname]
                      (try
                        (for [[prompt {:keys [error]}] (runner/read-prompts dirs merged pname)
                              :when error]
                          {:problem :unreadable-prompt :pipeline pname :prompt prompt :message error})
                        (catch Exception e
                          [{:problem :unreadable-prompt :pipeline pname :message (ex-message e)}])))
                    (keys (:pipelines merged)))]
        {:view (update v :pipeline-problems into prompt-problems)
         :files (vec (sort (:files r)))}))))

(defn save-text!
  "Replace one fragment's text; it must be a single EDN map."
  [root branch file text]
  (let [frags (fragment-files root branch)
        bad (:error (parse {:text text}))]
    (cond
      (not-any? #(= file (:file %)) frags) {:error (str "unknown fragment " file)}
      bad {:error bad}
      :else (let [before (:merged (view* root branch frags))
                  frags (mapv #(if (= file (:file %)) (assoc % :text text) %) frags)
                  after (view* root branch frags)]
              (or (some->> (removed-skill-error before (:merged after)) (hash-map :error))
                  (write! root branch frags #{file})
                  after)))))

(defn- branch-file [branch root-key]
  (str ".switchfield/" (pipeline/encode-branch branch) "/" (name root-key) ".edn"))

(defn create-override!
  "Copy the item's merged value into the branch's own fragment for its root."
  [root branch [root-key name :as item]]
  (let [frags (fragment-files root branch)
        file (branch-file branch root-key)
        frag (or (first (filter #(= file (:file %)) frags))
                 {:file file :dir :branch :text "{}"})
        value (get-in (:merged (view* root branch frags)) item)
        {:keys [text unsupported]}
        (when (some? value)
          (fragments/apply-op (:text frag) {:op :assoc-in :path item :value value}))]
    (cond
      (and (= :harnesses root-key) (timetable/builtin-harnesses name))
      {:error (str "built-in harness " (clojure.core/name name) " is read-only")}
      (nil? value) {:error (str "no such item " item)}
      unsupported {:error unsupported}
      :else (let [frags (order (conj (vec (remove #(= file (:file %)) frags))
                                     (assoc frag :text text)))]
              (or (write! root branch frags #{file})
                  (view* root branch frags))))))

(defn remove-override!
  "Remove the item from every branch fragment that defines it."
  [root branch item]
  (let [frags (mapv parse (fragment-files root branch))
        hit? #(and (= :branch (:dir %)) (defines? % item))
        res (into {} (for [f frags :when (hit? f)]
                       [(:file f) (fragments/apply-op (:text f) {:op :dissoc-in :path item})]))]
    (if-let [u (some :unsupported (vals res))]
      {:error u}
      (let [out (mapv #(if-let [r (res (:file %))] (assoc % :text (:text r)) %) frags)]
        (or (write! root branch out (set (keys res)))
            (view* root branch out))))))
