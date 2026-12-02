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
