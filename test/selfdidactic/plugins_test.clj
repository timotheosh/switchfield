(ns selfdidactic.plugins-test
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.config :as config]
            [selfdidactic.plugins :as sut]))

(def harness {:command "opencode" :model {:parameter "-m"}})

(deftest build-command-uses-the-configured-plugin
  (testing "the bundled config defaults to opencode"
    (is (= {:argv ["opencode" "run" "--standalone" "--format" "json" "--thinking" "-m" "m"] :stdin "p"}
           (sut/build-command! (config/load-config! nil) harness {:model "m"} "p"))))
  (testing "the plugin key selects the plugin"
    (is (= {:argv ["opencode" "chat" "--query-file" "-" "--format" "stream-json" "--yolo" "-m" "m"] :stdin "p"}
           (sut/build-command! {:plugin "hermes"} harness {:model "m"} "p"))))
  (testing "a missing or unknown plugin fails loudly"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No plugin configured"
                          (sut/build-command! {} harness {} "p")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown plugin: nope"
                          (sut/build-command! {:plugin "nope"} harness {} "p")))))

(deftest exit-reasons-test
  (testing "each plugin supplies its harness's exit-code names"
    (is (= {1 :failed 130 :interrupted}
           (sut/exit-reasons {:plugin "hermes"} {})))
    (is (= {1 :error 130 :interrupted 137 :killed}
           (sut/exit-reasons {:plugin "opencode"} {}))))
  (testing "the harness's :exit-codes extend and override the plugin's"
    (is (= {1 :auth 130 :interrupted 137 :killed 9 :oom}
           (sut/exit-reasons {:plugin "opencode"} {:exit-codes {1 :auth 9 :oom}}))))
  (testing "a plugin without exit-reasons has none"
    (is (= {} (sut/exit-reasons {:plugin "flags"} {})))
    (is (= {7 :x} (sut/exit-reasons {:plugin "flags"} {:exit-codes {7 :x}}))))
  (testing "no plugin configured fails loudly"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No plugin configured"
                          (sut/exit-reasons {} {})))))

(deftest step-commands-derive-native-profiles-from-the-agent
  (let [agent {:model "m" :description "Reviews code"}
        profile #(-> (sut/step-command! {:plugin %} harness :reviewer agent "Task" "r")
                     :agent-profile)]
    (is (= {:directory [".opencode" "agents"] :skills-directory [".opencode" "skills"]
            :suffix ".md" :id "switchfield-reviewer"
            :contents (str "---\nmode: primary\ndescription: \"Reviews code\""
                           "\nmodel: \"m\"\n---\n")}
           (profile "opencode")))
    (let [{:keys [directory suffix contents]} (profile "kiro")]
      (is (= [".kiro" "agents"] directory))
      (is (= ".json" suffix))
      (is (= {:name "switchfield-reviewer" :model "m" :description "Reviews code" :prompt "" :tools ["*"]}
             (json/read-str contents :key-fn keyword))))
    (doseq [extra [["--agent" "custom"] ["--agent=custom"]]]
      (is (= {:argv (into ["opencode" "run" "--standalone" "--format" "json" "--thinking" "-m" "m"] extra) :stdin "Task"}
             (sut/step-command! {:plugin "opencode"}
                                (assoc harness :extra-params extra)
                                :reviewer agent "Task" "r"))))))

(deftest profiles-carry-the-agent-skills
  (let [agent {:model "m" :skills [:acd :team/review]}
        profile #(:agent-profile (sut/step-command! {:plugin %} harness :reviewer agent "Task" "r"))]
    (is (= (str "---\nmode: primary\ndescription: \"Switchfield agent :reviewer\""
                "\nmodel: \"m\"\npermissions:"
                "\n  - {action: skill, resource: \"*\", effect: deny}"
                "\n  - {action: skill, resource: \"acd\", effect: allow}"
                "\n  - {action: skill, resource: \"team/review\", effect: allow}\n---\n")
           (:contents (profile "opencode"))))
    (is (= ["skill://.kiro/skills/acd/SKILL.md" "skill://.kiro/skills/team/review/SKILL.md"]
           (:resources (json/read-str (:contents (profile "kiro")) :key-fn keyword))))))

(deftest native-agent-names-include-the-namespace
  (let [command #(sut/step-command! {:plugin "kiro"} harness % {:model "m"} "Task" "r")]
    (is (= "switchfield-team_2f_reviewer" (peek (:argv (command :team/reviewer)))))
    (is (not= (:argv (command :team/reviewer)) (:argv (command :team_2f_reviewer))))))

(deftest step-command-delivers-declared-skills
  (doseq [plugin ["codex" "crush"]]
    (testing plugin
      (let [h {:command plugin :model {:parameter "-m"}}
            c (sut/step-command! {:plugin plugin} h :a {:model "m" :skills [:acd :team/review]} "Task" "r1")]
        (is (= (str "Task\n\n## Skills\n\nBefore you start, read and follow each of these:\n"
                    "- .agents/skills/acd/SKILL.md\n- .agents/skills/team/review/SKILL.md")
               (:stdin c)))
        (is (= {:directory [".agents" "skills"] :ids [:acd :team/review]} (:skill-copy c)))
        (is (not-any? #{"--skills"} (:argv c))))
      (let [c (sut/step-command! {:plugin plugin} {:command plugin} :a {:skills []} "Task" "r1")]
        (is (= "Task" (:stdin c)))
        (is (not (contains? c :skill-copy)))))))

(deftest hermes-skills-are-run-scoped
  (let [h {:command "hermes" :skill {:parameter "--skills" :plural true}}
        c (sut/step-command! {:plugin "hermes"} h :a {:skills [:acd :team/review]} "Task" "r1")]
    (is (= ["--skills" "switchfield/r1/acd" "--skills" "switchfield/r1/team/review"]
           (vec (take-last 4 (:argv c)))))
    (is (= "Task" (:stdin c)))
    (is (= {:home-env "HERMES_HOME" :home ".hermes" :directory ["skills" "switchfield" "r1"]
            :profile-flags #{"-p" "--profile"} :active-profile "active_profile"
            :ids [:acd :team/review]}
           (:skill-copy c)))))
