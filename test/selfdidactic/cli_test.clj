(ns selfdidactic.cli-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.cli :as sut]
            [selfdidactic.config :as config]
            [selfdidactic.git :as git]
            [selfdidactic.harness :as harness]
            [selfdidactic.ui.server :as server]
            [selfdidactic.version :as version])
  (:import [java.io StringWriter]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files OpenOption]
           [java.nio.file.attribute FileAttribute]))

(def expected-help
  (str "Usage: switchfield [options]\n\n"
       "Options:\n"
       "  -h, --help             Show this help\n"
       "  -v, --version          Show program version\n"
       "  -s, --spec PATH        Path to a Markdown or Org specification document\n"
       "  -c, --config PATH      path to toml config file\n"
       "      --validate         validate configuration and print it in edn format\n"
       "      --pipeline NAME    run the named pipeline from the branch's timetable\n"
       "      --generate-agents  with --pipeline: write the pipeline's agent profile files to the current directory, without running\n"
       "      --existing MODE    with --generate-agents: overwrite (default), skip, or ask about each existing agent file\n"
       "      --force-unlock     clear a stale run lock before running\n"
       "      --[no-]worktree    run in a new git worktree (the default), or in place\n"
       "      --restart          DESTRUCTIVE: discard the unfinished run's progress and the uncommitted work in its working tree, and start over from the first step (history is kept)\n"
       "      --allow-dirty      start although the checkout has uncommitted changes\n"
       "      --no-progress      no progress line on the terminal (log output is unchanged)\n"
       "      --headless         serve the web UI on 127.0.0.1 and block without opening a desktop window\n"
       "      --port PORT        with --headless: the port to listen on (default 7777)\n"))

(def expected-version (str "switchfield " version/program-version "\n"))

(defn run-cli
  [args]
  (let [stdout (StringWriter.)
        stderr (StringWriter.)
        exit-code (binding [*out* stdout
                            *err* stderr]
                    (sut/run-cli! args))]
    {:exit-code exit-code
     :stdout (str stdout)
     :stderr (str stderr)}))

(defn temp-spec
  [suffix contents]
  (let [path (Files/createTempFile "switchfield-test-" suffix
                                   (make-array FileAttribute 0))]
    (Files/writeString path contents StandardCharsets/UTF_8
                       (make-array OpenOption 0))
    path))

(defn assert-usage-error
  [args reason]
  (let [{:keys [exit-code stdout stderr]} (run-cli args)]
    (is (= 2 exit-code))
    (is (= "" stdout))
    (is (str/includes? stderr reason))
    (is (str/includes? stderr expected-help))))

(defn assert-specification-error
  [path reason]
  (let [{:keys [exit-code stdout stderr]} (run-cli ["--validate" "--spec" path])]
    (is (= 1 exit-code))
    (is (= "" stdout))
    (is (str/includes? stderr path))
    (is (str/includes? stderr "(from --spec)"))
    (is (str/includes? stderr reason))
    (is (not (str/includes? stderr "Usage:")))
    (is (not (str/includes? stderr "Exception")))))

(deftest program-version-is-shared
  (with-redefs [version/program-version "9.8.7-test"]
    (is (= {:exit-code 0 :stdout "switchfield 9.8.7-test\n" :stderr ""}
           (run-cli ["--version"])))))

(deftest help-and-version-output
  (doseq [args [["-h"] ["--help"]]]
    (testing (str "help arguments " (pr-str args))
      (is (= {:exit-code 0
              :stdout expected-help
              :stderr ""}
             (run-cli args)))))
  (doseq [args [["-v"] ["--version"]]]
    (testing (str "version arguments " (pr-str args))
      (is (= {:exit-code 0
              :stdout expected-version
              :stderr ""}
             (run-cli args))))))

(deftest informational-options-take-precedence
  (with-redefs [sut/load-specification!
                (fn [_]
                  (throw (AssertionError. "specification should not be read")))]
    (doseq [args [["--version" "--help"]
                  ["--unknown" "--help"]
                  ["--spec" "--help"]
                  ["--help" "--spec" "/definitely/missing.md"]
                  ["--help=garbage" "--help"]
                  ["-hv"]]]
      (testing (str "help wins for " (pr-str args))
        (is (= {:exit-code 0
                :stdout expected-help
                :stderr ""}
               (run-cli args)))))
    (doseq [args [["--unknown" "--version"]
                  ["--spec" "--version"]
                  ["--version" "--spec" "/definitely/missing.md"]
                  ["--help=garbage" "--version"]]]
      (testing (str "version wins for " (pr-str args))
        (is (= {:exit-code 0
                :stdout expected-version
                :stderr ""}
               (run-cli args)))))))

(deftest parses-short-and-long-spec-options
  (doseq [[args path] [[["-s" "example.md"] "example.md"]
                       [["--spec" "example.org"] "example.org"]
                       [["--spec=example.markdown"] "example.markdown"]]]
    (is (= {:spec path} (:overrides (sut/parse-command args))))))

(deftest reports-command-line-errors
  (assert-usage-error ["--wat"] "Unknown option: \"--wat\"")
  (assert-usage-error ["--spec"]
                      "Missing required argument for \"--spec PATH\"")
  (assert-usage-error ["-s"]
                      "Missing required argument for \"-s PATH\"")
  (assert-usage-error ["--spec="]
                      "Option --spec requires a non-blank path.")
  (assert-usage-error ["-s" "   "]
                      "Option --spec requires a non-blank path.")
  (assert-usage-error ["--help=garbage"]
                      "Option --help does not accept a value.")
  (assert-usage-error ["--version=garbage"]
                      "Option --version does not accept a value.")
  (assert-usage-error ["doc.md"] "Unexpected argument(s): doc.md")
  (assert-usage-error ["-s" "a.md" "extra"]
                      "Unexpected argument(s): extra")
  (assert-usage-error ["--" "--help"]
                      "Unexpected argument(s): --help")
  (assert-usage-error ["-s" "/missing-a.md"
                       "--spec" "/missing-b.org"]
                      "Option --spec may be specified only once.")
  (assert-usage-error ["-s" "/same.md" "-s" "/same.md"]
                      "Option --spec may be specified only once."))

(deftest recognizes-supported-formats
  (doseq [[path format] [["spec.md" :markdown]
                         ["spec.markdown" :markdown]
                         ["spec.org" :org]
                         ["SPEC.MD" :markdown]
                         ["SPEC.MARKDOWN" :markdown]
                         ["SPEC.ORG" :org]]]
    (is (= format (sut/specification-format path))))
  (is (nil? (sut/specification-format "spec.txt"))))

(deftest loads-supported-specifications-and-succeeds-silently
  (let [contents "# Héllø λ\nSecond line\n"]
    (doseq [[suffix format] [[".md" :markdown]
                             [".markdown" :markdown]
                             [".org" :org]
                             [".MD" :markdown]
                             [".ORG" :org]]]
      (let [path (temp-spec suffix contents)
            path-string (str path)]
        (try
          (is (= {:path path-string
                  :format format
                  :contents contents}
                 (sut/load-specification! path-string)))
          (is (= {:exit-code 0
                  :stdout (str (pr-str (assoc (config/load-config! nil) :spec path-string)) "\n")
                  :stderr ""}
                 (run-cli ["--validate" "--spec" path-string])))
          (finally
            (Files/deleteIfExists path)))))))

(deftest empty-specification-is-valid
  (let [path (temp-spec ".md" "")]
    (try
      (is (= "" (:contents (sut/load-specification! (str path)))))
      (is (= {:exit-code 0
              :stdout (str (pr-str (assoc (config/load-config! nil) :spec (str path))) "\n")
              :stderr ""}
             (run-cli ["--validate" "-s" (str path)])))
      (finally
        (Files/deleteIfExists path)))))

(deftest reports-specification-errors
  (testing "unsupported extension"
    (let [path (temp-spec ".txt" "plain text")]
      (try
        (assert-specification-error (str path) "unsupported format")
        (finally
          (Files/deleteIfExists path)))))
  (testing "missing file"
    (let [path (temp-spec ".md" "soon deleted")]
      (Files/deleteIfExists path)
      (try
        (assert-specification-error (str path)
                                    "path is not a readable regular file")
        (finally
          (Files/deleteIfExists path)))))
  (testing "directory instead of a regular file"
    (let [root (Files/createTempDirectory "switchfield-test-"
                                          (make-array FileAttribute 0))
          directory (Files/createDirectory (.resolve root "spec.org")
                                           (make-array FileAttribute 0))]
      (try
        (assert-specification-error (str directory)
                                    "path is not a readable regular file")
        (finally
          (Files/deleteIfExists directory)
          (Files/deleteIfExists root))))))

;; resolve-command decision table: first matching row wins, top to bottom.

(def ^:private complete {:spec "a.md"})

(defn- run-command
  [overrides & {:keys [validate?]}]
  {:kind :run :usage "USAGE"
   :validate? (boolean validate?) :config-path nil :overrides overrides})

(deftest resolve-command-decision-table
  (testing "1. missing keys + --validate"
    (let [r (sut/resolve-command (run-command {} :validate? true) {})]
      (is (= :missing-keys (:kind r)))
      (is (str/includes? (:message r) "spec: --spec or `spec` in the config file"))))
  (testing "3. missing keys + other args"
    (let [r (sut/resolve-command (run-command {}) {})]
      (is (= :usage-error (:kind r)))
      (is (str/includes? (first (:errors r)) "Missing required configuration"))))
  (testing "4. complete + --validate, spec from file or CLI"
    (is (= {:kind :validate :config complete :path "a.md"
            :source "resource switchfield.toml"}
           (sut/resolve-command (run-command {} :validate? true) complete)))
    (is (= {:kind :validate :config {:spec "b.md"} :path "b.md"
            :source "--spec"}
           (sut/resolve-command (run-command {:spec "b.md"} :validate? true)
                                complete))))
  (testing "5. complete config shows, from file or CLI"
    (is (= {:kind :show :config complete}
           (sut/resolve-command (run-command {}) complete)))
    (is (= {:kind :show :config complete}
           (sut/resolve-command (run-command {:spec "a.md"}) {})))
    (is (= {:kind :show :config {:spec "b.md"}}
           (sut/resolve-command (run-command {:spec "b.md"}) complete)))))

(deftest run-cli-end-to-end
  (testing "--validate + empty config errors with exit 1"
    (with-redefs [config/load-config! (constantly {})]
      (let [{:keys [exit-code stderr]} (run-cli ["--validate"])]
        (is (= 1 exit-code))
        (is (str/includes? stderr "--spec")))))
  (testing "other args + empty config is a usage error, exit 2"
    (with-redefs [config/load-config! (constantly {})]
      (is (= 2 (:exit-code (run-cli ["-c" "x.toml"]))))))
  (testing "-h wins over a missing -c file"
    (is (= {:exit-code 0 :stdout expected-help :stderr ""}
           (run-cli ["-h" "-c" "/definitely/missing.toml"]))))
  (testing "explicit missing -c file is an error, exit 1"
    (let [{:keys [exit-code stdout stderr]}
          (run-cli ["-c" "/definitely/missing.toml"])]
      (is (= 1 exit-code))
      (is (= "" stdout))
      (is (str/includes? stderr "/definitely/missing.toml"))))
  (testing "--spec overrides the file's spec"
    (is (= "--spec-wins.md"
           (:spec (read-string (:stdout (run-cli ["-s" "--spec-wins.md"]))))))))

(deftest pipeline-options
  (testing "--pipeline and --force-unlock are parsed into the run command"
    (let [c (sut/parse-command ["--pipeline" "dev" "--force-unlock"])]
      (is (= :run (:kind c)))
      (is (= "dev" (:pipeline c)))
      (is (true? (:force-unlock? c))))
    (is (false? (:force-unlock? (sut/parse-command ["--pipeline" "dev"])))))
  (testing "a complete config with --pipeline resolves to :run-pipeline"
    (let [command (sut/parse-command ["--pipeline" "dev"])]
      (is (= {:kind :run-pipeline :config {:spec "s.md"} :pipeline-name :dev
              :force-unlock? false :worktree? true :restart? false :allow-dirty? false :no-progress? false}
             (sut/resolve-command command {:spec "s.md"})))))
  (testing "--pipeline still needs the required config"
    (is (= :usage-error
           (:kind (sut/resolve-command (sut/parse-command ["--pipeline" "dev"]) {}))))))

(deftest outcome->response-test
  (let [step {:agent :impl :process :crashed :reason :error :exit-code 7
              :violations [{:violation :no-work}]}]
    (is (= {:exit-code 0} (sut/outcome->response {:status :success})))
    (testing "problems exit 1 and are listed"
      (let [r (sut/outcome->response {:status :problems :problems [{:problem :detached-head}]})]
        (is (= 1 (:exit-code r)))
        (is (str/includes? (:stderr r) ":detached-head"))))
    (testing "a failed step exits 3; the agent's own code is only in the message"
      (let [r (sut/outcome->response {:status :step-failed :step 1 :steps [step] :record "r.edn"})]
        (is (= 3 (:exit-code r)))
        (is (str/includes? (:stderr r) "agent exit code 7"))
        (is (str/includes? (:stderr r) "crashed, error"))
        (is (str/includes? (:stderr r) "r.edn"))))
    (testing "what a crashed agent said is shown beside its exit code"
      (let [r (sut/outcome->response
               {:status :step-failed :step 0 :record "r.edn"
                :steps [(assoc step :err "\u001b[91mError: \u001b[0mModel unavailable: x\n")]})]
        (is (str/includes? (:stderr r) "(agent exit code 7): Error: Model unavailable: x"))))
    (testing "an agent that could not start is a step failure (3), not a problem (1)"
      (let [r (sut/outcome->response
               {:status :step-failed :step 0 :record "r.edn"
                :steps [{:agent :impl :process :harness-error :exit-code nil
                         :err "Cannot run program"}]})]
        (is (= 3 (:exit-code r)))
        (is (str/includes? (:stderr r) "Cannot run program"))))
    (testing "the agent's own exit code is never switchfield's"
      (is (= 3 (:exit-code (sut/outcome->response
                            {:status :step-failed :step 0 :record "r"
                             :steps [(assoc step :exit-code 4)]})))))
    (testing "violations after retries exit 4"
      (let [r (sut/outcome->response {:status :violations :step 0 :steps [step] :record "r.edn"})]
        (is (= 4 (:exit-code r)))
        (is (str/includes? (:stderr r) ":no-work"))))))

(deftest worktree-options
  (let [resolve (fn [args config] (sut/resolve-command (sut/parse-command args) config))]
    (testing "a worktree is the default"
      (is (true? (:worktree? (resolve ["--pipeline" "dev"] {:spec "s.md"})))))
    (testing "the config file turns it off"
      (is (false? (:worktree? (resolve ["--pipeline" "dev"] {:spec "s.md" :worktree false})))))
    (testing "the flag beats the config file, either way"
      (is (false? (:worktree? (resolve ["--pipeline" "dev" "--no-worktree"] {:spec "s.md" :worktree true}))))
      (is (true? (:worktree? (resolve ["--pipeline" "dev" "--worktree"] {:spec "s.md" :worktree false})))))
    (testing "--generate-agents needs --pipeline and skips the run"
      (is (= :generate-agents (:kind (resolve ["--pipeline" "dev" "--generate-agents"] {:spec "s.md"}))))
      (is (= :usage-error (:kind (resolve ["--generate-agents"] {:spec "s.md"})))))
    (testing "--existing defaults to overwrite and is validated"
      (is (= "overwrite" (:existing (resolve ["--pipeline" "dev" "--generate-agents"] {:spec "s.md"}))))
      (is (= "ask" (:existing (resolve ["--pipeline" "dev" "--generate-agents" "--existing" "ask"] {:spec "s.md"}))))
      (is (= :usage-error (:kind (sut/parse-command ["--existing" "bogus"])))))
    (testing "--no-progress is carried through"
      (is (true? (:no-progress? (resolve ["--pipeline" "dev" "--no-progress"] {:spec "s.md"})))))
    (testing "--restart and --allow-dirty are carried through"
      (let [c (resolve ["--pipeline" "dev" "--restart" "--allow-dirty"] {:spec "s.md"})]
        (is (true? (:restart? c)))
        (is (true? (:allow-dirty? c))))
      (is (false? (:restart? (resolve ["--pipeline" "dev"] {:spec "s.md"})))))
    (testing "--run-id no longer exists: an unfinished run is simply resumed"
      (is (= :usage-error (:kind (sut/parse-command ["--run-id" "r7"])))))
    (testing "a config value that is not a boolean is a config error"
      (is (= :config-error
             (:kind (resolve ["--pipeline" "dev"] {:spec "s.md" :worktree "yes"})))))))

(deftest outcome->response-worktree
  (let [wt {:path "/r/.switchfield/worktrees/main-r1" :branch "b" :run-id "r1" :reused? false}
        step {:agent :impl :process :crashed :exit-code 1 :violations []}]
    (testing "success prints only the worktree path; without a worktree it stays silent"
      (is (= {:exit-code 0 :stdout "worktree: /r/.switchfield/worktrees/main-r1"}
             (sut/outcome->response {:status :success :worktree wt})))
      (is (= {:exit-code 0} (sut/outcome->response {:status :success}))))
    (testing "failures name the worktree"
      (is (str/includes? (:stderr (sut/outcome->response
                                   {:status :step-failed :step 0 :steps [step]
                                    :record "r.edn" :worktree wt}))
                         "worktree: /r/.switchfield/worktrees/main-r1")))
    (testing "a run stopped by a change outside its worktree says nothing was rolled back there"
      (let [r (sut/outcome->response
               {:status :violations :step 0 :record "r.edn" :worktree wt
                :steps [(assoc step :stopped? true
                               :violations [{:violation :git-dir-modified :path ".git/hooks/pre-commit"}])]})]
        (is (= 4 (:exit-code r)))
        (is (str/includes? (:stderr r) "nothing there was rolled back"))
        (is (str/includes? (:stderr r) ".git/hooks/pre-commit"))))))

(deftest ui-flag
  (let [c (sut/parse-command ["--headless" "--port" "9000"])]
    (is (= :ui (:kind (sut/resolve-command c {}))))
    (is (= 9000 (:port (sut/resolve-command c {})))))
  (is (= 7777 (:port (sut/resolve-command (sut/parse-command ["--headless"]) {}))))
  (is (= :usage-error (:kind (sut/parse-command ["--headless" "--port" "abc"]))))
  (doseq [p ["0" "65536" "-1"]]
    (is (= :usage-error (:kind (sut/parse-command ["--headless" (str "--port=" p)])))))
  (is (= 65535 (:port (sut/parse-command ["--headless" "--port" "65535"]))))
  (is (= :ui (:kind (sut/resolve-command
                     (sut/parse-command ["--headless" "-c" "x.toml" "--spec=s.md" "--allow-dirty"]) {})))))

(deftest obsolete-ui-options-and-standalone-port-are-rejected
  (doseq [args [["--ui"] ["--headless" "--ui-port" "9000"] ["--port" "9000"]]]
    (is (= :usage-error (:kind (sut/parse-command args))) (pr-str args)))
  (is (= ["Option --port requires --headless."]
         (:errors (sut/parse-command ["--port=9000"])))))

(deftest desktop-startup-is-delegated-without-resolving-the-current-project
  (is (= {:kind :desktop} (sut/parse-command [])))
  (doseq [failure [nil (ex-info "window failed" {}) (UnsatisfiedLinkError. "missing graphics library")]]
    (let [calls (atom 0)]
      (with-redefs [config/load-config! (fn [_] (throw (AssertionError. "desktop startup needs no specification config")))
                    git/toplevel (fn [_] (throw (AssertionError. "desktop chooses the project")))
                    server/start! (fn [_] (throw (AssertionError. "desktop owns its servers")))
                    sut/open-desktop! (fn []
                                        (swap! calls inc)
                                        (when failure (throw failure)))]
        (let [result (run-cli [])]
          (is (= 1 @calls))
          (is (= (if failure 1 0) (:exit-code result)))
          (is (= "" (:stdout result)))
          (if failure
            (is (str/includes? (:stderr result) "Use --headless"))
            (is (= "" (:stderr result)))))))))

(deftest missing-git-stops-every-startup-mode
  (with-redefs [git/startup-problem (constantly "Git is not on PATH. Install Git before starting Switchfield.")
                sut/open-desktop! (fn [] (throw (AssertionError. "must not open without Git")))
                sut/parse-command (fn [_] (throw (AssertionError. "Git is checked before parsing/configuration")))]
    (doseq [args [[] ["--headless"] ["--help"] ["--version"] ["--pipeline" "dev"]]]
      (let [result (run-cli args)]
        (is (= 1 (:exit-code result)))
        (is (str/includes? (:stderr result) "Git is not on PATH"))))))

(deftest desktop-reuses-the-launchers-window
  (let [window (Object.)
        received (atom nil)]
    (with-redefs [sut/open-desktop! #(reset! received %)]
      (is (zero? (sut/run-cli! [] window)))
      (is (identical? window @received)))))

(deftest explicit-ui-remains-a-blocking-headless-server
  (let [started (promise)]
    (with-redefs [git/toplevel (constantly "/project")
                  server/start! (fn [opts] (deliver started opts) {:port 9000})
                  sut/open-desktop! (fn [_] (throw (AssertionError. "--headless must not open JavaFX")))]
      (let [task (future (run-cli ["--headless" "--port" "9000"]))]
        (try
          (is (= {:root "/project" :cli-args ["--headless" "--port" "9000"] :port 9000}
                 (deref started 5000 :timed-out)))
          (is (= :still-serving (deref task 100 :still-serving)))
          (finally (future-cancel task)))))))

(deftest ui-rejects-run-flags
  (doseq [flags [["--restart"] ["--force-unlock"] ["--validate"] ["--generate-agents"] ["--no-progress"]
                 ["--existing" "skip"] ["--pipeline" "dev"] ["--pipeline=dev"] ["--worktree"] ["--no-worktree"]]]
    (let [c (sut/parse-command (into ["--headless"] flags))]
      (is (= :usage-error (:kind c)) (pr-str flags))
      (is (str/includes? (first (:errors c)) (str "--headless cannot be combined with " (first (str/split (first flags) #"="))))
          (pr-str flags))
      (is (= 2 (:exit-code (sut/execute-command! c)))))))

(deftest unreadable-specification-names-its-path
  (let [path "/nonexistent/spec.md"]
    (is (str/ends-with? (ex-message (try (sut/load-specification! path)
                                         (catch clojure.lang.ExceptionInfo e e)))
                        path))))

(deftest timestamped-leads-with-the-log-line-time
  (is (= "13:05:30 Error: x"
         (sut/timestamped "Error: x" (java.time.LocalTime/of 13 5 30)))))

(deftest a-successful-worktree-run-prints-how-to-squash-its-stage-commits
  (let [r (sut/outcome->response {:status :success
                                  :worktree {:path "/r/wt" :base "abc123" :run-id "r1"}})]
    (is (str/starts-with? (:stdout r) "worktree: /r/wt\nsquash: git -C '/r/wt' reset --soft abc123")))
  (testing "a run that did not record its base prints only the worktree"
    (is (= "worktree: /r/wt"
           (:stdout (sut/outcome->response {:status :success :worktree {:path "/r/wt" :run-id "r1"}}))))))

(defn- harness-sees-dummy-pw? []
  (str/includes? (:out (harness/start ["sh" "-c" "echo \"[$SWITCHFIELD_TEST_DUMMY_PW]\""] "/tmp"
                                      {:env {"SWITCHFIELD_TEST_DUMMY_PW" "dummy"}}))
                 "dummy"))

(deftest startup-withholds-configured-password-env
  (let [pg {:storage {:backend "datahike-postgresql"}
            :postgresql {:password_env "SWITCHFIELD_TEST_DUMMY_PW"}}]
    (try
      (sut/withhold-password-env! pg {})
      (is (not (harness-sees-dummy-pw?)))
      (sut/withhold-password-env! {:storage {:backend "datahike-h2"}} {})
      (is (harness-sees-dummy-pw?) "a non-PostgreSQL config clears the withheld variable")
      (sut/withhold-password-env! pg {:password_env "OTHER_VAR"})
      (is (harness-sees-dummy-pw?) "the user-level password_env takes precedence")
      (finally (harness/withhold-env! nil)))))

(deftest legacy-state-exits-with-its-own-code-and-a_clean-message
  (testing "legacy config"
    (let [f (temp-spec ".toml" "[datalevin]\nuri = \"dtlv://runner:s3cret@h/db\"\n")
          {:keys [exit-code stderr]} (run-cli ["-c" (str f) "--pipeline" "dev"])]
      (is (= sut/exit-legacy-state exit-code))
      (is (str/includes? stderr "no longer supported"))
      (is (not (str/includes? stderr "s3cret")))))
  (testing "legacy db/ directory found at run startup"
    (let [dir (str (Files/createTempDirectory "switchfield-cli-legacy-" (make-array FileAttribute 0)))]
      (.mkdirs (java.io.File. dir "db"))
      (spit (java.io.File. dir "db/data.mdb") "d")
      (with-redefs [git/toplevel (constantly dir) git/branch (constantly "main")
                    selfdidactic.pipeline/timetable-dir (constantly dir)
                    selfdidactic.pipeline/timetable-dirs (constantly [dir])
                    selfdidactic.timetable/load-dirs (constantly {})
                    sut/load-specification! (constantly {:path "s.md" :contents ""})
                    selfdidactic.runner/run-pipeline! (fn [ctx] (selfdidactic.state/check-legacy! (:dir ctx)))]
        (let [{:keys [exit-code stderr]} (sut/execute-command! {:kind :run-pipeline :config {:spec "s.md"}
                                                                :pipeline-name :dev})]
          (is (= sut/exit-legacy-state exit-code))
          (is (str/includes? stderr "Remove or archive")))))))
