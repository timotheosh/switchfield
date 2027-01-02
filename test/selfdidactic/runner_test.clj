(ns selfdidactic.runner-test
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.git :as git]
            [selfdidactic.git-test :as gt]
            [selfdidactic.harness :as harness]
            [selfdidactic.pipeline :as pipeline]
            [selfdidactic.runner :as sut]
            [selfdidactic.state :as state]
            [selfdidactic.timetable :as tt])
  (:import [java.net InetAddress]))

(def ^:dynamic *backend* "datahike-h2")

(def ^:dynamic *postgresql* nil)

(defn- saved-store [dir]
  (state/configured-store {:storage {:backend *backend*} :postgresql *postgresql*} dir))

(defn- setup!
  "A repo with a branch dir holding one prompt and no lock."
  []
  (let [root (gt/make-repo)
        dir  (str root "/.switchfield/main")]
    (.delete (io/file dir "lock"))
    (gt/put! root ".switchfield/main/p.md" "PROMPT")
    {:root root :dir dir}))

(defn- run-it!
  [{:keys [root dir]} agents steps & [extra]]
  (sut/run-pipeline!
   (assoc-in (assoc-in (merge {:config {:plugin "fake"}
           :timetable {:harnesses {:fake {:command "sh"}
                                  :ghost {:command "/definitely/not/here"}}
                       :agents agents
                       :prompts {:p {:path "p.md"}}
                       :pipelines {:dev {:steps steps}}}
           :pipeline-name :dev
           :spec {:path "s.md" :contents "SPEC"}
           :root root :branch "main" :dir dir}
          extra) [:config :storage :backend] *backend*)
             [:config :postgresql] *postgresql*)))

(defn- entries [result]
  (mapv edn/read-string (str/split-lines (slurp (:record result)))))

(defn- attempts [result] (filter #(= :attempt (:entry %)) (entries result)))

(defn- outside-switchfield
  "Paths changed since a snapshot, ignoring runner-owned .switchfield/."
  [root before]
  (remove #(str/starts-with? % ".switchfield/")
          (git/changed-paths root before (git/snapshot root))))

(def step-tw {:agent :tw})
(def step-impl {:agent :impl})

(defn- script-agent [script & {:as more}]
  (merge {:harness :fake :prompt :p :model script :writes ["src/"]} more))

(deftest clean-run
  (let [env (setup!)
        r   (run-it! env {:impl (script-agent "cat >/dev/null; echo new > src/new.clj")} [step-impl])]
    (is (= :success (:status r)))
    (is (= "new\n" (slurp (io/file (:root env) "src/new.clj"))))
    (testing "the record has a header, each stage's start and attempt, and a terminal entry, in order"
      (is (= [:header :stage-start :step-log :attempt :terminal] (map :entry (entries r))))
      (is (= {:pipeline :dev :spec-path "s.md"} (select-keys (first (entries r)) [:pipeline :spec-path]))))
    (testing "the agent got the prompt and spec on stdin"
      (is (str/starts-with? (:stdin (first (attempts r))) "PROMPT\n\n## Specification (s.md)\n\nSPEC\n\n"))
      (is (str/includes? (:stdin (first (attempts r)))
                         (str "Your working directory is " (:root env) "."))))
    (testing "the lock is released"
      (is (not (.exists (io/file (:dir env) "lock")))))))

(deftest problems-stop-everything-before-any-process
  (let [env (setup!)
        r   (run-it! env {:impl (script-agent "echo ran > src/ran")} [{:agent :ghost}])]
    (is (= :problems (:status r)))
    (is (not (.exists (io/file (:root env) "src/ran"))))
    (is (not (.exists (io/file (:dir env) "runs"))))))

(deftest process-failure-stops-the-run
  (let [env (setup!)
        r   (run-it! env {:tw   (script-agent "cat >/dev/null; exit 3" :writes ["test/"])
                       :impl (script-agent "echo second > src/second")}
                  [step-tw step-impl])]
    (is (= :step-failed (:status r)))
    (is (= 0 (:step r)))
    (is (= [:crashed] (map :process (attempts r))))
    (is (= 3 (:exit-code (first (attempts r)))))
    (is (= :boom (:reason (first (attempts r)))) "named by the plugin's exit-reasons")
    (is (not (.exists (io/file (:root env) "src/second"))) "later steps never start")))

(deftest timeout-stops-the-run
  (let [env (setup!)
        r   (run-it! env {:impl (script-agent "sleep 5" :timeout-ms 300)} [step-impl])]
    (is (= :step-failed (:status r)))
    (is (= [:timeout] (map :process (attempts r))))))

(deftest out-of-jurisdiction-is-rolled-back-and-bounded
  (let [env    (setup!)
        before (git/snapshot (:root env))
        r (run-it! env {:impl (script-agent "cat >/dev/null; echo x > deps.edn; echo ok > src/ok.clj"
                                  :max-violation-retries 1)
                     :tw   (script-agent "echo second > test/second" :writes ["test/"])}
                [step-impl step-tw])]
    (is (= :violations (:status r)))
    (is (= 0 (:step r)))
    (testing "the whole step is rolled back, in-jurisdiction changes included"
      (is (empty? (outside-switchfield (:root env) before)))
      (is (not (.exists (io/file (:root env) "deps.edn"))))
      (is (not (.exists (io/file (:root env) "src/ok.clj")))))
    (testing "every attempt is recorded, each with its violations"
      (is (= [0 1] (map :attempt (attempts r))))
      (is (every? #(= [:out-of-jurisdiction] (distinct (map :violation (:violations %))))
                  (attempts r))))
    (testing "the retry is told what went wrong"
      (is (str/includes? (:stdin (second (attempts r))) "rolled back")))
    (testing "later steps never start"
      (is (not (.exists (io/file (:root env) "test/second")))))))

(deftest a-violation-retry-can-succeed
  (let [env (setup!)
        r (run-it! env {:impl (script-agent (str "if cat | grep -q 'rolled back'; "
                                       "then echo fixed > src/ok.clj; "
                                       "else echo x > deps.edn; fi"))}
                [step-impl])]
    (is (= :success (:status r)))
    (is (= 2 (count (attempts r))))
    (is (not (.exists (io/file (:root env) "deps.edn"))))
    (is (.exists (io/file (:root env) "src/ok.clj")))))

(deftest git-tamper-is-detected-and-restored
  (let [env (setup!)
        head (git/snapshot (:root env))
        r (run-it! env {:impl (script-agent (str "cat >/dev/null; echo x > src/x; unset GIT_DIR; "
                                       "git add src/x; git commit -qm sneaky")
                                  :max-violation-retries 0)}
                [step-impl])
        now (git/snapshot (:root env))]
    (is (= :violations (:status r)))
    (is (some #{:git-tamper} (map :violation (:violations (first (attempts r))))))
    (is (= (:head head) (:head now)))
    (is (= (:index head) (:index now)))
    (is (not (.exists (io/file (:root env) "src/x"))))))

(deftest tampering-with-the-record-cannot-erase-the-runners-entries
  (let [env (setup!)
        r (run-it! env {:impl (script-agent "cat >/dev/null; echo junk > .switchfield/main/runs/zzz.edn"
                                  :max-violation-retries 0)}
                [step-impl])]
    (is (= :violations (:status r)))
    (is (not (.exists (io/file (:dir env) "runs/zzz.edn"))))
    (is (= [:header :stage-start :step-log :attempt :terminal] (map :entry (entries r))))
    (is (= [".switchfield/main/runs/zzz.edn"] (map :path (:violations (first (attempts r))))))))

(deftest expected-output-is-checked
  (testing ":must-change with an empty diff is :no-work"
    (let [r (run-it! (setup!) {:impl (script-agent "cat >/dev/null; true" :must-change true
                                         :max-violation-retries 0)} [step-impl])]
      (is (= :violations (:status r)))
      (is (= [:no-work] (map :violation (:violations (first (attempts r))))))))
  (testing "malformed output is a violation"
    (let [r (run-it! (setup!) {:impl (script-agent "cat >/dev/null; printf '```edn\\n{:a\\n```\\n'"
                                         :max-violation-retries 0)} [step-impl])]
      (is (= [:malformed-output] (map :violation (:violations (first (attempts r))))))))
  (testing ":needs-outside-jurisdiction is carried into the record"
    (let [r (run-it! (setup!)
                  {:impl (script-agent (str "cat >/dev/null; printf '```edn\\n{:needs-outside-jurisdiction "
                                     "[{:path \"deps.edn\" :problem \"p\" :evidence \"e\"}]}\\n```\\n'"))}
                  [step-impl])]
      (is (= :success (:status r)))
      (is (= [{:path "deps.edn" :problem "p" :evidence "e"}]
             (:needs-outside-jurisdiction (first (attempts r))))))))

(deftest lock-handling
  (let [host (.getHostName (InetAddress/getLocalHost))
        agents {:impl (script-agent "cat >/dev/null; true")}
        write-lock! (fn [env data] (spit (io/file (:dir env) "lock") (pr-str data)))]
    (testing "a live holder is a run in progress and the lock is left alone"
      (let [env (setup!)]
        (write-lock! env {:pid (.pid (java.lang.ProcessHandle/current)) :host host})
        (is (= [:run-in-progress] (map :problem (:problems (run-it! env agents [step-impl])))))
        (is (.exists (io/file (:dir env) "lock")))))
    (testing "a dead holder on this host is reported stale, never auto-cleared"
      (let [env (setup!)]
        (write-lock! env {:pid 99999999 :host host})
        (is (= [:stale-lock] (map :problem (:problems (run-it! env agents [step-impl])))))
        (is (.exists (io/file (:dir env) "lock")))
        (testing "--force-unlock clears it and the run proceeds"
          (is (= :success (:status (run-it! env agents [step-impl] {:force-unlock? true})))))))))

(defn- wait-for [pred] (loop [n 200] (cond (pred) true (zero? n) false :else (do (Thread/sleep 100) (recur (dec n))))))

(deftest force-unlock-clears-only-a-stale-lock
  (let [host   (.getHostName (InetAddress/getLocalHost))
        me     (.pid (java.lang.ProcessHandle/current))
        agents {:impl (script-agent "cat >/dev/null; true")}
        lock-of (fn [env] (io/file (:dir env) "lock"))]
    (testing "a lock held on another host is refused and left as it was"
      (let [env (setup!) text (pr-str {:pid 99999999 :host "some-other-host"})]
        (spit (lock-of env) text)
        (is (= [:run-in-progress] (map :problem (:problems (run-it! env agents [step-impl] {:force-unlock? true})))))
        (is (= text (slurp (lock-of env))))))
    (testing "an unreadable lock file is refused and left as it was"
      (let [env (setup!)]
        (spit (lock-of env) "{:pid (")
        (is (= [:run-in-progress] (map :problem (:problems (run-it! env agents [step-impl] {:force-unlock? true})))))
        (is (= "{:pid (" (slurp (lock-of env))))))
    (testing "a stale lock is replaced by the forced run's own"
      (let [env (setup!)]
        (spit (lock-of env) (pr-str {:pid 99999999 :host host}))
        (is (= me (:pid (edn/read-string (slurp (:lock (sut/acquire-lock! (:dir env) true)))))))))
    (testing "simultaneous forced acquisitions of a stale lock: exactly one wins"
      (dotimes [_ 25]
        (let [env (setup!) go (promise)]
          (spit (lock-of env) (pr-str {:pid 99999999 :host host}))
          (let [rs (doall (for [_ (range 4)]
                            (future @go (sut/acquire-lock! (:dir env) true))))]
            (deliver go true)
            (is (= 1 (count (filter :lock (map deref rs)))))))))))

(deftest force-unlock-against-a-live-run-changes-nothing
  (let [env    (setup!)
        agents {:impl (script-agent "cat >/dev/null; touch src/started; sleep 3; echo done > src/done")}
        lock   (io/file (:dir env) "lock")
        first-run (future (run-it! env agents [step-impl]))]
    (is (wait-for #(.exists (io/file (:root env) "src/started"))) "the agent is running")
    (let [before (slurp lock)
          second (run-it! env agents [step-impl] {:force-unlock? true :worktree? true})]
      (is (= :problems (:status second)))
      (is (= [:run-in-progress] (map :problem (:problems second))))
      (is (nil? (:record second)) "no run was opened")
      (is (= before (slurp lock)) "the lock is untouched")
      (is (not (.exists (io/file (:root env) "src/done"))) "the agent was not disturbed early")
      (is (not (.exists (io/file (:root env) ".switchfield/worktrees")))))
    (let [r (deref first-run 60000 :timeout)]
      (is (= :success (:status r)) "the first run finishes undisturbed")
      (is (.exists (io/file (:root env) "src/done")))
      (is (not (.exists lock)))
      (is (= 1 (count (state/runs (saved-store (:dir env))))) "only one run was ever published"))))

(deftest simultaneous-forced-runs-have-one-winner
  (let [env    (setup!)
        agents {:impl (script-agent "cat >/dev/null; sleep 2; true")}
        go     (promise)
        rs     (doall (for [_ (range 2)]
                        (future @go (run-it! env agents [step-impl] {:force-unlock? true}))))]
    (spit (io/file (:dir env) "lock") (pr-str {:pid 99999999 :host (.getHostName (InetAddress/getLocalHost))}))
    (deliver go true)
    (let [statuses (sort (map #(:status (deref % 60000 {:status :timeout})) rs))]
      (is (= [:problems :success] statuses)))))

(deftest resume-read-happens-under-the-run-lock
  (let [host (.getHostName (InetAddress/getLocalHost))
        reads (atom [])
        real  state/unfinished-run
        spy   (fn [env] (fn [store] (swap! reads conj (.exists (io/file (:dir env) "lock"))) (real store)))]
    (testing "a held lock: no saved state is read and nothing is dispatched"
      (let [env (setup!)]
        (spit (io/file (:dir env) "lock")
              (pr-str {:pid (.pid (java.lang.ProcessHandle/current)) :host host}))
        (with-redefs [state/unfinished-run (spy env)
                      git/dirty-paths (fn [& _] (throw (ex-info "worktree touched" {})))]
          (is (= [:run-in-progress]
                 (map :problem (:problems (run-it! env {:impl (script-agent "echo ran > src/ran")}
                                                   [step-impl] {:worktree? true}))))))
        (is (empty? @reads))
        (is (not (.exists (io/file (:root env) "src/ran"))))))
    (testing "a free lock: the resume read sees the lock held, and problems release it"
      (let [env (setup!)]
        (with-redefs [state/unfinished-run (spy env)]
          (is (= :problems (:status (run-it! env {:impl (script-agent "true")} [{:agent :ghost}]))))
          (is (= :success (:status (run-it! env {:impl (script-agent "cat >/dev/null")} [step-impl])))))
        (is (= [true true] @reads))
        (is (not (.exists (io/file (:dir env) "lock"))))))))

(deftest bundled-example-passes-the-runners-own-checks
  (let [dir "resources/timetable"
        timetable (tt/load-dir dir)]
    (is (empty? (pipeline/pipeline-problems
                 {:config {:plugin "opencode"} :timetable timetable
                  :pipeline-name :development :branch "main"
                  :spec {:path "spec.md" :contents "SPEC"}
                  :prompt-texts (sut/read-prompts [dir] timetable :development)})))))

(deftest read-prompts-layers-directories
  (let [tmp (.toFile (java.nio.file.Files/createTempDirectory "rp" (make-array java.nio.file.attribute.FileAttribute 0)))
        shared (io/file tmp "shared") branch (io/file tmp "branch")
        tt {:prompts {:a {:path "a.md"} :b {:path "b.md"} :c {:path "c.md"}}
            :agents {:xa {:prompt :a} :xb {:prompt :b} :xc {:prompt :c}}
            :pipelines {:p {:steps [{:agent :xa} {:agent :xb} {:agent :xc}]}}}]
    (.mkdirs shared) (.mkdirs branch)
    (spit (io/file shared "a.md") "shared-a")
    (spit (io/file shared "b.md") "shared-b")
    (spit (io/file branch "b.md") "branch-b")
    (let [r (sut/read-prompts [shared branch] tt :p)]
      (is (= {:text "shared-a"} (r :a)) "shared prompt is used when the branch has none")
      (is (= {:text "branch-b"} (r :b)) "branch prompt overrides the shared one")
      (is (:error (r :c)) "a prompt in neither directory is an error"))))

(deftest acquire-lock-creates-a-missing-state-directory
  (let [dir (io/file (.toFile (java.nio.file.Files/createTempDirectory "lk" (make-array java.nio.file.attribute.FileAttribute 0))) "feat%2Fx")]
    (is (:lock (sut/acquire-lock! (str dir) false)))
    (is (.exists (io/file dir "lock")))))

(deftest exit-precedence
  (testing "violations win over a failing process: exhausted retries end in :violations"
    (let [env (setup!)
          r   (run-it! env {:impl (script-agent "cat >/dev/null; echo x > deps.edn; exit 1"
                                                :max-violation-retries 1)}
                       [step-impl])]
      (is (= :violations (:status r)))
      (is (= [:crashed :crashed] (map :process (attempts r))))
      (is (every? :restored? (attempts r)))
      (is (not (.exists (io/file (:root env) "deps.edn"))))))
  (testing "a crashed attempt with violations is retried, not ended"
    (let [env (setup!)
          r   (run-it! env {:impl (script-agent "cat >/dev/null; echo x > deps.edn; exit 1"
                                                :max-violation-retries 2)}
                       [step-impl])]
      (is (= 3 (count (attempts r))))))
  (testing "a clean crash after a violation is :step-failed"
    (let [env (setup!)
          r   (run-it! env {:impl (script-agent (str "if cat | grep -q 'rolled back'; "
                                                     "then exit 1; else echo x > deps.edn; fi"))}
                       [step-impl])]
      (is (= :step-failed (:status r)))
      (is (= [[:ok [:out-of-jurisdiction]] [:crashed []]]
             (map (juxt :process #(distinct (map :violation (:violations %)))) (attempts r))))))
  (testing "a clean attempt after a violation and a crash succeeds"
    (let [env (setup!)
          r   (run-it! env {:impl (script-agent (str "if cat | grep -q 'rolled back'; "
                                                     "then echo ok > src/ok.clj; "
                                                     "else echo x > deps.edn; exit 1; fi"))}
                       [step-impl])]
      (is (= :success (:status r)))))
  (testing "an agent that cannot be started is a step failure, not a problem"
    (let [env (setup!)
          r   (with-redefs [harness/command-found? (constantly true)]
                (run-it! env {:impl (script-agent "true" :harness :ghost)} [step-impl]))]
      (is (= :step-failed (:status r)))
      (is (= [:harness-error] (map :process (attempts r))))))
  (testing "an agent that must change files but cannot be started fails with the launch error, not :no-work"
    (let [env (setup!)
          r   (with-redefs [harness/command-found? (constantly true)]
                (run-it! env {:impl (script-agent "true" :harness :ghost :must-change true)} [step-impl]))]
      (is (= :step-failed (:status r)))
      (is (= [:harness-error] (map :process (attempts r))))
      (is (empty? (mapcat :violations (attempts r)))))))

(deftest crashed-agent-without-changes-fails-with-its-own-error
  (let [env (setup!)
        r   (run-it! env {:impl (script-agent "cat >/dev/null; echo oops >&2; exit 1" :must-change true)} [step-impl])]
    (is (= :step-failed (:status r)))
    (is (= [:crashed] (map :process (attempts r))))
    (is (empty? (mapcat :violations (attempts r))))))

(defn- header [result] (first (entries result)))

(deftest writes-dirs-are-created-ahead-of-time
  (let [env (setup!)
        r   (run-it! env {:impl (script-agent "cat >/dev/null; true"
                                              :writes ["docs/" "gen/"])
                          :other (script-agent "true" :writes ["unused/"])}
                     [step-impl])]
    (is (= :success (:status r)))
    (testing "missing directories are created and listed in the header"
      (is (= ["docs/" "gen/"] (:writes (header r))))
      (is (= ["docs/" "gen/"] (:created-dirs (header r))))
      (is (.isDirectory (io/file (:root env) "docs")))
      (is (.isDirectory (io/file (:root env) "gen"))))
    (testing "an agent the pipeline does not use gets no directory"
      (is (not (.exists (io/file (:root env) "unused")))))
    (testing "existing directories are not reported as created"
      (let [r2 (run-it! env {:impl (script-agent "cat >/dev/null; true" :writes ["docs/"])}
                        [step-impl])]
        (is (= [] (:created-dirs (header r2))))))))

(deftest a-claimed-directory-survives-rollback-and-deletion
  (testing "a rolled-back attempt leaves the claimed directory in place"
    (let [env (setup!)
          r   (run-it! env {:impl (script-agent "cat >/dev/null; echo x > docs/a; echo y > deps.edn"
                                                :writes ["docs/"] :max-violation-retries 0)}
                       [step-impl])]
      (is (= :violations (:status r)))
      (is (.isDirectory (io/file (:root env) "docs")))
      (is (empty? (.list (io/file (:root env) "docs"))))))
  (testing "an agent that removes its own directory gets it back"
    (let [env (setup!)
          r   (run-it! env {:impl (script-agent "cat >/dev/null; rm -rf docs" :writes ["docs/"])}
                       [step-impl])]
      (is (= :success (:status r)))
      (is (.isDirectory (io/file (:root env) "docs")))
      (is (= ["docs/"] (:recreated-dirs (first (attempts r))))))))

(deftest per-directory-trees-are-recorded
  (let [env (setup!)
        r   (run-it! env {:impl (script-agent "cat >/dev/null; echo n > src/new.clj"
                                              :writes ["src/" "docs/"])}
                     [step-impl])
        {:keys [before after]} (:writes-trees (first (attempts r)))]
    (is (= :success (:status r)))
    (testing "a changed directory has different trees before and after"
      (is (string? (get before "src/")))
      (is (not= (get before "src/") (get after "src/"))))
    (testing "an empty directory has no tree"
      (is (nil? (get before "docs/")))
      (is (nil? (get after "docs/"))))))

(deftest a-writes-prefix-that-is-a-file-is-a-problem
  (let [env (setup!)
        _   (gt/put! (:root env) "README.md" "x")
        r   (run-it! env {:impl (script-agent "true" :writes ["README.md/"])} [step-impl])]
    (is (= [:writes-not-directory] (map :problem (:problems r))))
    (is (.isFile (io/file (:root env) "README.md")))))

;; -- Worktree runs ---------------------------------------------------------
;; In a worktree run the agent's cwd is R/.switchfield/worktrees/main-<id>, so
;; ../../main is the runner's state directory and ../../.. is the main checkout.

(defn- wt-run [env agents steps & [extra]]
  (run-it! env agents steps (merge {:worktree? true :run-id "r1"} extra)))

(defn- wt-path [env id] (str (:root env) "/.switchfield/worktrees/main-" id))

(defn- kinds [r] (map :violation (:violations (first (attempts r)))))

(defn- problem-kinds [r] (map :problem (:problems r)))

(deftest stage-commits-succeed-when-signing-is-required-but-unusable
  (let [env (setup!)
        _   (gt/require-signing-with-missing-gpg! (:root env))
        r   (wt-run env {:impl (script-agent "cat >/dev/null; echo new > src/new.clj")} [step-impl])
        wt  (wt-path env "r1")]
    (is (= :success (:status r)))
    (is (= "N" (str/trim (gt/sh! wt "git" "log" "-1" "--format=%G?"))))
    (is (= ["src/new.clj"]
           (str/split-lines (gt/sh! wt "git" "show" "--name-only" "--format=" "HEAD"))))))

(deftest worktree-run-isolates-the-main-checkout
  (let [env  (setup!)
        head (str/trim (gt/sh! (:root env) "git" "rev-parse" "HEAD"))
        r    (wt-run env {:impl (script-agent "cat >/dev/null; echo new > src/new.clj")} [step-impl])
        wt   (wt-path env "r1")]
    (is (= :success (:status r)))
    (testing "the agent worked in the worktree; the main checkout is untouched"
      (is (= "new\n" (slurp (io/file wt "src/new.clj"))))
      (is (not (.exists (io/file (:root env) "src/new.clj"))))
      (is (str/blank? (gt/sh! (:root env) "git" "status" "--porcelain"))))
    (testing "it ran on a new branch, and the worktree is reported"
      (is (str/includes? (gt/sh! (:root env) "git" "branch" "--list" "switchfield/main/r1")
                         "switchfield/main/r1"))
      (is (= {:path wt :branch "switchfield/main/r1" :run-id "r1" :reused? false :base head}
             (:worktree r)))
      (is (= (:worktree r) (:worktree (header r)))))
    (testing "the main checkout's branch does not move; the run's branch gets one unsigned commit per stage"
      (is (= head (str/trim (gt/sh! (:root env) "git" "rev-parse" "HEAD"))))
      (is (= ["switchfield: stage 1 (impl) of run r1"]
             (str/split-lines (gt/sh! wt "git" "log" "--format=%s" (str head "..HEAD")))))
      (is (= "N" (str/trim (gt/sh! wt "git" "log" "-1" "--format=%G?"))) "not signed")
      (is (= ["src/new.clj"]
             (str/split-lines (gt/sh! wt "git" "show" "--name-only" "--format=" "HEAD")))
          "only what the stage changed"))
    (testing "setup order: the .gitignore is written before the baselines, so the first attempt is clean"
      (is (= [] (:violations (first (attempts r)))))
      (is (= ["worktrees/" "*/lock" "*/db/" "*/logs/"]
             (str/split-lines (slurp (io/file (:root env) ".switchfield/.gitignore"))))))))

(deftest state-gitignore-keeps-existing-lines
  (let [env (setup!)]
    (gt/put! (:root env) ".switchfield/.gitignore" "mine\nworktrees/\n")
    (wt-run env {:impl (script-agent "cat >/dev/null; true")} [step-impl])
    (is (= ["mine" "worktrees/" "*/lock" "*/db/" "*/logs/"]
           (str/split-lines (slurp (io/file (:root env) ".switchfield/.gitignore")))))))

(deftest dirty-checkout-is-a-problem-unless-allowed
  (let [agents {:impl (script-agent "cat >/dev/null; true")}]
    (testing "a tracked, uncommitted change stops the run before anything is created"
      (let [env (setup!)]
        (gt/put! (:root env) "src/a.clj" "dirty")
        (let [r (wt-run env agents [step-impl])]
          (is (= [:dirty-checkout] (problem-kinds r)))
          (is (= ["src/a.clj"] (:paths (first (:problems r)))))
          (is (not (.exists (io/file (wt-path env "r1"))))))))
    (testing "--allow-dirty only suppresses the check; agents still see HEAD"
      (let [env (setup!)]
        (gt/put! (:root env) "src/a.clj" "dirty")
        (let [r (wt-run env agents [step-impl] {:allow-dirty? true})]
          (is (= :success (:status r)))
          (is (= "a1" (slurp (io/file (wt-path env "r1") "src/a.clj")))))))
    (testing ".switchfield/ edits and untracked files are not dirty"
      (let [env (setup!)]
        (gt/put! (:root env) ".switchfield/main/p.md" "edited")
        (gt/put! (:root env) "untracked.txt" "x")
        (is (= :success (:status (wt-run env agents [step-impl]))))))))

(deftest worktree-setup-problems
  (let [agents {:impl (script-agent "cat >/dev/null; true")}]
    (testing "a branch that would collide with the worktrees directory"
      (is (some #{:reserved-branch-name}
                (problem-kinds (wt-run (setup!) agents [step-impl] {:branch "worktrees"})))))
    (testing "a directory that is not a registered worktree is never guessed at"
      (let [env (setup!)]
        (.mkdirs (io/file (wt-path env "r2")))
        (let [r (wt-run env agents [step-impl] {:run-id "r2"})]
          (is (= [:worktree-conflict] (problem-kinds r)))
          (is (= :unregistered-directory (:reason (first (:problems r))))))))
    (testing "a branch without its worktree"
      (let [env (setup!)]
        (gt/sh! (:root env) "git" "branch" "switchfield/main/r3")
        (is (= :branch-without-worktree
               (:reason (first (:problems (wt-run env agents [step-impl] {:run-id "r3"}))))))))
    (testing "a branch named switchfield blocks switchfield/<branch>/<id>, caught before git errors"
      (let [env (setup!)]
        (gt/sh! (:root env) "git" "branch" "switchfield")
        (let [r (wt-run env agents [step-impl])]
          (is (= [:worktree-conflict] (problem-kinds r)))
          (is (= :ref-conflict (:reason (first (:problems r))))))))))

(deftest runner-state-is-protected-and-restored
  (let [env (setup!)
        r   (wt-run env {:impl (script-agent "cat >/dev/null; echo junk > ../../main/runs/zzz.edn"
                                             :max-violation-retries 0)}
                    [step-impl])]
    (is (= :violations (:status r)))
    (is (= [:out-of-jurisdiction] (kinds r)))
    (is (= [".switchfield/main/runs/zzz.edn"] (map :path (:violations (first (attempts r))))))
    (is (not (.exists (io/file (:dir env) "runs/zzz.edn"))))
    (testing "the record survived the rollback"
      (is (= [:header :stage-start :step-log :attempt :terminal] (map :entry (entries r)))))))

(deftest a-write-to-the-main-checkout-is-rolled-back-and-retried
  (testing "the agent is told, and succeeds on the retry"
    (let [env (setup!)
          r   (wt-run env {:impl (script-agent (str "if cat | grep -q 'rolled back'; "
                                                    "then echo ok > src/ok.clj; "
                                                    "else echo x > ../../../notes.txt; fi")
                                               :max-violation-retries 2)}
                      [step-impl])]
      (is (= :success (:status r)))
      (is (= 2 (count (attempts r))))
      (is (= [{:violation :main-checkout-modified :path "notes.txt"}]
             (:violations (first (attempts r)))))
      (testing "only that path is removed from the main checkout, and a patch keeps it"
        (is (not (.exists (io/file (:root env) "notes.txt"))))
        (let [patch (first (filter #(str/ends-with? (str %) ".patch")
                                   (file-seq (io/file (:dir env) "logs"))))]
          (is (some? patch))
          (is (str/includes? (slurp patch) "notes.txt"))))))
  (testing "an agent that keeps doing it ends the run with violations after its retries"
    (let [env (setup!)
          r   (wt-run env {:impl (script-agent "cat >/dev/null; echo x > ../../../notes.txt"
                                               :max-violation-retries 1)}
                      [step-impl])]
      (is (= :violations (:status r)))
      (is (= 2 (count (attempts r))))
      (is (not (.exists (io/file (:root env) "notes.txt")))))))

(deftest the-shared-git-directory-is-watched-in-both-modes
  (doseq [[label run script]
          [["worktree" wt-run "cat >/dev/null; echo x > ../../../.git/hooks/pre-commit"]
           ["in place" run-it! "cat >/dev/null; echo x > .git/hooks/pre-commit"]]]
    (testing label
      (let [env (setup!)
            r   (run env {:impl (script-agent script :max-violation-retries 2)} [step-impl])]
        (is (= :violations (:status r)))
        (is (= 1 (count (attempts r))))
        (is (= [{:violation :git-dir-modified :path ".git/hooks/pre-commit"}]
               (:violations (first (attempts r)))))
        (is (.exists (io/file (:root env) ".git/hooks/pre-commit")) "never restored")))))

(deftest reserved-db-state-is-never-snapshotted-or-rolled-back
  (doseq [[label run script]
          [["worktree" wt-run (str "cat >/dev/null; mkdir -p ../../main/db/datahike; "
                                   "echo x > ../../main/db/datahike/scratch.txt; echo y > deps.edn")]
           ["in place" run-it! (str "cat >/dev/null; mkdir -p .switchfield/main/db/datahike; "
                                    "echo x > .switchfield/main/db/datahike/scratch.txt; echo y > deps.edn")]]]
    (testing label
      (let [env (setup!)
            r   (run env {:impl (script-agent script :max-violation-retries 0)} [step-impl])]
        (is (= :violations (:status r)))
        (testing "only the real violation is reported; db/ is invisible"
          (is (= [{:violation :out-of-jurisdiction :path "deps.edn"}]
                 (:violations (first (attempts r))))))
        (testing "the rollback left db/ alone"
          (is (= "x\n" (slurp (io/file (:dir env) "db/datahike/scratch.txt")))))))))

(deftest an-in-place-run-ignores-earlier-run-worktrees
  (let [env (setup!)]
    (is (= :success (:status (wt-run env {:impl (script-agent "cat >/dev/null; echo n > src/n.clj")}
                                     [step-impl]))))
    (let [r (run-it! env {:impl (script-agent "cat >/dev/null; echo m > src/m.clj")} [step-impl])]
      (is (= :success (:status r)))
      (is (= [] (:violations (first (attempts r))))))))

(defmacro ^:private agent-only
  "A harness/start stub for the agent's command; git still runs."
  [start [opts] & body]
  `(fn [argv# dir# & [o#]]
     (if (= "git" (first argv#))
       (~start argv# dir# (or o# {}))
       (let [~opts o#] ~@body))))

(defn- run-native! [env plugin prompt & {:keys [skills defined skill-flag]}]
  (run-it! env {} [step-impl]
           {:config {:plugin plugin}
            :timetable {:harnesses {:fake (cond-> {:command plugin :model {:parameter "-m"}}
                                            skill-flag (assoc :skill {:parameter "--skills" :plural true}))}
                        :agents {:impl (script-agent "m" :description prompt
                                                     :skills skills
                                                     :max-violation-retries 0)}
                        :skills defined
                        :prompts {:p {:path "p.md"}}
                        :pipelines {:dev {:steps [step-impl]}}}}))

(deftest retains-and-refreshes-native-agents
  (doseq [[plugin directory suffix] [["opencode" ".opencode" ".md"]
                                     ["kiro" ".kiro" ".json"]]]
    (let [{:keys [root] :as env} (setup!)
          profile (io/file root directory "agents" (str "switchfield-impl" suffix))
          other (io/file root directory "agents" (str "manual" suffix))
          start harness/start
          action (atom :ok)]
      (io/make-parents other)
      (spit other "manual profile")
      (with-redefs [harness/command-found? (constantly true)
                    harness/start
                    (fn [argv work-dir & [{:keys [stdin] :as options}]]
                      (if (= plugin (first argv))
                        (do
                          (is (= ["--agent" "switchfield-impl"] (vec (take-last 2 argv))))
                          (is (str/starts-with? stdin "PROMPT"))
                          (is (.isFile profile))
                          (when (= :tamper @action) (spit profile "changed by agent"))
                          (if (= :crash @action)
                            {:process :crashed :exit-code 1 :out "" :err "crash"}
                            {:process :ok :exit-code 0 :out "" :err ""}))
                        (start argv work-dir options)))]
        (let [result (run-native! env plugin "First instructions")]
          (is (= :success (:status result)))
          (is (= [] (:changed (first (attempts result)))))
          (is (str/includes? (slurp profile) "First instructions")))
        (reset! action :crash)
        (is (= :step-failed (:status (run-native! env plugin "Updated instructions"))))
        (is (str/includes? (slurp profile) "Updated instructions"))
        (reset! action :tamper)
        (is (= :violations (:status (run-native! env plugin "Restored instructions"))))
        (is (str/includes? (slurp profile) "Restored instructions"))
        (is (= "manual profile" (slurp other)))
        (is (= #{(.getName other) (.getName profile)}
               (set (.list (.getParentFile profile)))))))))

(deftest copies-skills-where-the-tool-finds-them
  (doseq [[plugin directory] [["opencode" ".opencode"] ["kiro" ".kiro"]]]
    (let [{:keys [root] :as env} (setup!)
          skill (io/file root directory "skills/acd")
          defined {:acd {:path "skills/acd"}}]
      (gt/put! root ".switchfield/main/skills/acd/SKILL.md" "first")
      (gt/put! root ".switchfield/main/skills/acd/refs/more.md" "nested")
      ;; Never launch the real tool: the fake harness is named after the plugin.
      (with-redefs [harness/command-found? (constantly true)
                    harness/start (fn [& _] {:process :ok :exit-code 0 :out "" :err ""})]
        (testing "the skill folder follows the profile into the work dir"
          (let [r (run-native! env plugin "I" :skills [:acd] :defined defined)]
            (is (= :success (:status r)))
            (is (= [] (:changed (first (attempts r)))))
            (is (= "first" (slurp (io/file skill "SKILL.md"))))
            (is (= "nested" (slurp (io/file skill "refs/more.md"))))))
        (testing "a later run refreshes it"
          (gt/put! root ".switchfield/main/skills/acd/SKILL.md" "second")
          (run-native! env plugin "I" :skills [:acd] :defined defined)
          (is (= "second" (slurp (io/file skill "SKILL.md")))))
        (testing "a skill with no folder is refused before anything runs"
          (let [r (run-native! env plugin "I" :skills [:missing] :defined {:missing {:path "skills/missing"}})]
            (is (= :problems (:status r)))
            (is (some #(= :missing-skill-folder (:problem %)) (:problems r)))))))))

(deftest rejects-symlinked-native-profile-paths
  (doseq [relative [".kiro" ".kiro/agents/switchfield-impl.json"]]
    (let [{:keys [root] :as env} (setup!)
          path (io/file root relative)
          target (io/file root "README.md")]
      (spit target "untouched")
      (io/make-parents path)
      (java.nio.file.Files/createSymbolicLink
       (.toPath path) (.toPath target)
       (make-array java.nio.file.attribute.FileAttribute 0))
      (let [result (with-redefs [harness/command-found? (constantly true)]
                     (run-native! env "kiro" "Instructions"))
            attempt (first (attempts result))]
        (is (= :step-failed (:status result)))
        (is (= :harness-error (:process attempt)))
        (is (str/includes? (:err attempt) "Cannot write agent profile"))
        (is (= "untouched" (slurp target)))))))

(deftest command-step
  (let [env (setup!)
        ok  {:command {:args ["sh" "-c" "echo hi > src/made.txt"] :artifact "src/made.txt"}}
        r   (run-it! env {:impl (script-agent "cat >/dev/null")} [ok])]
    (is (= :success (:status r)))
    (is (= "hi\n" (slurp (io/file (:root env) "src/made.txt"))) "runs in the work dir")
    (is (= [:command] (map :agent (attempts r)))))
  (testing "a non-zero exit fails the step and stops the run"
    (let [env (setup!)
          r   (run-it! env {} [{:command {:args ["sh" "-c" "exit 3"]}} {:command {:args ["true"]}}])]
      (is (= :step-failed (:status r)))
      (is (= 0 (:step r)))))
  (testing "zero exit without the declared artifact fails the step"
    (let [r (run-it! (setup!) {} [{:command {:args ["true"] :artifact "out.txt"}}])]
      (is (= :step-failed (:status r)))
      (is (= "out.txt" (:missing-artifact (first (attempts r)))))))
  (testing "a malformed command is a problem before anything runs"
    (let [r (run-it! (setup!) {} [{:command ["make" "test"]}])]
      (is (= [:bad-command] (map :problem (:problems r)))))))

(deftest verdict-redirect
  (let [impl (script-agent "cat >/dev/null; echo \"$@\" >> src/log; [ -f src/n ] && touch src/ok; touch src/n")
        gate (fn [cmd & [max]] {:command {:args ["sh" "-c" cmd]}
                                :redirect (cond-> {:agent :impl} max (assoc :max max))})]
    (testing "a failing command redirects to the earlier agent and replays forward"
      (let [r (run-it! (setup!) {:impl impl} [step-impl (gate "test -f src/ok")])]
        (is (= :success (:status r)))
        (is (= [:impl :command :impl :command] (map :agent (attempts r))))
        (is (= {:exit-code 1} (:verdict (second (attempts r)))))
        (is (some #(= {:entry :redirect :from 1 :to 0 :count 1 :findings [{:exit-code 1}]} %) (entries r)))
        (testing "each stage is recorded when it starts, before its attempts"
          (is (= [:header :stage-start :step-log :attempt :stage-start :step-log :attempt :redirect
                  :stage-start :step-log :attempt :stage-start :step-log :attempt :terminal]
                 (map :entry (entries r))))
          (is (= [[0] [1] [0] [1]] (map :steps (filter #(= :stage-start (:entry %)) (entries r))))))))
    (testing "the redirected agent is told the verdict"
      (let [r (run-it! (setup!) {:impl impl} [step-impl (gate "test -f src/ok")])]
        (is (str/includes? (str (:stdin (nth (attempts r) 2))) ":exit-code 1"))))
    (testing "redirects are bounded by :max"
      (let [r (run-it! (setup!) {:impl impl} [step-impl (gate "exit 1" 1)])]
        (is (= :review-failed (:status r)))
        (is (= 4 (count (attempts r))))))
    (testing "an agent verdict redirects with explicit keys or read-only defaults"
      (doseq [explicit? [true false]]
        (let [rev (cond-> (script-agent "cat >/dev/null; printf '```edn\\n{:findings [1]}\\n```\\n'" :writes ["docs/"])
                    (not explicit?) (dissoc :writes))
              r   (run-it! (setup!) {:impl impl :rev rev}
                           [step-impl (cond-> {:agent :rev :redirect {:agent :impl :max 1}}
                                        explicit? (assoc :verdict :findings))])]
          (is (= :review-failed (:status r)))
          (is (= [:impl :rev :impl :rev] (map :agent (attempts r)))))))
    (testing "without :redirect a failing command still fails the step"
      (let [r (run-it! (setup!) {:impl impl} [step-impl {:command {:args ["false"]}}])]
        (is (= :step-failed (:status r)))))))

(deftest command-capture
  (let [script "echo out; echo err >&2; exit 1"
        run   (fn [cmd] (run-it! (setup!) {} [{:command (merge {:args ["sh" "-c" script]} cmd)}]))
        a     (fn [r] (first (attempts r)))]
    (testing "the verdict of a failure carries the tail; the full log is saved"
      (let [e (a (run {:artifact :both :capture-max -4}))]
        (is (= {:exit-code 1 :output "err\n"} (:verdict e)))
        (is (= "out\nerr\n" (slurp (:log e))) "both streams, interleaved")))
    (testing "a positive :capture-max keeps the head"
      (is (= "out\n" (:output (:verdict (a (run {:artifact :both :capture-max 4})))))))
    (testing "one stream only"
      (is (= "err\n" (slurp (:log (a (run {:artifact :stderr})))))))
    (testing "success saves the log but leaves the verdict out"
      (let [e (a (run-it! (setup!) {} [{:command {:args ["echo" "hi"] :artifact :stdout}}]))]
        (is (nil? (:verdict e)))
        (is (= "hi\n" (slurp (:log e))))))
    (testing "without :capture nothing is saved"
      (is (nil? (:log (a (run {}))))))
    (testing "bad settings are problems"
      (is (= [:bad-artifact :bad-capture-max]
             (map :problem (:problems (run {:artifact :out :capture-max 0}))))))))

(deftest worktree-run-does-not-flag-the-runners-own-step-log
  (let [env (setup!)
        r   (wt-run env {} [{:command {:args ["echo" "hi"] :artifact :stdout}}])
        e   (first (attempts r))]
    (is (= :success (:status r)))
    (is (empty? (:violations e)))
    (is (= "hi\n" (slurp (:log e))) "the log survives")))

;; -- Structured events -----------------------------------------------------

(def events-config {:config {:plugin "fake-events"}})

(defn- echo-lines
  "A script that prints each event as a JSON line."
  [& events]
  (str "cat >/dev/null; "
       (str/join "; " (map #(str "printf '%s\\n' '" (json/write-str %) "'") events))))

(def finding-reply
  (str "```edn\n{:findings [{:problem \"p\" :evidence \"e\" :justification \"j\" "
       ":required-outcome \"o\"}]}\n```"))

(defn- run-events!
  [env script & {:as agent}]
  (run-it! env {:impl (apply script-agent script (mapcat identity agent))} [step-impl] events-config))

(deftest reply-comes-from-events
  (let [r (run-events! (setup!) (echo-lines {:type "text" :text finding-reply}) :expects :findings)
        a (first (attempts r))]
    (is (= :success (:status r)))
    (is (= finding-reply (:out a)))
    (is (empty? (:violations a)))))

(deftest record-names-the-live-files
  (let [line {:type "text" :text "hi"}
        r    (run-events! (setup!) (echo-lines line))
        es   (entries r)
        log  (first (filter #(= :step-log (:entry %)) es))]
    (is (= [:header :stage-start :step-log :attempt :terminal] (map :entry es)))
    (is (= {:step 0 :plugin "fake-events"} (select-keys log [:step :plugin])))
    (is (= (str (json/write-str line) "\n") (slurp (:out log))))
    (is (str/ends-with? (:err log) ".err"))))

(deftest unreadable-answer-fails-a-step-that-needs-it
  (let [r (run-events! (setup!) (echo-lines {:type "new"}) :expects :findings)
        a (first (attempts r))]
    (is (= :step-failed (:status r)))
    (is (= 1 (count (attempts r))))
    (is (= :harness-error (:process a)))
    (is (empty? (:violations a)))
    (is (re-find #"step-0\.\d+\.out" (:err a)))))

(deftest unreadable-answer-fails-a-redirect-step
  (let [r (run-it! (setup!) {:impl (script-agent (echo-lines {:type "new"}))}
                   [step-impl {:agent :impl :redirect {:agent :impl}}] events-config)
        a (last (attempts r))]
    (is (= :step-failed (:status r)))
    (is (= 1 (:step r)))
    (is (= :harness-error (:process a)))))

(deftest empty-answer-in-a-known-format-is-retried-as-malformed
  (let [r (run-events! (setup!) (echo-lines {:type "error" :text "no text"}) :expects :findings)]
    (is (= :violations (:status r)))
    (is (< 1 (count (attempts r))))
    (is (every? #(= :ok (:process %)) (attempts r)))
    (is (= [:malformed-output] (kinds r)))))

(deftest empty-answer-fails-a-redirect-step-without-expects
  (let [r (run-it! (setup!) {:impl (script-agent (echo-lines {:type "error" :text "no text"}))}
                   [step-impl {:agent :impl :redirect {:agent :impl}}] events-config)]
    (is (= :harness-error (:process (last (attempts r)))))))

(deftest in-place-runs-keep-their-logs-ignored
  (let [env (setup!)
        r   (run-it! env {:impl (script-agent "cat >/dev/null; echo new > src/new.clj")} [step-impl])]
    (is (= :success (:status r)))
    (is (= ["worktrees/" "*/lock" "*/db/" "*/logs/"]
           (str/split-lines (slurp (io/file (:root env) ".switchfield/.gitignore")))))
    (is (= ["src/new.clj"] (:changed (first (attempts r)))))))

(deftest non-string-error-text-does-not-crash-the-run
  (let [r (run-events! (setup!) (str (echo-lines {:type "error" :text {:code "bad key"}}) "; exit 1"))]
    (is (= :step-failed (:status r)))
    (is (str/includes? (:err (first (attempts r))) "bad key"))))

(deftest the-unreadable-note-leads-err
  (let [r (run-events! (setup!) (str (echo-lines {:type "new"}) "; echo noise >&2") :expects :findings)]
    (is (str/starts-with? (:err (first (attempts r))) "No reply could be read"))))

(deftest unreadable-answer-is-tolerated-elsewhere
  (is (= :success (:status (run-events! (setup!) (echo-lines {:type "new"}))))))

(deftest crash-keeps-the-error-event
  (let [r (run-events! (setup!) (str (echo-lines {:type "error" :text "bad key"}) "; exit 1"))]
    (is (= :step-failed (:status r)))
    (is (str/includes? (:err (first (attempts r))) "bad key"))))

(deftest unwritable-log-does-not-fail
  (let [env (setup!)
        _   (spit (io/file (:dir env) "logs") "in the way")
        r   (run-events! env (echo-lines {:type "text" :text "hi"}))
        a   (first (attempts r))]
    (is (= :success (:status r)))
    (is (= "hi" (:out a)))
    (is (:log-failed a))))

;; -- Concurrent steps ------------------------------------------------------

(defn- rendezvous-agent
  "An agent that touches its own marker in a directory outside the repository
  and waits (at most 10 s) for the partner's: it only succeeds when both run
  at the same time."
  [dir me partner]
  (script-agent (str "cat >/dev/null; touch " dir "/" me "; for i in $(seq 100); do "
                     "[ -f " dir "/" partner " ] && exit 0; sleep 0.1; done; exit 1")
                :writes []))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory "rv" (make-array java.nio.file.attribute.FileAttribute 0))))

(deftest concurrent-agents-run-at-the-same-time
  (let [d (temp-dir)
        r (run-it! (setup!) {:a (rendezvous-agent d "a" "b") :b (rendezvous-agent d "b" "a")}
                   [{:agent :a :concurrent true}
                    {:agent :b :concurrent true}])]
    (is (= :success (:status r)))
    (is (= [0 1] (map :step (attempts r))) "one attempt entry per member, in order")))

(deftest concurrent-agents-that-write-are-rejected
  (let [env (setup!)
        r   (run-it! env {:w (script-agent "true")}
                     [{:agent :w :concurrent true}
                      {:agent :w :concurrent true}])]
    (is (= [:concurrent-writes :concurrent-writes] (problem-kinds r)))
    (is (not (.exists (io/file (:root env) ".switchfield/main/runs"))) "nothing ran")))

(deftest a-write-by-a-concurrent-agent-rolls-the-whole-group-back
  (let [env (setup!)
        ro  {:harness :fake :prompt :p :writes [] :max-violation-retries 0}
        r   (run-it! env {:bad  (assoc ro :model "cat >/dev/null; mkdir -p src; echo x > src/x.clj")
                          :good (assoc ro :model "cat >/dev/null; true")}
                     [{:agent :bad :concurrent true}
                      {:agent :good :concurrent true}])]
    (is (= :violations (:status r)))
    (is (not (.exists (io/file (:root env) "src/x.clj"))) "rolled back")
    (testing "no write can be attributed, so every member carries the violation"
      (is (= [[{:violation :out-of-jurisdiction :path "src/x.clj"}]
              [{:violation :out-of-jurisdiction :path "src/x.clj"}]]
             (map :violations (attempts r)))))))

;; -- Resume -----------------------------------------------------------------
;; Datalevin owns execution state, git owns the work products: an unfinished run
;; is resumed after its state has been checked against the worktree.

(def three-steps [{:agent :a} {:agent :b} {:agent :c}])

(defn- three-agents
  "Stages a and b write a file each; c runs `c-script`."
  [c-script]
  {:a (script-agent "cat >/dev/null; echo a > a/file" :writes ["a/"])
   :b (script-agent "cat >/dev/null; echo b > b/file" :writes ["b/"])
   :c (script-agent c-script :writes ["c/"])})

(def fails-at-c "cat >/dev/null; echo partial > c/file; exit 3")
(def passes-at-c "cat >/dev/null; echo c > c/file")

(defn- latest-invocation
  "The entries the most recent invocation appended to the run record."
  [r]
  (->> (entries r) reverse (take-while #(not= :header (:entry %))) reverse
       (cons (last (filter #(= :header (:entry %)) (entries r))))))

(defn- dispatched
  "The step indexes the most recent invocation dispatched."
  [r]
  (->> (latest-invocation r) (filter #(= :attempt (:entry %))) (map :step) distinct))

(defn- review-agent [marker finding]
  (script-agent
   (str "cat >/dev/null; if [ -f " marker " ]; then "
        "printf '```edn\\n{:findings []}\\n```\\n'; else "
        "printf '```edn\\n{:findings [\"" finding "\"]}\\n```\\n'; fi")
   :writes []))

(defn- feedback-pipeline [mixed?]
  {:agents {:tw (script-agent
                 "input=$(cat); if printf '%s' \"$input\" | grep -q SECOND-ISSUE; then touch test/fixed; fi; true"
                 :writes ["test/"])
            :impl (script-agent
                   (str "input=$(cat); if printf '%s' \"$input\" | grep -q IMPL-ISSUE; then touch src/first; fi; "
                        "if printf '%s' \"$input\" | grep -q SECOND-ISSUE; then touch src/second; fi; true"))
            :r1 (review-agent "src/first" "IMPL-ISSUE")
            :r2 (review-agent (if mixed? "test/fixed" "src/second") "SECOND-ISSUE")}
   :steps [{:agent :tw} step-impl
           {:agent :r1 :concurrent true :verdict :findings :redirect {:agent :impl :max 1}}
           {:agent :r2 :concurrent true :verdict :findings
            :redirect {:agent (if mixed? :tw :impl) :max 1}}]})

(deftest concurrent-feedback-reaches-each-target-and-redirects-once
  (doseq [mixed? [false true]]
    (let [env (setup!) {:keys [agents steps]} (feedback-pipeline mixed?)
          r (run-it! env agents steps)
          at (vec (attempts r))
          saved (last (state/runs (saved-store (:dir env))))
          redirected-impl (first (filter #(and (= 1 (:step %))
                                               (str/includes? (:stdin %) "IMPL-ISSUE")) at))]
      (is (= :success (:status r)))
      (is (= (if mixed? [0 1 2 3 0 1 2 3] [0 1 2 3 1 2 3]) (mapv :step at)))
      (is (= {2 1 3 1} (get-in saved [:cursor :redirects])))
      (is (empty? (:feedback saved)))
      (is (str/includes? (:stdin redirected-impl) ":r1"))
      (if mixed?
        (let [tw (nth at 4)]
          (is (str/includes? (:stdin tw) "SECOND-ISSUE"))
          (is (not (str/includes? (:stdin tw) "IMPL-ISSUE"))))
        (is (str/includes? (:stdin redirected-impl) ":r2")))
      (is (= (not mixed?) (str/includes? (:stdin redirected-impl) "SECOND-ISSUE")))
      (is (every? #(= :succeeded (:interval/status %)) (:intervals saved))))))

(deftest concurrent-failure-preserves-results-without-a-partial-redirect
  (let [env (setup!) {:keys [agents steps]} (feedback-pipeline true)
        agents (assoc-in agents [:r2 :model] "cat >/dev/null; exit 3")
        r (run-it! env agents steps)
        saved (state/unfinished-run (saved-store (:dir env)))]
    (is (= :step-failed (:status r)))
    (is (= [0 1 2 3] (mapv :step (attempts r))))
    (is (not-any? #(= :redirect (:entry %)) (entries r)))
    (is (= ["IMPL-ISSUE"] (mapv :value (:feedback saved))))
    (is (= [:succeeded :failed] (mapv :interval/status (take-last 2 (:intervals saved)))))
    (testing "resume retains the existing whole-group replay boundary"
      (let [r2 (run-it! env (:agents (feedback-pipeline true)) steps)]
        (is (= :success (:status r2)))
        (is (= [2 3 0 1 2 3]
               (mapv :step (filter #(= :attempt (:entry %)) (latest-invocation r2)))))))))

(deftest every-reporting-reviewer-can-exhaust-its-own-limit
  (let [env (setup!) {:keys [agents steps]} (feedback-pipeline false)
        agents (assoc agents :r1 (review-agent "never-exists" "IMPL-ISSUE")
                             :r2 (review-agent "never-exists" "SECOND-ISSUE"))
        steps (assoc-in steps [2 :redirect :max] 3)
        r (run-it! env agents steps)
        saved (state/unfinished-run (saved-store (:dir env)))]
    (is (= :review-failed (:status r)))
    (is (= 3 (:step r)) "the later reporting reviewer exhausted its allowance")
    (is (= {2 1 3 1} (get-in saved [:cursor :redirects])))
    (is (= ["IMPL-ISSUE" "SECOND-ISSUE"] (mapv :value (:feedback saved))))))

(deftest feedback-is-attached-durably-before-launch-and-survives-failed-retries
  (let [env (setup!) {:keys [agents steps]} (feedback-pipeline false)
        launch harness/start
        fail? (atom true)
        received (atom [])
        r (with-redefs [harness/start
                        (fn [argv dir & [opts]]
                          (if (str/includes? (or (:stdin opts) "") "## Pending review findings")
                            (let [interval (last (:intervals (state/unfinished-run (saved-store (:dir env)))))]
                              (is (= :open (:interval/status interval)))
                              (is (= ["IMPL-ISSUE" "SECOND-ISSUE"]
                                     (mapv :value (:interval/findings interval))))
                              (swap! received conj (:interval/findings interval))
                              (if @fail?
                                {:process :crashed :exit-code 3 :out "" :err ""}
                                (launch argv dir opts)))
                            (launch argv dir opts)))]
            (run-it! env agents steps))]
    (is (= :step-failed (:status r)))
    (let [failed (state/unfinished-run (saved-store (:dir env)))
          failed-interval (last (:intervals failed))]
      (is (= :failed (:interval/status failed-interval)))
      (is (= (first @received) (:feedback failed)))
      (reset! fail? false)
      (let [r2 (run-it! env agents steps)
            saved (last (state/runs (saved-store (:dir env))))
            retry (first (filter #(> (:db/id %) (:db/id failed-interval)) (:intervals saved)))]
        (is (= :success (:status r2)))
        (is (= (:interval/findings failed-interval) (:interval/findings retry)))
        (is (empty? (:feedback saved)))))))

(deftest checkpoint-replay-restores-findings-acknowledged-after-the-checkpoint
  (let [env (setup!) {:keys [agents steps]} (feedback-pipeline false)
        commit state/record-stage!]
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"interrupted before stage commit"
         (with-redefs [state/record-stage!
                       (fn [dir eid stage cursor]
                         (if (seq (get-in stage [:entering :feedback]))
                           (throw (ex-info "interrupted before stage commit" {}))
                           (commit dir eid stage cursor)))]
           (run-it! env agents steps))))
    (let [interrupted (state/unfinished-run (saved-store (:dir env)))
          pending (get-in interrupted [:cursor :feedback])]
      (is (= 2 (count pending)))
      (is (empty? (:feedback interrupted)) "interval saved success before group checkpoint")
      (let [r (run-it! env agents steps)
            saved (last (state/runs (saved-store (:dir env))))
            replay (first (filter #(= :attempt (:entry %)) (latest-invocation r)))]
        (is (= :success (:status r)))
        (is (= 1 (:step replay)))
        (is (every? #(str/includes? (:stdin replay) %) ["IMPL-ISSUE" "SECOND-ISSUE"]))
        (is (empty? (:feedback saved)))
        (is (= 2 (count (filter #(= pending (:interval/findings %)) (:intervals saved)))))))))

(deftest interval-opening-failure-prevents-agent-launch
  (let [env (setup!)
        launched? (atom false)]
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"interval transaction failed"
         (with-redefs [state/open-interval! (fn [& _] (throw (ex-info "interval transaction failed" {})))
                       harness/start (let [start harness/start]
                                       (fn [argv dir & [opts]]
                                         (when (:stdin opts) (reset! launched? true))
                                         (start argv dir opts)))]
           (run-it! env {:impl (script-agent "cat >/dev/null")} [step-impl]))))
    (is (false? @launched?))))

(defn- resume-run [env agents & [extra]]
  (run-it! env agents three-steps (merge {:worktree? true} extra)))

(deftest resume-continues-at-the-first-incomplete-stage
  (let [env (setup!)
        r1  (resume-run env (three-agents fails-at-c))
        first-dispatched (dispatched r1)
        r2  (resume-run env (three-agents passes-at-c))
        wt  (:path (:worktree r2))]
    (testing "given a run interrupted after two completed stages"
      (is (= :step-failed (:status r1)))
      (is (= [0 1 2] first-dispatched)))
    (testing "when resumed, neither completed stage is redispatched"
      (is (= :success (:status r2)))
      (is (= [2] (dispatched r2))))
    (testing "each stage is one commit on the same base"
      (is (= (:base (:worktree r1)) (:base (:worktree r2))))
      (is (= 3 (count (str/split-lines
                       (gt/sh! (:path (:worktree r2)) "git" "log" "--format=%s"
                               (str (:base (:worktree r2)) "..HEAD")))))))
    (testing "the same run and worktree carry on, and the header says what was skipped"
      (is (= (:path (:worktree r1)) wt))
      (is (= (:record r1) (:record r2)))
      (is (= {:resumed? true :skipped-stages [0 1]}
             (select-keys (first (latest-invocation r2)) [:resumed? :skipped-stages]))))
    (testing "the work products are the completed stages' plus the resumed stage's"
      (is (= ["a\n" "b\n" "c\n"] (map #(slurp (io/file wt % "file")) ["a" "b" "c"]))))))

(defn- file-in [r dir] (io/file (:path (:worktree r)) dir "file"))

(deftest resume-rolls-the-work-dir-back-to-the-last-kept-stage
  (let [env (setup!)
        r1  (resume-run env (three-agents fails-at-c))
        _   (is (= "partial\n" (slurp (file-in r1 "c"))) "the failed stage left partial edits")
        r2  (resume-run env (three-agents "cat >/dev/null; test ! -e c/file && echo clean > c/done"))]
    (is (= :success (:status r2)))
    (is (= "clean\n" (slurp (io/file (:path (:worktree r2)) "c/done"))) "stage c saw the tree as stage b left it")
    (is (= "a\n" (slurp (file-in r2 "a"))))))

(deftest resume-redispatches-a-stage-whose-output-was-touched-or-inputs-changed
  (testing "a changed agent definition re-runs that stage and the ones after it"
    (let [env (setup!)
          _   (resume-run env (three-agents fails-at-c))
          r2  (resume-run env (assoc (three-agents passes-at-c)
                                     :b (script-agent "cat >/dev/null; echo b2 > b/file" :writes ["b/"])))]
      (is (= :success (:status r2)))
      (is (= [1 2] (dispatched r2)))
      (is (= [0] (:skipped-stages (first (latest-invocation r2)))))
      (is (= "b2\n" (slurp (file-in r2 "b"))))))
  (testing "a changed prompt re-runs everything"
    (let [env (setup!)
          _   (resume-run env (three-agents fails-at-c))
          _   (gt/put! (:root env) ".switchfield/main/p.md" "NEW PROMPT")
          r2  (resume-run env (three-agents passes-at-c))]
      (is (= [0 1 2] (dispatched r2)))
      (is (= [] (:skipped-stages (first (latest-invocation r2))))))))

(deftest a-successful-run-is-not-resumed
  (let [env (setup!)
        r1  (resume-run env (three-agents passes-at-c))
        r2  (resume-run env (three-agents passes-at-c))]
    (is (= :success (:status r1)))
    (is (= :success (:status r2)))
    (is (not= (:path (:worktree r1)) (:path (:worktree r2))))
    (is (not (:resumed? (first (latest-invocation r2)))))))

(deftest a-crash-between-a-finished-stage-and-its-commit-loses-neither-fact
  (let [env   (setup!)
        calls (atom 0)
        real  state/record-stage!]
    (with-redefs [state/record-stage! (fn [& args]
                                        (if (= 2 (swap! calls inc))
                                          (throw (ex-info "crash" {}))
                                          (apply real args)))]
      (is (thrown? clojure.lang.ExceptionInfo (resume-run env (three-agents passes-at-c)))))
    (let [saved (state/unfinished-run (saved-store (:dir env)))]
      (is (= [0] (map :group (:stages saved))) "only the committed stage is recorded")
      (is (= 1 (:g (:cursor saved))) "and the cursor is exactly past it"))
    (let [r (resume-run env (three-agents passes-at-c))]
      (is (= :success (:status r)))
      (is (= [1 2] (dispatched r))))))

(deftest restart-starts-over-cleans-the-work-dir-and-keeps-the-history
  (let [env (setup!)
        r1  (resume-run env (three-agents fails-at-c))
        _   (gt/put! (:root env) "keep-me.txt" "main checkout")
        _   (spit (io/file (:path (:worktree r1)) "untracked.txt") "mine")
        r2  (resume-run env (three-agents passes-at-c) {:restart? true})]
    (is (= :success (:status r2)))
    (testing "every stage runs again, in the same worktree"
      (is (= [0 1 2] (dispatched r2)))
      (is (= (:path (:worktree r1)) (:path (:worktree r2)))))
    (testing "uncommitted work in the pipeline's work dir is gone; the main checkout is untouched"
      (is (not (.exists (io/file (:path (:worktree r2)) "untracked.txt"))))
      (is (= "main checkout" (slurp (io/file (:root env) "keep-me.txt")))))
    (testing "the branch went back to its base, so each stage is committed once"
      (is (= (:base (:worktree r1)) (:base (:worktree r2))))
      (let [subjects (str/split-lines (gt/sh! (:path (:worktree r2)) "git" "log" "--format=%s"
                                              (str (:base (:worktree r2)) "..HEAD")))]
        (is (= 3 (count subjects)))
        (is (= 3 (count (distinct subjects))))))
    (testing "the header says so, and the earlier run's history is still in Datalevin"
      (is (= {:restarted? true :generation 1}
             (select-keys (first (latest-invocation r2)) [:restarted? :generation])))
      (is (= [[0 :superseded 2] [1 :success 3]]
             (map (juxt :generation :status (comp count :stages)) (state/runs (saved-store (:dir env)))))))))

(deftest restart-without-an-unfinished-run-is-an-ordinary-run
  (let [env (setup!)
        r   (resume-run env (three-agents passes-at-c) {:restart? true})]
    (is (= :success (:status r)))
    (is (= [0 1 2] (dispatched r)))
    (is (not (:restarted? (first (latest-invocation r)))))))

(deftest an-unfinished-run-of-the-other-mode-must-be-restarted
  (let [env (setup!)
        _   (resume-run env (three-agents fails-at-c))
        r   (run-it! env (three-agents passes-at-c) three-steps {:worktree? false})]
    (is (= [:run-mode-mismatch] (problem-kinds r)))
    (is (= :success (:status (run-it! env (three-agents passes-at-c) three-steps
                                      {:worktree? false :restart? true}))))))

;; -- Stopping -----------------------------------------------------------

(defn- request-stop
  "Shell that asks the run to stop, then hangs until it is killed."
  [{:keys [dir]}]
  (str "mkdir -p " dir "/logs; touch " dir "/logs/stop; sleep 30"))

(defn- run-within!
  "run-it!, failing instead of hanging when the run does not stop."
  [& args]
  (deref (future (apply run-it! args)) 15000 :hung))

(defn- record-entries [{:keys [dir]}]
  (->> (.listFiles (io/file dir "runs"))
       (mapcat #(str/split-lines (slurp %)))
       (map edn/read-string)))

(defn- released? [{:keys [dir]}]
  (and (not (.exists (io/file dir "lock")))
       (not (.exists (sut/stop-file dir)))))

(deftest a-stop-file-stops-the-run
  (let [env (setup!)
        r   (run-within! env {:impl (script-agent (str "cat >/dev/null; " (request-stop env)))} [step-impl])]
    (is (= :stopped (:status r)))
    (is (released? env))
    (is (not-any? (comp #{:attempt :terminal} :entry) (record-entries env)))))

(deftest a-leftover-stop-file-does-not-stop-the-next-run
  (let [env (setup!)]
    (gt/put! (:root env) ".switchfield/main/logs/stop" "")
    (is (= :success (:status (run-within! env {:impl (script-agent "cat >/dev/null; echo x > src/x")}
                                          [step-impl]))))))

(deftest stopping-concurrent-steps-kills-every-agent
  (let [env  (setup!)
        late (str (:root env) ".late")
        r    (run-within! env
                          {:impl  (script-agent (str "cat >/dev/null; sleep 1; " (request-stop env)) :writes [])
                           :other (script-agent (str "cat >/dev/null; (sleep 3; touch " late ") & wait")
                                                :writes [])}
                          [step-impl {:agent :other :concurrent true}])]
    (is (= :stopped (:status r)))
    (Thread/sleep 3000)
    (is (not (.exists (io/file late))))))

(deftest a-stopped-run-resumes
  (let [env    (setup!)
        once   (str (:root env) ".once")
        agents {:tw   (script-agent "cat >/dev/null; echo run >> src/count")
                :impl (script-agent (str "cat >/dev/null; if [ ! -f " once " ]; then touch " once "; "
                                         (request-stop env) "; fi"))}]
    (is (= :stopped (:status (run-within! env agents [step-tw step-impl]))))
    (let [r (run-within! env agents [step-tw step-impl])]
      (is (= :success (:status r)))
      (is (some :resumed? (entries r)))
      (is (= "run\n" (slurp (io/file (:root env) "src/count")))))))

(deftest work-finished-as-a-stop-arrives-is-not-recorded
  ;; an agent that handles Ctrl+C and exits 0 may be only half done
  (let [env (setup!)
        r   (run-within! env {:impl (script-agent (str "cat >/dev/null; echo partial > src/a; mkdir -p "
                                                       (:dir env) "/logs; touch " (:dir env) "/logs/stop"))}
                         [step-impl])]
    (is (= :stopped (:status r)))
    (is (not-any? (comp #{:attempt} :entry) (record-entries env)))))

(deftest a-stop-between-stages-keeps-the-finished-one-and-starts-nothing-more
  (let [env    (setup!)
        marker (str (:root env) ".second")
        record-stage! state/record-stage!
        r      (with-redefs [state/record-stage! (fn [& args]
                                                   (apply record-stage! args)
                                                   (gt/put! (:root env) ".switchfield/main/logs/stop" ""))]
                 (run-within! env
                              {:tw   (script-agent "cat >/dev/null")
                               :impl (script-agent (str "cat >/dev/null; touch " marker))}
                              [step-tw step-impl]))]
    (is (= :stopped (:status r)))
    (is (= [0] (map :step (filter #(= :attempt (:entry %)) (record-entries env)))))
    (is (not (.exists (io/file marker))))))

(deftest resume-after-a-stop-keeps-redirect-findings
  (let [env    (setup!)
        m      (str (:root env) ".m")
        agents {:impl (script-agent (str "cat >/dev/null; if [ ! -f " m ".1 ]; then touch " m ".1; "
                                         "elif [ ! -f " m ".2 ]; then touch " m ".2; " (request-stop env) "; "
                                         "else touch " m ".fixed; fi"))
                :rev  (script-agent
                       (str "cat >/dev/null; if [ -f " m ".fixed ]; then "
                            "printf '```edn\\n{:findings []}\\n```\\n'; else "
                            "printf '```edn\\n{:findings [{:problem \"FIX-ME\" :evidence \"e\" "
                            ":justification \"j\" :required-outcome \"o\"}]}\\n```\\n'; fi")
                       :writes [] :expects :findings)}
        steps  [step-impl {:agent :rev :redirect {:agent :impl :max 2}}]]
    (is (= :stopped (:status (run-within! env agents steps))))
    (let [r (run-within! env agents steps)]
      (is (= :success (:status r)))
      (is (some #(and (= :attempt (:entry %)) (= 0 (:step %)) (str/includes? (:stdin %) "FIX-ME"))
                (drop-while #(not (:resumed? %)) (entries r)))))))

(deftest run-refuses-an-unready-pipeline
  (let [env (setup!)
        r (run-it! env
                   {:a {:harness :ghost :prompt :p :model "true" :writes ["src/"]}
                    :b {:harness :fake :prompt :p :model "true" :writes ["src/"] :skills [:gone]}}
                   [{:agent :a} {:agent :b}])]
    (is (= :problems (:status r)))
    (is (= #{:harness-not-found :unknown-skill}
           (set (keep (comp #{:harness-not-found :unknown-skill} :problem) (:problems r))))
        "every problem is listed at once")
    (is (not (.exists (io/file (:dir env) "runs"))) "nothing ran")))

(deftest readiness-facts-test
  (let [{:keys [root dir]} (setup!)
        _ (gt/put! root ".switchfield/main/skills/good/SKILL.md" "S")
        _ (gt/put! root ".switchfield/main/skills/empty/other.md" "x")
        tool (io/file root "tool")
        _ (spit tool "#!/bin/sh\n")
        _ (.setExecutable tool true)
        tt {:skills {:good {:path "skills/good"} :empty {:path "skills/empty"}}
            :harnesses {:rel {:command "./tool"} :no {:command "/definitely/not/here"}}
            :agents {:a {:harness :rel :skills [:good :empty]} :b {:harness :no}}
            :pipelines {:dev {:steps [{:agent :a} {:agent :b}]}}}]
    (is (= {:skill-folders {:good true :empty false}
            :programs {:rel true :no false}}
           (sut/readiness-facts root [dir] tt :dev)))))

(deftest skills-are-copied-before-the-agent-runs
  (doseq [plugin ["codex" "crush"]]
    (let [{:keys [root] :as env} (setup!)
          skill (io/file root ".agents/skills/team/review/SKILL.md")
          seen (atom nil)
          start harness/start]
      (gt/put! root ".switchfield/main/skills/review/SKILL.md" "REVIEW")
      (with-redefs [harness/command-found? (constantly true)
                    harness/start (agent-only start [_]
                                    (reset! seen (when (.exists skill) (slurp skill)))
                                    {:process :ok :exit-code 0 :out "" :err ""})]
        (let [r (run-native! env plugin "I" :skills [:team/review]
                             :defined {:team/review {:path "skills/review"}})]
          (is (= :success (:status r)) plugin)
          (is (= "REVIEW" @seen) plugin))))))

(deftest a-tracked-skill-folder-is-not-a-violation
  (let [{:keys [root] :as env} (setup!)
        git! #(clojure.java.shell/sh "git" "-C" root "-c" "commit.gpgsign=false" %1 %2 %3)
        start harness/start]
    (gt/put! root ".agents/skills/acd/SKILL.md" "committed")
    (git! "add" ".agents" "--")
    (git! "commit" "-qm" "skill")
    (gt/put! root ".switchfield/main/skills/acd/SKILL.md" "from switchfield")
    (with-redefs [harness/command-found? (constantly true)
                  harness/start (agent-only start [_]
                                  {:process :ok :exit-code 0 :out "" :err ""})]
      (let [r (run-native! env "codex" "I" :skills [:acd] :defined {:acd {:path "skills/acd"}})]
        (is (= :success (:status r)))
        (is (= [] (:violations (first (attempts r)))))
        (is (= "from switchfield" (slurp (io/file root ".agents/skills/acd/SKILL.md"))))))))

(deftest skill-home-test
  (let [decl {:home-env "HERMES_HOME" :home ".hermes"}]
    (is (= "/h" (sut/skill-home {"HERMES_HOME" "/h"} decl [])))
    (is (= (str (System/getProperty "user.home") "/.hermes") (sut/skill-home {} decl [])))))

(deftest hermes-skills-last-only-as-long-as-the-run
  (doseq [[outcome status] [[{:process :ok :exit-code 0 :out "" :err ""} :success]
                            [{:process :crashed :exit-code 1 :out "" :err ""} :step-failed]
                            [:stop :stopped]]]
    (let [{:keys [root dir] :as env} (setup!)
          home (str root "-hermes")
          skills (io/file home "skills")
          during (atom nil)
          start harness/start]
      (gt/put! root ".switchfield/main/skills/acd/SKILL.md" "ACD")
      (gt/put! home "skills/switchfield/other-run/x/SKILL.md" "other")
      (gt/put! home "skills/mine/SKILL.md" "mine")
      (with-redefs [sut/environment (fn [] {"HERMES_HOME" home})
                    harness/command-found? (constantly true)
                    harness/start
                    (agent-only start [{:keys [stop]}]
                      (reset! during (->> (.listFiles (io/file skills "switchfield"))
                                          (remove #(= "other-run" (.getName %)))
                                          (map #(slurp (io/file % "acd/SKILL.md")))
                                          first))
                      (if (= :stop outcome)
                        (do (harness/stop! stop) {:process :ok :exit-code 0 :out "" :err ""})
                        outcome))]
        (let [r (run-native! env "hermes" "I" :skills [:acd] :defined {:acd {:path "skills/acd"}}
                             :skill-flag true)]
          (is (= status (:status r)))
          (is (= "ACD" @during) "copied before the agent ran")
          (is (= ["other-run"] (vec (.list (io/file skills "switchfield")))))
          (is (.exists (io/file skills "mine/SKILL.md"))))))))

(defn- link! [link target]
  (io/make-parents (io/file link))
  (java.nio.file.Files/createSymbolicLink
   (.toPath (io/file link)) (.toPath (io/file target))
   (make-array java.nio.file.attribute.FileAttribute 0)))

(deftest hermes-home-follows-the-profile
  (let [root (str (.getParent (io/file (:root (setup!)) "x")) "-home")
        decl {:home-env "HERMES_HOME" :home ".hermes" :directory ["skills" "switchfield"]
              :profile-flags #{"-p" "--profile"} :active-profile "active_profile"}
        env {"HERMES_HOME" root}
        home #(sut/skill-home %1 decl %2)]
    (is (= root (home env [])))
    (gt/put! root "active_profile" "work\n")
    (is (= (str root "/profiles/work") (home env ["hermes" "chat"])) "sticky profile")
    (is (= (str root "/profiles/other") (home env ["hermes" "-p" "other"])))
    (is (= (str root "/profiles/other") (home env ["hermes" "--profile=other"])))
    (is (= root (home env ["hermes" "--profile" "default"])))
    (is (= (str root "/profiles/mine") (home {"HERMES_HOME" (str root "/profiles/mine")} []))
        "a profile directory is already the home")))

(deftest hermes-profile-skills-are-copied-and-removed
  (let [{:keys [root] :as env} (setup!)
        home (str root "-hermes")
        copied (io/file home "profiles/work/skills/switchfield")
        during (atom nil)
        start harness/start]
    (gt/put! root ".switchfield/main/skills/review/SKILL.md" "R")
    (gt/put! home "active_profile" "work")
    (with-redefs [sut/environment (fn [] {"HERMES_HOME" home})
                  harness/command-found? (constantly true)
                  harness/start (agent-only start [_]
                                  (reset! during (some-> (first (.listFiles copied))
                                                         (io/file "team/review/SKILL.md")
                                                         slurp))
                                  {:process :ok :exit-code 0 :out "" :err ""})]
      (let [r (run-native! env "hermes" "I" :skills [:team/review]
                           :defined {:team/review {:path "skills/review"}} :skill-flag true)]
        (is (= :success (:status r)))
        (is (= "R" @during))
        (is (empty? (.list copied)))))))

(deftest a-symlinked-skill-folder-is-copied-whole
  (let [{:keys [root] :as env} (setup!)
        start harness/start]
    (gt/put! root ".switchfield/shared/acd/SKILL.md" "linked")
    (link! (str root "/.switchfield/main/skills/acd") (str root "/.switchfield/shared/acd"))
    (with-redefs [harness/command-found? (constantly true)
                  harness/start (agent-only start [_] {:process :ok :exit-code 0 :out "" :err ""})]
      (is (= :success (:status (run-native! env "codex" "I" :skills [:acd]
                                            :defined {:acd {:path "skills/acd"}}))))
      (is (= "linked" (slurp (io/file root ".agents/skills/acd/SKILL.md")))))))

(deftest skills-are-not-copied-through-a-link
  (doseq [link [".agents" ".agents/skills/acd"]]
    (let [{:keys [root] :as env} (setup!)
          outside (str root "-outside")
          start harness/start
          precious (io/file outside (if (= link ".agents") "skills/acd/SKILL.md" "SKILL.md"))]
      (io/make-parents precious)
      (spit precious "precious")
      (link! (str root "/" link) outside)
      (gt/put! root ".switchfield/main/skills/acd/SKILL.md" "new")
      (with-redefs [harness/command-found? (constantly true)
                    harness/start (agent-only start [_] {:process :ok :exit-code 0 :out "" :err ""})]
        (let [r (run-native! env "codex" "I" :skills [:acd] :defined {:acd {:path "skills/acd"}})]
          (is (= :step-failed (:status r)) link)
          (is (= "precious" (slurp precious)) link))))))

(deftest legacy-db-refuses-before-lock-or-dispatch
  (let [env (setup!)
        legacy (io/file (:dir env) "db" "data.mdb")]
    (io/make-parents legacy)
    (spit legacy "d")
    (let [e (try (run-it! env {:impl (script-agent "echo ran > ran.txt")} [step-impl])
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= :legacy-state-detected (:kind (ex-data e))))
      (is (= "d" (slurp legacy)))
      (is (not (.exists (io/file (:dir env) "lock"))) "no run lock taken")
      (is (not (.exists (io/file (:root env) "ran.txt"))) "nothing dispatched"))))
