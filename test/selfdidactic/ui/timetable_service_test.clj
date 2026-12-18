(ns selfdidactic.ui.timetable-service-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.ui.timetable-service :as svc]))

(defn- project
  "A temp project whose repo-wide .switchfield/ holds the example fragments."
  []
  (let [root (str (java.nio.file.Files/createTempDirectory
                   "tt" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (.mkdirs (io/file root ".switchfield"))
    (doseq [f (.listFiles (io/file "resources/timetable"))
            :when (and (.isFile f) (str/starts-with? (.getName f) "example-"))]
      (spit (io/file root ".switchfield" (.getName f)) (slurp f)))
    root))

(def reviewer [:agents :reviewer])

(deftest view-lists-fragments-and-owners
  (let [v (svc/view (project) "main")]
    (is (empty? (:problems v)))
    (is (= [".switchfield/example-agents.edn" ".switchfield/example-harnesses.edn"
            ".switchfield/example-pipeline.edn" ".switchfield/example-prompts.edn"]
           (map :file (:fragments v))))
    (is (= {:winner ".switchfield/example-agents.edn"
            :defined-in [".switchfield/example-agents.edn"]}
           (get-in v [:owners reviewer])))))

(deftest override-round-trip
  (let [root (project)
        v (svc/create-override! root "feat/x" reviewer)]
    (is (= ".switchfield/feat%2Fx/agents.edn"
           (get-in v [:owners reviewer :winner])))
    (is (= 2 (count (get-in v [:owners reviewer :defined-in]))))
    (is (= (get-in v [:merged :agents :reviewer])
           (get-in (edn/read-string (slurp (io/file root ".switchfield/feat%2Fx/agents.edn")))
                   reviewer)))
    (let [v2 (svc/remove-override! root "feat/x" reviewer)]
      (is (= ".switchfield/example-agents.edn" (get-in v2 [:owners reviewer :winner])))
      (is (= (get-in v [:merged :agents :reviewer])
             (get-in v2 [:merged :agents :reviewer]))))))

(deftest apply-ops-writes-even-when-invalid
  (let [root (project)
        v (svc/apply-ops! root "main"
                          [{:op :assoc-in :path [:agents :reviewer :writes] :value "x"}])]
    (is (seq (:problems v)))
    (is (= "x" (get-in (edn/read-string (slurp (io/file root ".switchfield/example-agents.edn")))
                         [:agents :reviewer :writes])))))

(deftest apply-ops-prefers-branch-fragment-and-creates-new-files
  (let [root (project)]
    (svc/create-override! root "feat/x" reviewer)
    (let [v (svc/apply-ops! root "feat/x"
                            [{:op :assoc-in :path [:agents :reviewer :model] :value "m"}
                             {:op :assoc-in :path [:skills :s1] :value {}}])]
      (is (= "m" (get-in v [:merged :agents :reviewer :model])))
      (is (not= "m" (get-in (edn/read-string (slurp (io/file root ".switchfield/example-agents.edn")))
                            [:agents :reviewer :model])))
      (is (.exists (io/file root ".switchfield/skills.edn"))))))

(deftest apply-ops-into-a-branch-replaced-vector-writes-the-branch
  (let [root (project)
        repo (io/file root ".switchfield/p.edn")
        bfile (io/file root ".switchfield/feat%2Fx/p.edn")]
    (spit repo (pr-str {:pipelines {:dev {:steps [{:agent :a} {:agent :b :redirect {:agent :a}}]}}}))
    (.mkdirs (.getParentFile bfile))
    (spit bfile (pr-str {:pipelines {:dev {:steps [{:agent :a} {:agent :c}]}}}))
    (let [before (slurp repo)
          v (svc/apply-ops! root "feat/x"
                            [{:op :assoc-in :path [:pipelines :dev :steps 1 :redirect] :value {:agent :a}}])]
      (is (= before (slurp repo)))
      (is (= {:agent :c :redirect {:agent :a}}
             (get-in (edn/read-string (slurp bfile)) [:pipelines :dev :steps 1])))
      (is (= {:agent :a} (get-in v [:merged :pipelines :dev :steps 1 :redirect]))))))

(deftest apply-ops-unsupported-writes-nothing
  (let [root (project)
        f (io/file root ".switchfield/example-agents.edn")
        before (slurp f)
        r (svc/apply-ops! root "main"
                          [{:op :assoc-in :path [:agents :reviewer :model] :value "m"}
                           {:op :move :path [:agents :reviewer :model] :from 0 :to 1}])]
    (is (:error r))
    (is (= before (slurp f)))))

(deftest save-text-rejects-non-map
  (let [root (project)
        f (io/file root ".switchfield/example-prompts.edn")
        before (slurp f)]
    (is (:error (svc/save-text! root "main" ".switchfield/example-prompts.edn" "[1 2]")))
    (is (= before (slurp f)))
    (is (:merged (svc/save-text! root "main" ".switchfield/example-prompts.edn" "{:prompts {}}")))
    (is (= "{:prompts {}}" (slurp f)))))

(deftest unreadable-fragment-is-reported-and-skipped
  (let [root (project)]
    (spit (io/file root ".switchfield/zzz.edn") "{:agents")
    (let [v (svc/view root "main")]
      (is (:error (last (:fragments v))))
      (is (empty? (:problems v))))))

(def evil (keyword "../../x"))

(defn- outside? [root] (.exists (io/file root ".." "x.edn")))

(deftest writes-stay-under-switchfield
  (let [root (project)]
    (is (:error (svc/apply-ops! root "main" [{:op :assoc-in :path [evil :a] :value 1}])))
    (is (:error (svc/create-override! root "main" [evil :a])))
    (is (not (outside? root)))
    (is (not (.exists (io/file root ".switchfield/../../x.edn"))))))

(deftest save-text-rejects-trailing-garbage
  (let [root (project)]
    (is (:error (svc/save-text! root "main" ".switchfield/example-prompts.edn" "{} [1")))))

(deftest override-edge-cases
  (let [root (project)]
    (is (:error (svc/create-override! root "feat/x" [:agents :nobody])))
    (is (not (.exists (io/file root ".switchfield/feat%2Fx/agents.edn"))))))

(deftest pipeline-problems-per-step
  (let [root (project)
        v (svc/apply-ops!
           root "main"
           [{:op :assoc-in :path [:agents :test-writer :writes] :value ["src/"]}
            {:op :assoc-in :path [:pipelines :p2]
             :value {:steps [{:agent :test-writer :prompt :test-writer :concurrent true}
                             {:agent :reviewer :prompt :correctness-review
                              :verdict :findings :redirect {:agent :ghost}}]}}])
        ps (:pipeline-problems v)]
    (is (some #(and (= :concurrent-writes (:problem %)) (= :p2 (:pipeline %)) (= 0 (:step %))) ps))
    (is (some #(and (= :unknown-redirect-agent (:problem %)) (= :p2 (:pipeline %)) (= 1 (:step %))) ps))
    (is (empty? (:pipeline-problems (svc/view (project) "main"))))))

(deftest preview-ops-writes-nothing
  (let [root (project)
        snap #(into {} (for [f (file-seq (io/file root)) :when (.isFile f)] [(str f) (slurp f)]))
        before (snap)
        r (svc/preview-ops root "main"
                           [{:op :assoc-in :path [:agents :reviewer :writes] :value "x"}
                            {:op :assoc-in :path [:skills :s1] :value {}}])]
    (is (= [".switchfield/example-agents.edn" ".switchfield/skills.edn"] (:files r)))
    (is (= "x" (get-in r [:view :merged :agents :reviewer :writes])))
    (is (seq (get-in r [:view :problems])))
    (is (= before (snap)))))

(deftest builtin-harnesses-are-defaults-and-read-only
  (let [root (project) v (svc/view root "main")]
    (is (= [:hermes :kiro :opencode] (:builtin v)))
    (is (every? #(get-in v [:merged :harnesses %]) [:hermes :kiro :opencode]))
    (doseq [op [{:op :assoc-in :path [:harnesses :kiro :command] :value "x"}
                {:op :dissoc-in :path [:harnesses :hermes]}]]
      (is (re-find #"read-only" (:error (svc/apply-ops! root "main" [op])))))
    (is (re-find #"read-only" (:error (svc/create-override! root "main" [:harnesses :kiro]))))
    (is (nil? (:error (svc/apply-ops! root "main" [{:op :assoc-in :path [:harnesses :mine] :value {:command "m"}}]))))))
