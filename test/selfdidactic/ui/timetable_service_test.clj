(ns selfdidactic.ui.timetable-service-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [selfdidactic.harness :as harness]
            [selfdidactic.ui.model :as model]
            [selfdidactic.ui.timetable-service :as svc]))

(def ^:private real-command-found? harness/command-found?)

(use-fixtures :each
  ;; The example harnesses name real agent CLIs, which CI does not install.
  (fn [t] (with-redefs [harness/command-found? (constantly true)] (t))))

(defn- project
  "A temp project whose repo-wide .switchfield/ holds the example fragments."
  []
  (let [root (str (java.nio.file.Files/createTempDirectory
                   "tt" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (.mkdirs (io/file root ".switchfield"))
    (doseq [f (.listFiles (io/file "resources/timetable"))
            :when (and (.isFile f) (str/starts-with? (.getName f) "example-"))]
      (spit (io/file root ".switchfield" (.getName f)) (slurp f)))
    (doseq [[_ {:keys [path]}] (:prompts (edn/read-string (slurp "resources/timetable/example-prompts.edn")))]
      (let [f (io/file root ".switchfield" path)]
        (io/make-parents f)
        (spit f "Test prompt")))
    root))

(def reviewer [:agents :reviewer])

(deftest rename-pipeline-does-not-expose-a-lower-layer-definition
  (let [root (project)
        _ (svc/create-override! root "main" [:pipelines :development])
        before (svc/view root "main")
        value (get-in before [:merged :pipelines :development])
        source (assoc (get-in before [:owners [:pipelines :development]]) :name :development)
        ops (model/draft-save-ops :renamed value (:steps value) source)
        preview (svc/preview-ops root "main" ops)]
    (is (nil? (:error preview)))
    (is (not (contains? (get-in preview [:view :merged :pipelines]) :development)))
    (is (= value (get-in preview [:view :merged :pipelines :renamed])))
    (is (contains? (get-in (svc/view root "main") [:merged :pipelines]) :development)
        "preview does not rename the original")
    (let [saved (svc/apply-ops! root "main" ops)]
      (is (nil? (:error saved)))
      (is (not (contains? (get-in saved [:merged :pipelines]) :development)))
      (is (= value (get-in saved [:merged :pipelines :renamed]))))))

(deftest rename-retains-metadata-changed-after-draft-opened
  (let [root (project)
        original (get-in (svc/view root "main") [:merged :pipelines :development])
        draft (assoc original :description "stale description")
        _ (svc/apply-ops! root "main"
                         [{:op :assoc-in :path [:pipelines :development :description] :value "current description"}])
        current (svc/view root "main")
        value (get-in current [:merged :pipelines :development])
        source (assoc (get-in current [:owners [:pipelines :development]])
                      :name :development :value value)
        ops (model/draft-save-ops :renamed draft (:steps original) source)
        saved (svc/apply-ops! root "main" ops)]
    (is (= "current description" (get-in saved [:merged :pipelines :renamed :description])))
    (is (nil? (get-in saved [:merged :pipelines :development])))))

(deftest missing-prompt-blocks-review-until-file-is-restored
  (let [root (project)
        prompt (io/file root ".switchfield/prompts/implementer.md")]
    (io/delete-file prompt)
    (let [preview (svc/preview-ops root "main" [])
          problems (get-in preview [:view :pipeline-problems])]
      (is (some #(and (= :unreadable-prompt (:problem %))
                      (= :development (:pipeline %)) (= :implementer (:prompt %))) problems))
      (is (false? (:valid? (model/draft-review preview :development)))))
    (spit prompt "Restored prompt")
    (is (:valid? (model/draft-review (svc/preview-ops root "main" []) :development)))))

(deftest prompt-preview-uses-runner-precedence-and-scopes-errors
  (let [root (project)
        branch-prompt (io/file root ".switchfield/main/prompts/implementer.md")]
    (io/make-parents branch-prompt)
    (spit branch-prompt "Branch prompt")
    (io/delete-file (io/file root ".switchfield/prompts/implementer.md"))
    (svc/apply-ops! root "main" [{:op :assoc-in :path [:pipelines :command-only]
                                 :value {:steps [{:command {:args ["true"]}}]}}])
    (is (:valid? (model/draft-review (svc/preview-ops root "main" []) :development)))
    (io/delete-file branch-prompt)
    (let [preview (svc/preview-ops root "main" [])]
      (is (false? (:valid? (model/draft-review preview :development))))
      (is (:valid? (model/draft-review preview :command-only))))))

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

(deftest automatic-review-includes-runner-configuration-checks
  (let [root (project)
        before (svc/view root "main")
        preview (svc/preview-ops root "main"
                                 [{:op :assoc-in :path [:pipelines :review-check]
                                   :value {:steps [{:command {:args ["true"]} :concurrent true}
                                                   {:agent :unknown-agent}]}}])
        problems (get-in preview [:view :pipeline-problems])
        review (model/draft-review preview :review-check)]
    (is (some #(= {:problem :unsupported-step-key :step 0 :key :concurrent :pipeline :review-check} %) problems))
    (is (some #(and (= :unknown-agent (:problem %)) (= :review-check (:pipeline %))) problems))
    (is (false? (:valid? review)))
    (is (= before (svc/view root "main")) "review does not write invalid configuration")))

(deftest automatic-review-allows-read-only-reviewer-with-default-verdict
  (let [root (project)
        preview (svc/preview-ops root "main"
                  [{:op :dissoc-in :path [:agents :reviewer :writes]}
                   {:op :assoc-in :path [:agents :reviewer :must-change] :value false}
                   {:op :assoc-in :path [:pipelines :defaults]
                    :value {:steps [{:agent :implementer}
                                    {:agent :reviewer :redirect {:agent :implementer}}]}}])]
    (is (:valid? (model/draft-review preview :defaults)))
    (is (not (contains? (get-in preview [:view :merged :agents :reviewer]) :writes)))
    (is (not (contains? (get-in preview [:view :merged :pipelines :defaults :steps 1]) :verdict)))))

(deftest automatic-review-allows-sequential-overlapping-writes
  (let [preview (svc/preview-ops (project) "main"
                  [{:op :assoc-in :path [:agents :test-writer :writes] :value ["src/"]}])]
    (is (:valid? (model/draft-review preview :development)))
    (is (not-any? #(= :overlapping-writes (:problem %))
                  (get-in preview [:view :pipeline-problems])))))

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
      (is (= :unreadable-fragment (:problem (last (:problems v)))))
      (is (false? (:valid? (model/draft-review (svc/preview-ops root "main" []) :development))))
      (is (= "{:agents" (slurp (io/file root ".switchfield/zzz.edn")))))
    (spit (io/file root ".switchfield/zzz.edn") "{}")
    (is (:valid? (model/draft-review (svc/preview-ops root "main" []) :development)))))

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
    (is (= [:claude :codex :crush :hermes :kiro :opencode] (:builtin v)))
    (is (every? #(get-in v [:merged :harnesses %]) [:hermes :kiro :opencode]))
    (doseq [op [{:op :assoc-in :path [:harnesses :kiro :extra-params] :value ["x"]}
                {:op :dissoc-in :path [:harnesses :hermes]}]]
      (is (re-find #"read-only" (:error (svc/apply-ops! root "main" [op])))))
    (is (re-find #"read-only" (:error (svc/create-override! root "main" [:harnesses :kiro]))))
    (is (nil? (:error (svc/apply-ops! root "main" [{:op :assoc-in :path [:harnesses :mine] :value {:command "m"}}]))))))

(deftest builtin-harness-command-is-editable-and-leaves-the-rest
  (let [root (project)
        harness #(get-in (svc/view root "main") [:merged :harnesses :opencode])
        base (harness)
        r (svc/apply-ops! root "main" [{:op :assoc-in :path [:harnesses :opencode :command] :value "~/oc"}])]
    (is (nil? (:error r)))
    (is (= (assoc base :command "~/oc") (harness)))
    (is (nil? (:error (svc/apply-ops! root "main" [{:op :dissoc-in :path [:harnesses :opencode :command]}]))))
    (is (= base (harness)) "removing the override restores the default")))

(deftest the-view-says-which-harness-programs-are-there
  (with-redefs [harness/command-found? real-command-found?]
    (let [root (project)
          r (svc/apply-ops! root "main" [{:op :assoc-in :path [:harnesses :mine] :value {:command "sh"}}
                                         {:op :assoc-in :path [:harnesses :gone] :value {:command "/no/such/program"}}])]
      (is (= {:mine true :gone false} (select-keys (:found r) [:mine :gone])))
      (is (= (:found r) (:found (svc/view root "main")))))))

(deftest used-items-cannot-be-deleted
  (let [root (project)
        del  #(svc/apply-ops! root "main" [{:op :dissoc-in :path %}])]
    (is (= "reviewer is in use by pipelines: development" (:error (del [:agents :reviewer]))))
    (is (= "test-writer is in use by agents: test-writer" (:error (del [:prompts :test-writer]))))
    (is (= "opencode is in use by agents: flow-diagrammer, implementer, maintainability-reviewer, reviewer, test-writer"
           (:error (del [:harnesses :opencode]))))
    (is (some? (get-in (svc/view root "main") [:merged :agents :reviewer])) "nothing was written")
    (testing "skills count as used by agents, and redirect targets as used"
      (is (= [:a] (model/used-by {:agents {:a {:skills [:s]}}} :skills :s)))
      (is (= [:p] (model/used-by {:pipelines {:p {:steps [{:agent :r :redirect {:agent :i}}]}}} :agents :i))))
    (testing "unused items delete"
      (svc/apply-ops! root "main" [{:op :assoc-in :path [:prompts :spare] :value {:path "prompts/spare.md"}}])
      (is (nil? (:error (del [:prompts :spare])))))))

(deftest removing-an-override-may-leave-an-agent-broken
  (let [root (project)]
    (spit (io/file root ".switchfield/s.edn") (pr-str {:agents {:reviewer {:skills [:only-here]}}}))
    (.mkdirs (io/file root ".switchfield/main"))
    (spit (io/file root ".switchfield/main/s.edn") (pr-str {:skills {:only-here {:path "skills/o"}}}))
    (let [v (svc/remove-override! root "main" [:skills :only-here])]
      (is (nil? (:error v)))
      (is (some #(= :unknown-skill (:problem %)) (:pipeline-problems v))))))

(deftest save-text-keeps-used-skills
  (let [root (project)
        file ".switchfield/s.edn"
        text #(slurp (io/file root file))
        defined {:skills {:acd {:path "skills/a"}}
                 :agents {:reviewer {:skills [:acd]} :implementer {:skills [:acd]}}}]
    (spit (io/file root file) (pr-str defined))
    (is (= {:error "acd is in use by agents: implementer, reviewer"}
           (svc/save-text! root "main" file (pr-str (dissoc defined :skills)))))
    (is (= (pr-str defined) (text)) "nothing written")
    (spit (io/file root ".switchfield/t.edn") (pr-str {:skills {:acd {:path "skills/b"}}}))
    (is (nil? (:error (svc/save-text! root "main" file (pr-str (dissoc defined :skills))))))
    (io/delete-file (io/file root ".switchfield/t.edn"))
    (spit (io/file root file) (pr-str defined))
    (is (nil? (:error (svc/save-text! root "main" file "{}"))) "references removed with it")))

(deftest save-text-can-repair-a-malformed-skills-section
  (let [root (project)
        file ".switchfield/s.edn"]
    (spit (io/file root file) "{:skills [:a]}")
    (is (nil? (:error (svc/save-text! root "main" file "{}"))))
    (is (= "{}" (slurp (io/file root file))))))
