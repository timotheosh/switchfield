(ns selfdidactic.timetable
  "A set of timetable EDN files is one logical timetable. File names and
  boundaries carry no meaning: fragments are deep-merged in sorted-name
  order and only the merged result is validated."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.spec.alpha :as s]
            [selfdidactic.timetable.agents :as agents]
            [selfdidactic.timetable.harnesses :as harnesses]
            [selfdidactic.timetable.pipelines :as pipelines]
            [selfdidactic.timetable.prompts :as prompts]
            [selfdidactic.timetable.skills :as skills]))

(def root-specs
  "The closed vocabulary of root keys, and the spec for each."
  {:agents    ::agents/agents
   :harnesses ::harnesses/harnesses
   :pipelines ::pipelines/pipelines
   :prompts   ::prompts/prompts
   :skills    ::skills/skills})

(def required-roots
  "Only :pipelines is required: agents, harnesses and prompts matter to agent
  steps, whose references are checked per pipeline (:unknown-agent and so on),
  so a pipeline of command steps needs none of them."
  #{:pipelines})

(def builtin
  "Default harnesses, one per plugin. They are the base every timetable merges
  onto and are read-only in the UI; define another harness for other options."
  {:harnesses
   {:hermes   {:command "hermes"   :model {:parameter "--model"} :skill {:parameter "--skills" :plural true}}
    :opencode {:command "opencode" :model {:parameter "-m"} :extra-params ["--auto"]}
    :kiro     {:command "kiro-cli" :model {:parameter "--model"}
               :extra-params ["--trust-tools=fs_read,fs_write"]}
    ;; Reads and edits are approved; other tool calls are denied, not asked.
    :claude   {:command "claude"   :model {:parameter "--model"}
               :extra-params ["--permission-mode" "acceptEdits"]}
    ;; codex exec never asks; the sandbox keeps writes inside the work dir.
    :codex    {:command "codex"    :model {:parameter "-m"}
               :extra-params ["--sandbox" "workspace-write"]}
    ;; crush run approves everything; -y still refuses dangerous commands.
    :crush    {:command "crush"    :model {:parameter "-m"}
               :extra-params ["-y"]}}})

(def builtin-harnesses (set (keys (:harnesses builtin))))

(defn deep-merge
  "Calculate the merge of two values. Maps merge recursively; otherwise the
  later value wins (vectors are replaced, never concatenated; nil replaces)."
  [a b]
  (if (and (map? a) (map? b))
    (merge-with deep-merge a b)
    b))

(defn merge-timetables
  "Calculate one timetable from fragments; later fragments take precedence."
  [& fragments]
  (reduce deep-merge {} fragments))

(defn- spec-problems [root value]
  (for [p (::s/problems (s/explain-data (root-specs root) value))]
    {:problem :invalid
     :root    root
     :path    (:path p)
     :pred    (:pred p)
     :val     (:val p)}))

(defn problems
  "Calculate the validation problems of a merged timetable; empty when valid."
  [timetable]
  (concat
   (for [k (keys timetable) :when (not (contains? root-specs k))]
     {:problem :unknown-root-key :root k})
   (for [k (sort required-roots) :when (not (contains? timetable k))]
     {:problem :missing-root :root k})
   (for [[k v] timetable :when (contains? root-specs k)
         p (spec-problems k v)]
     p)))

(defn valid? [timetable]
  (empty? (problems timetable)))

(defn validate
  "Return the timetable, or throw ex-info whose data lists the :problems."
  [timetable]
  (let [ps (vec (problems timetable))]
    (if (empty? ps)
      timetable
      (throw (ex-info (str "Invalid timetable: " (count ps) " problem(s)")
                      {:problems ps})))))

(defn load-fragment
  "Read one EDN file: any subset of a timetable, not validated on its own."
  [path]
  (edn/read-string (slurp path)))

(defn- edn-files [dir]
  (->> (.listFiles (io/file dir))
       (filter #(and (.isFile %) (.endsWith (.getName %) ".edn")))
       (sort-by #(.getName %))))

(defn load-dirs
  "Load every *.edn in each dir (sorted by name within a dir; a missing dir
  holds none), merge with later dirs taking precedence, and validate."
  [dirs]
  (->> dirs
       (mapcat edn-files)
       (map load-fragment)
       (apply merge-timetables builtin)
       validate))

(defn load-dir
  "Load every *.edn in dir (sorted by name), merge, and validate."
  [dir]
  (load-dirs [dir]))
