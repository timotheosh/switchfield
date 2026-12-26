(ns selfdidactic.ui.model-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.ui.model :as m]))

(def steps (:steps (get-in (edn/read-string (slurp "resources/timetable/example-pipeline.edn"))
                           [:pipelines :development])))

;; entry shapes as the runner appends them (runner.clj run-stage!/finish!)
(def header {:entry :header :pipeline :development :writes [] :resumed? true})
(defn attempt [i n & [kw]]
  (merge {:entry :attempt :step i :agent :x :attempt n :process :ok :verdict nil
          :violations [] :log (str "logs/r/step-" i ".log")} kw))
(def redirect {:entry :redirect :from 2 :to 1 :count 1})

(deftest run-view-statuses
  (let [entries [header (attempt 0 1) (attempt 1 1) (attempt 2 1 {:verdict {:findings [1]}})
                 redirect (attempt 1 2) (attempt 2 2)
                 (attempt 3 1 {:violations [{:kind :x}]})
                 {:entry :terminal :status :violations :step 3}
                 ]
        v (m/run-view entries steps)]
    (is (= [:ok :ok :ok :violations :pending] (map :status (:steps v))))
    (is (= [1 2 2 1 0] (map :attempts (:steps v))))
    (is (= [0 0 1 0 0] (map :redirects (:steps v))))
    (is (= [{:kind :x}] (:violations (nth (:steps v) 3))))
    (is (= {:state :failed :exit-status :violations :resumed? true}
           (select-keys v [:state :exit-status :resumed?])))
    (testing "redirected, failed, success and running"
      (is (= :redirected (:status (nth (:steps (m/run-view [(attempt 2 1) redirect] steps)) 2))))
      (let [f (m/run-view [(attempt 0 1) {:entry :terminal :status :step-failed :step 0}] steps)]
        (is (= :failed (:status (first (:steps f))))))
      (let [s (m/run-view [header {:entry :terminal :status :success :step nil}] steps)]
        (is (= :success (:state s))))
      (is (= :running (:state (m/run-view [header] steps))))
      (is (= :interrupted (:state (m/run-view [header] steps :stale)))))))

(deftest step-logs-of-the-latest-run
  (let [sl (fn [i o] {:entry :step-log :step i :plugin nil :out o :err (str o ".err")})]
    (testing "latest attempt wins"
      (is (= {0 {:out "b" :err "b.err"} 1 {:out "c" :err "c.err"}}
             (m/step-logs [header (sl 0 "a") (sl 1 "c") (sl 0 "b")]))))
    (testing "a second header hides earlier logs"
      (is (= {1 {:out "n" :err "n.err"}}
             (m/step-logs [header (sl 0 "a") (sl 1 "c") header (sl 1 "n")]))))
    (is (= {} (m/step-logs nil)))))

(deftest live-step-choice
  (let [s (fn [status & [n]] {:status status :attempts (or n 0)})]
    (is (= 0 (m/live-step [(s :ok 1) (s :running)] 0)) "the selection wins")
    (is (= 1 (m/live-step [(s :ok 1) (s :running) (s :running)] nil)) "first running")
    (is (= 1 (m/live-step [(s :ok 1) (s :failed 1) (s :pending)] nil)) "last that has run")
    (is (nil? (m/live-step [(s :pending) (s :ok)] nil)) "skipped stages have not run here")
    (is (nil? (m/live-step nil nil)))))

(deftest live-step-of-a-stopped-run
  (let [view [{:status :pending :attempts 0} {:status :ok :attempts 1}]]
    (is (= 0 (m/live-step view nil 0)) "the step cut off has no attempt, but was started last")
    (is (= 1 (m/live-step view 1 0)) "the selection still wins"))
  (is (= 0 (m/last-started [header {:entry :step-log :step 1} {:entry :step-log :step 0}])))
  (is (nil? (m/last-started [{:entry :step-log :step 1} header]))))

(deftest starting-status
  (let [run      {:file "r1" :entries [1 2] :lock {:state :none}}
        starting {:mark (m/run-mark run) :until 100}]
    (is (m/still-starting? starting run 0))
    (is (not (m/still-starting? starting run 100)) "the window expired")
    (is (not (m/still-starting? starting (assoc run :lock {:state :running}) 0)))
    (is (not (m/still-starting? starting (assoc run :file "r2") 0)) "finished unseen: new record")
    (is (not (m/still-starting? starting (assoc run :entries [1 2 3]) 0)) "finished unseen: resumed record")
    (let [exited (assoc run :child {:exit 2})]
      (is (m/still-starting? starting exited 0) "before the POST returns, an exit is the previous child's")
      (is (not (m/still-starting? (assoc starting :posted? true) exited 0))))))

(deftest output-placeholder-text
  (is (= "Waiting for output…" (m/output-placeholder nil nil false false)))
  (is (= "Waiting for output…" (m/output-placeholder 0 {:out "a"} true true)))
  (is (= "loading…" (m/output-placeholder 0 {:out "a"} false false)))
  (is (= "No output." (m/output-placeholder 0 {:out "a"} false true)))
  (is (= "This step has no live output." (m/output-placeholder 0 nil false false))))

(deftest failed-attempt-of-a-step
  (let [a (fn [step m] (merge {:entry :attempt :step step :process :ok :violations []} m))]
    (is (nil? (m/failed-attempt [header (a 0 {})] 0)))
    (is (= {:process :crashed :reason :error :err "bad" :violations []}
           (m/failed-attempt [header (a 0 {:process :crashed :reason :error :err "bad" :out "x"})] 0)))
    (is (= [{:violation :no-work}]
           (:violations (m/failed-attempt [header (a 0 {:violations [{:violation :no-work}]})] 0))))
    (is (some? (m/failed-attempt [header (a 0 {:step-status :step-failed})] 0)))
    (testing "only the latest attempt of the latest generation counts"
      (is (nil? (m/failed-attempt [header (a 0 {:process :crashed}) (a 0 {})] 0)))
      (is (nil? (m/failed-attempt [header (a 0 {:process :crashed}) header] 0))))))

(deftest unfinished
  (let [rec (fn [& es] {:entries (vec es)})]
    (is (m/unfinished? (rec header {:entry :terminal :status :violations}) :none))
    (is (not (m/unfinished? (rec header {:entry :terminal :status :success}) :none)))
    (is (m/unfinished? (rec header (attempt 0 1)) :stale))
    (is (m/unfinished? (rec header (attempt 0 1)) :none))
    (is (not (m/unfinished? (rec header (attempt 0 1)) :running)))
    (is (not (m/unfinished? nil :none)))))

(deftest layout-and-edges
  (let [s [{:agent :a} {:agent :b :concurrent true} {:agent :c :concurrent true} {:agent :d}]]
    (is (= [{:group 0 :members [{:index 0 :step {:agent :a}}] :concurrent? false}
            {:group 1 :members [{:index 1 :step (s 1)} {:index 2 :step (s 2)}] :concurrent? true}
            {:group 2 :members [{:index 3 :step {:agent :d}}] :concurrent? false}]
           (m/steps->layout s))))
  (is (= [{:from 2 :to 1} {:from 3 :to 1}] (m/redirect-edges steps))))

(deftest latest-generation-only
  (let [t1 {:entry :terminal :status :violations :step 0}
        restarted [header (attempt 0 1 {:violations [{:kind :x}]}) t1
                   {:entry :header :pipeline :development :restarted? true :generation 2}
                   (attempt 0 1)]
        v (m/run-view restarted steps)]
    (is (= :running (:state v)))
    (is (= [:ok :pending] (map :status (take 2 (:steps v)))))
    (is (empty? (:violations (first (:steps v)))))
    (is (not (:resumed? v))))
  (let [resumed [header (attempt 0 1) (attempt 1 1 {:process :crashed})
                 {:entry :terminal :status :step-failed :step 1}
                 {:entry :header :pipeline :development :resumed? true :skipped-stages [0]}]
        v (m/run-view resumed steps)]
    (is (= :running (:state v)))
    (is (= [:ok :pending] (map :status (take 2 (:steps v)))))
    (is (= [0 0] (map :attempts (take 2 (:steps v)))))
    (is (:resumed? v))))

(deftest a-stage-the-run-reached-again-is-not-shown-as-skipped
  (let [old-header (assoc header :skipped-stages [0 1])
        v (m/run-view [old-header {:entry :stage-start :steps [1]}] steps :interrupted)]
    (is (= [:ok :pending] (map :status (take 2 (:steps v)))))))

(deftest mid-run-failed-attempt-and-mode
  (is (= :failed (:status (first (:steps (m/run-view [header (attempt 0 1 {:process :crashed})] steps))))))
  (is (= [true "/w"] ((juxt :worktree? :worktree-path)
                      (m/run-view [(assoc header :worktree {:path "/w"})] steps))))
  (is (= [false nil] ((juxt :worktree? :worktree-path) (m/run-view [header] steps)))))

(deftest problem-node-index
  (let [spec  {:problem :invalid :root :pipelines :path [:development :steps 2 :agent]}
        other {:problem :invalid :root :pipelines :path [:other :steps 0 :agent]}
        root  {:problem :unknown-root-key :root :bogus}
        cw    {:problem :concurrent-writes :step 1 :agent :x :writes ["a"] :pipeline :development}
        cw2   {:problem :concurrent-writes :step 0 :pipeline :other}
        hdr   {:problem :agent-missing :pipeline :development}
        r     (m/problems->nodes [spec other root] [cw cw2 hdr] :development)]
    (is (= [spec] (get r 2)))
    (is (= [cw] (get r 1)))
    (is (= [root hdr] (:header r)))
    (is (nil? (get r 0)))))

(deftest item-layers
  (let [frags [{:file ".switchfield/a.edn" :dir :repo}
               {:file ".switchfield/b/a.edn" :dir :branch}]]
    (is (= :repo-only (m/item-layers {:defined-in [".switchfield/a.edn"]} frags)))
    (is (= :both (m/item-layers {:defined-in [".switchfield/a.edn" ".switchfield/b/a.edn"]} frags)))
    (is (= :branch-only (m/item-layers {:defined-in [".switchfield/b/a.edn"]} frags)))
    (is (nil? (m/item-layers nil frags)))))

(deftest automatic-draft-review-blocks-invalid-or-unchecked-saves
  (let [own {:problem :invalid :root :pipelines :path [:editing :steps 0 :agent]}
        other {:problem :invalid :root :pipelines :path [:other :steps 0 :agent]}
        redirect {:problem :unknown-redirect-agent :pipeline :editing :step 1}
        shared {:problem :unknown-root-key :root :bogus}
        valid {:view {:problems [] :pipeline-problems []}}]
    (is (:valid? (m/draft-review valid :editing)))
    (is (not (:valid? (m/draft-review nil :editing))))
    (is (not (:valid? (m/draft-review {:error "preview failed"} :editing))))
    (is (:valid? (m/draft-review (assoc-in valid [:view :problems] [other]) :editing)))
    (let [review (m/draft-review {:view {:problems [own shared other]
                                        :pipeline-problems [redirect]}} :editing)]
      (is (false? (:valid? review)))
      (is (= {0 [own] 1 [redirect] :header [shared]} (:problems review))))))

(deftest valid-item-name
  (doseq [ok ["a" "x-1" "A_b"]] (is (m/valid-item-name? ok) ok))
  (doseq [bad ["" " " "a)b" "\"x" "x;y" "../x" ":foo" "a b" nil]] (is (not (m/valid-item-name? bad)) (pr-str bad))))

(deftest item-layers-two-repo-files
  (is (= :repo-only (m/item-layers {:defined-in ["r1" "r2"]}
                                   [{:file "r1" :dir :repo} {:file "r2" :dir :repo}]))))

(deftest restart-confirm-text
  (let [common "This restores the work directory to the run's starting snapshot, including removing files created since then, and discards the work of completed stages and any uncommitted or untracked changes there. Gitignored files are left alone. Run history, run records and logs are kept."
        wt     (m/restart-confirm-text {:worktree? true :worktree-path "/wt/x"} "/proj")
        inplace (m/restart-confirm-text {:worktree? false} "/proj")]
    (is (re-find #"/wt/x" wt))
    (is (not (re-find #"/proj" wt)))
    (is (.contains ^String wt common))
    (is (not (re-find #"in-place" wt)))
    (is (.contains ^String wt "Run history, run records and logs are kept. Refs, HEAD and the index are not touched nor is the main checkout."))
    (is (.contains ^String inplace "Run history, run records and logs are kept. Refs, HEAD and the index are not touched. This is an in-place run"))
    (is (re-find #"/proj" inplace))
    (is (.contains ^String inplace common))
    (is (re-find #"This is an in-place run: \.switchfield/ fragments edited since the run began are reverted too\.$" inplace))))

(deftest run-view-overlay-stale
  (let [st  [{:agent :a} {:agent :b} {:command {:args ["x"]}}]
        att (fn [i agent] (attempt i 1 {:agent agent}))
        ok  [header (att 0 :a) (att 1 :b) (att 2 :command)]]
    (is (false? (:overlay-stale? (m/run-view ok st))))
    (testing "steps removed: no throw, stale"
      (let [v (m/run-view ok (subvec st 0 1))]
        (is (true? (:overlay-stale? v)))
        (is (= 1 (count (:steps v))))))
    (testing "reordered agents"
      (is (true? (:overlay-stale? (m/run-view ok [(st 1) (st 0) (st 2)])))))
    (testing "empty steps, out-of-range redirect and terminal do not throw"
      (is (true? (:overlay-stale? (m/run-view (conj ok redirect {:entry :terminal :status :step-failed :step 2}) []))))
      (is (= [] (:steps (m/run-view ok [])))))))

(deftest draft-ops
  (let [cmd {:command {:args ["make"]}}
        d   (-> {:steps []}
                (m/draft-add-step cmd)
                (m/draft-add-step {:agent :a :prompt "p"})
                (m/draft-add-step {:agent :b :prompt "q"}))]
    (is (= [cmd {:agent :a :prompt "p"} {:agent :b :prompt "q"}] (:steps d)))
    (testing "move uses final index"
      (is (= [:a :b :command] (map #(or (:agent %) :command) (:steps (m/draft-move-step d 0 2)))))
      (is (= [:b :command :a] (map #(or (:agent %) :command) (:steps (m/draft-move-step d 2 0)))))
      (is (= [:b :command :a] (map #(or (:agent %) :command) (:steps (m/draft-move-step (m/draft-move-step d 2 0) 0 0))))))
    (testing "concurrent"
      (let [on (m/draft-set-concurrent d 1 true)]
        (is (true? (get-in on [:steps 1 :concurrent])))
        (is (not (contains? (get-in (m/draft-set-concurrent on 1 false) [:steps 1]) :concurrent)))))
    (testing "redirect"
      (let [d (assoc-in d [:steps 2 :redirect] {:agent :a :verdict "v" :max 2})
            s (m/draft-set-redirect d 2 "b")]
        (is (= {:agent :b :verdict "v" :max 2} (get-in s [:steps 2 :redirect])))
        (is (= :a (get-in (m/draft-set-redirect d 2 :a) [:steps 2 :redirect :agent])))
        (is (= {:agent :a} (get-in (m/draft-set-redirect (assoc-in d [:steps 2 :redirect] nil) 2 :a) [:steps 2 :redirect])))
        (is (not (contains? (get-in (m/draft-set-redirect d 2 nil) [:steps 2]) :redirect)))
        (is (not (contains? (get-in (m/draft-set-redirect d 2 "") [:steps 2]) :redirect)))
        (is (not (contains? (get-in (m/draft-set-redirect d 2 "  ") [:steps 2]) :redirect)))
        (is (not (contains? (get-in (m/draft-set-redirect d 2 :a) [:steps 2]) :verdict))
            "the backend default is not materialized in EDN")
        (let [custom (-> d (m/draft-set-step-field 2 :verdict :issues)
                          (m/draft-set-redirect 2 :a))]
          (is (= :issues (get-in custom [:steps 2 :verdict])))
          (is (not (contains? (get-in (m/draft-set-step-field custom 2 :verdict nil) [:steps 2]) :verdict))))
        (is (= {:agent :a :verdict 'some? :max 2} (get-in (m/draft-set-redirect-fn (m/draft-set-redirect d 2 :a) 2 'some?) [:steps 2 :redirect])))
        (is (= {:agent :a :max 2} (get-in (m/draft-set-redirect-fn (m/draft-set-redirect-fn (m/draft-set-redirect d 2 :a) 2 'some?) 2 'not-empty?) [:steps 2 :redirect])))
        (is (= 5 (get-in (m/draft-set-redirect-max d 2 5) [:steps 2 :redirect :max])))
        (is (= {:agent :a :verdict "v"} (get-in (m/draft-set-redirect-max d 2 nil) [:steps 2 :redirect])))))
    (testing "step field"
      (is (= "z" (get-in (m/draft-set-step-field d 1 :prompt "z") [:steps 1 :prompt])))
      (is (not (contains? (get-in (m/draft-set-step-field d 1 :prompt nil) [:steps 1]) :prompt)))
      (is (= {:args ["x"]} (get-in (m/draft-set-step-field d 0 :command {:args ["x"]}) [:steps 0 :command]))))
    (testing "remove prunes dangling redirects only"
      (let [d (-> d (assoc-in [:steps 2 :redirect] {:agent :a})
                  (m/draft-add-step {:agent :c :redirect {:agent :b}}))
            r (m/draft-remove-step d 1)]
        (is (= 3 (count (:steps r))))
        (is (not (contains? (get-in r [:steps 1]) :redirect)))
        (is (= {:agent :b} (get-in r [:steps 2 :redirect])))
        (is (= (:steps d) (:steps (m/draft-remove-step d 9))) "out of range is a no-op")))
    (testing "save ops"
      (is (= [] (m/draft-save-ops "p" d (:steps d))))
      (is (= [{:op :assoc-in :path [:pipelines "p" :steps] :value (:steps d)}]
             (m/draft-save-ops "p" d [])))
      (is (= [{:op :assoc-in :path [:pipelines "p"] :value d}]
             (m/draft-save-ops "p" d nil))))))

(deftest draft-name-and-stale
  (let [pipes {:dev {:steps []}} drafts {:wip {} :mine {}}]
    (is (nil? (m/draft-name-problem "new-one" pipes drafts nil)))
    (is (some? (m/draft-name-problem "a b" pipes drafts nil)))
    (is (some? (m/draft-name-problem "" pipes drafts nil)))
    (is (some? (m/draft-name-problem "dev" pipes drafts nil)) "an existing pipeline")
    (is (some? (m/draft-name-problem "wip" pipes drafts nil)) "another draft")
    (is (nil? (m/draft-name-problem "mine" pipes drafts :mine)) "its own saved draft"))
  (let [merged {:pipelines {:p {:steps [{:agent :a}]}}}]
    (is (false? (m/draft-stale? merged :p [{:agent :a}])))
    (is (true? (m/draft-stale? merged :p [{:agent :b}])))
    (is (true? (m/draft-stale? merged :gone [])) "deleted on disk")
    (is (false? (m/draft-stale? merged :new nil)) "new pipeline, no pipeline of that name")
    (is (true? (m/draft-stale? merged :p nil)) "stale when a pipeline of that name now exists")))

(deftest draft-renaming-preserves-definition-and-removes-all-source-layers
  (let [pipeline {:steps [{:agent :a}] :description "keep metadata"}
        source {:name :old :defined-in ["repo.edn" "branch.edn"]}]
    (is (= [{:op :dissoc-in :path [:pipelines :old]}
            {:op :dissoc-in :path [:pipelines :old]}
            {:op :assoc-in :path [:pipelines :new] :value pipeline}]
           (m/draft-save-ops :new pipeline (:steps pipeline) source)))
    (is (= [] (m/draft-save-ops :old pipeline (:steps pipeline) source)))
    (is (= [{:op :assoc-in :path [:pipelines :old :steps] :value []}]
           (m/draft-save-ops :old (assoc pipeline :steps []) (:steps pipeline) source)))))

(deftest rename-preserves-latest-metadata-and-draft-step-edits
  (let [original {:steps [{:agent :a}] :description "old" :removed "old"}
        current {:steps [{:agent :a}] :description "updated" :added "new"}
        draft (assoc original :steps [{:agent :b}])
        ops (m/draft-save-ops :new draft (:steps original)
                            {:name :old :defined-in ["p.edn"] :value current})]
    (is (= (assoc current :steps [{:agent :b}]) (:value (last ops))))
    (is (not (contains? (:value (last ops)) :removed)))
    (is (= draft (:value (last (m/draft-save-ops :new draft (:steps original)
                                               {:name :old :value nil}))))
        "restoring a deleted source keeps the draft metadata")))

(deftest existing-pipeline-finds-its-renamed-draft
  (let [drafts {:renamed {:original-name :old :original []}
                :fresh {:original nil}}]
    (is (= :renamed (m/pipeline-draft-name drafts :old)))
    (is (nil? (m/pipeline-draft-name drafts :other)))
    (is (= :fresh (m/pipeline-draft-name drafts :fresh)))
    (is (= :old (m/pipeline-draft-name (assoc drafts :old {:original []}) :old)))))

(deftest draft-autosave-name
  (let [pipes {:demo {:steps []}} drafts {:wip {}}]
    (is (true? (m/draft-autosave-name? "fresh" pipes drafts nil)))
    (is (false? (m/draft-autosave-name? "demo" pipes drafts nil)) "never start a draft under an existing pipeline's name")
    (is (false? (m/draft-autosave-name? "wip" pipes drafts nil)) "nor another draft's")
    (is (false? (m/draft-autosave-name? "a/b" pipes drafts nil)))
    (is (true? (m/draft-autosave-name? "demo" pipes drafts :demo)) "keeps writing once written, if a pipeline appears later")
    (is (false? (m/draft-autosave-name? "a/b" pipes drafts (keyword "a/b"))))))

(deftest skill-document-test
  (testing "joining writes the frontmatter tools require, then the body"
    (is (= "---\nname: acd\ndescription: 'Pull calculations out of actions'\n---\n\n# Body\n"
           (m/join-skill {:name "acd" :description "Pull calculations out of actions" :body "# Body\n"}))))
  (testing "split reads back what join wrote, keeping other frontmatter lines"
    (let [skill {:description "It's a \"test\": ok" :extra "license: MIT" :body "# Body\n\ntext"}
          text  (m/join-skill (assoc skill :name "x"))]
      (is (= skill (m/split-skill text)))))
  (testing "a file without frontmatter is all body"
    (is (= {:description "" :extra nil :body "# Just text\n"}
           (m/split-skill "# Just text\n"))))
  (testing "an unloaded skill joins without throwing"
    (is (string? (m/join-skill {:name nil :description nil :body nil}))))
  (testing "a description is one line"
    (is (= "a b" (:description (m/split-skill (m/join-skill {:name "x" :description "a\n  b" :body ""}))))))
  (testing "portable names suit opencode and Kiro"
    (is (nil? (m/skill-name-problem "behavior-first-tdd")))
    (is (some? (m/skill-name-problem "ACD-skill")))
    (is (some? (m/skill-name-problem "a_b")))
    (is (= "acd" (m/skill-folder "skills/acd/SKILL.md")))))

(deftest running-step-and-redirect-trail
  (let [stage {:entry :stage-start :steps [1]}
        found [{:problem "p" :evidence "e" :justification "j" :required-outcome "o"}]
        rd (assoc redirect :findings found)
        v (m/run-view [header (attempt 0 1) (attempt 1 1) (attempt 2 1) rd stage] steps)]
    (testing "the current stage's steps are running, others keep their status"
      (is (= [:ok :running :redirected] (map :status (take 3 (:steps v)))))
      (is (= :redirected (:status (nth (:steps (m/run-view [(attempt 2 1) rd] steps)) 2))))
      (is (not-any? #(= :running (:status %)) (:steps (m/run-view [header stage] steps :stale))))
      (is (not-any? #(= :running (:status %))
                    (:steps (m/run-view [header stage {:entry :terminal :status :success}] steps)))))
    (testing "redirects are listed in order, with step names and findings"
      (is (= [{:from 2 :to 1 :count 1 :findings found
               :from-name (name (:agent (nth steps 2))) :to-name (name (:agent (nth steps 1)))}]
             (:redirect-trail v)))))
  (testing "a new generation starts with no violations and no redirects"
    (let [v (m/run-view [header (attempt 0 1 {:violations [{:violation :no-work}]}) redirect
                         {:entry :header :pipeline :development}] steps)]
      (is (empty? (mapcat :violations (:steps v))))
      (is (empty? (:redirect-trail v))))))

(deftest squash-command-combines-the-stage-commits
  (is (= "git -C '/r/wt' reset --soft abc123 && git -C '/r/wt' commit -S -m 'switchfield: r1'"
         (m/squash-command {:path "/r/wt" :base "abc123" :run-id "r1"})))
  (is (= "git -C '/it'\\''s' reset --soft abc && git -C '/it'\\''s' commit -S -m 'switchfield: r'"
         (m/squash-command {:path "/it's" :base "abc" :run-id "r"})))
  (is (nil? (m/squash-command {:path "/r/wt" :run-id "r1"})) "a run that did not record its base")
  (let [wt {:path "/r/wt" :base "abc" :run-id "r1"}]
    (let [h (assoc header :worktree wt)]
      (is (= (m/squash-command wt)
             (:squash-command (m/run-view [h {:entry :terminal :status :success}] steps))))
      (is (nil? (:squash-command (m/run-view [h {:entry :terminal :status :violations}] steps)))))))

(deftest violations-explain-themselves
  (is (= "A file outside the paths this agent may write (:writes) was changed. (path: deps.edn)"
         (m/violation-text {:violation :out-of-jurisdiction :path "deps.edn"})))
  (is (re-find #"must change files" (m/violation-text {:violation :no-work})))
  (is (= "Violation odd." (m/violation-text {:violation :odd}))))

(deftest run-actions-by-state
  (is (= [:run] (m/run-actions false :none false)) "never run")
  (is (= [:live :stop] (m/run-actions true :running false)))
  (is (= [:live :resume :restart] (m/run-actions true :none true)) "stopped or failed")
  (is (= [:live :run] (m/run-actions true :none false)) "succeeded")
  (is (= [:stop] (m/run-actions false :running false)) "locked before the run has a record"))
