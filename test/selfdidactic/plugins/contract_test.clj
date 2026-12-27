(ns selfdidactic.plugins.contract-test
  "The contract every harness plugin meets, checked against every plugin found
  in src/selfdidactic/plugins/. A new plugin is covered the moment its file
  exists; the test names whatever it still lacks. See doc/plugins/writing-a-plugin.org."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.plugins :as plugins]
            [selfdidactic.timetable :as timetable]))

;; -- The contract, as calculations over a plugin's output ----------------

(def prompt "PROMPT-TEXT")

(defn command-problems
  "Calculate what is wrong with a built command, as messages; empty when sound.
  command is a plugin's build-command result for `prompt` and `harness`."
  [harness prompt command]
  (let [{:keys [argv stdin]} command
        bare-flag? (fn [a] (and (= a prompt) (str/starts-with? a "-")))]
    (concat
     (when-not (map? command) ["build-command must return a map"])
     (when-not (and (vector? argv) (seq argv) (every? string? argv))
       [":argv must be a non-empty vector of strings"])
     (when (and (vector? argv) (not= (:command harness) (first argv)))
       [":argv must start with the harness's :command"])
     (when-not (or (nil? stdin) (string? stdin))
       [":stdin must be a string or nil"])
     (when-not (or (some-> stdin (str/includes? prompt))
                   (some #(and (string? %) (str/includes? % prompt)) argv))
       ["the prompt must reach the tool, in :stdin or inside :argv"])
     (when (some bare-flag? argv)
       ["a prompt starting with - must not be a bare argv element (it reads as a flag)"]))))

(defn profile-problems
  "Calculate what is wrong with an agent profile (or nil for none)."
  [profile]
  (when profile
    (let [{:keys [directory skills-directory suffix contents id]} profile
          relative-dir? (fn [d] (and (vector? d) (seq d) (every? string? d)
                                     (not-any? #(or (str/blank? %) (= ".." %) (str/includes? % "/")) d)))]
      (concat
       (when-not (relative-dir? directory) [":directory must be a relative vector of path segments"])
       (when (and skills-directory (not (relative-dir? skills-directory)))
         [":skills-directory must be a relative vector of path segments"])
       (when-not (and (string? suffix) (str/starts-with? suffix ".")) [":suffix must look like \".md\""])
       (when-not (string? contents) [":contents must be a string"])
       (when-not (and (string? id) (str/starts-with? id "switchfield-"))
         [":id must be a switchfield- prefixed string"])))))

(defn exit-reason-problems
  "Calculate what is wrong with an exit-reasons map."
  [reasons]
  (when-not (and (map? reasons)
                 (every? pos-int? (keys reasons))
                 (every? keyword? (vals reasons)))
    ["exit-reasons must map positive exit codes to keywords"]))

(defn skill-problems
  "Calculate whether skills were dropped silently. outcome is {:threw? bool}
  or {:command :profile}; a plugin must reject skills loudly or deliver every
  one of them in the argv, the stdin or the profile."
  [skills {:keys [threw? command profile]}]
  (when-not threw?
    (let [haystack (str/join "\n" (concat (:argv command) [(:stdin command) (:contents profile)]))]
      (for [s skills :let [id (subs (str s) 1)] :when (not (str/includes? haystack id))]
        (str "skill " s " reached neither the command nor the profile")))))

;; -- The checks themselves must catch what they claim to ----------------

(deftest the-checks-catch-violations
  (let [harness {:command "tool"}]
    (is (empty? (command-problems harness prompt {:argv ["tool" "run"] :stdin prompt})))
    (is (empty? (command-problems harness prompt {:argv ["tool" (str "--p=" prompt)]})))
    (is (seq (command-problems harness prompt {:argv ["tool"] :stdin "other"})) "prompt lost")
    (is (seq (command-problems harness prompt {:argv ["other"] :stdin prompt})) "wrong binary")
    (is (seq (command-problems harness prompt {:argv '("tool") :stdin prompt})) "argv not a vector")
    (is (seq (command-problems harness "-x" {:argv ["tool" "-x"]})) "prompt read as a flag"))
  (is (empty? (profile-problems nil)))
  (is (empty? (profile-problems {:directory [".t" "agents"] :suffix ".md" :contents "" :id "switchfield-a"})))
  (is (seq (profile-problems {:directory ["../x"] :suffix ".md" :contents "" :id "switchfield-a"})))
  (is (seq (profile-problems {:directory ["/abs"] :suffix ".md" :contents "" :id "switchfield-a"})))
  (is (seq (profile-problems {:directory [".t"] :suffix "md" :contents "" :id "switchfield-a"})))
  (is (seq (profile-problems {:directory [".t"] :suffix ".md" :contents "" :id "a"})))
  (is (empty? (exit-reason-problems {1 :error})))
  (is (seq (exit-reason-problems {"1" :error})))
  (is (seq (exit-reason-problems {1 "error"})))
  (is (empty? (skill-problems [:acd] {:threw? true})))
  (is (empty? (skill-problems [:acd] {:command {:argv ["t" "--skills" "acd"]}})))
  (is (empty? (skill-problems [:acd] {:command {:argv ["t"]} :profile {:contents "allow acd"}})))
  (is (seq (skill-problems [:acd] {:command {:argv ["t"]} :profile {:contents "none"}}))))

;; -- Every real plugin ---------------------------------------------------

(defn plugin-names
  "Calculate the plugin names found as files beside flags.clj."
  []
  (->> (.listFiles (io/file "src/selfdidactic/plugins"))
       (map #(.getName ^java.io.File %))
       (filter #(str/ends-with? % ".clj"))
       (map #(str/replace % #"\.clj$" ""))
       (remove #{"flags"})
       (map #(str/replace % "_" "-"))
       sort))

(defn- harness-for [plugin]
  (get-in timetable/builtin [:harnesses (keyword plugin)]))

(defn- outcome
  "Perform step-command! for skills, as data."
  [plugin skills]
  (try (let [c (plugins/step-command! {:plugin plugin} (harness-for plugin) :agent-x
                                      {:model "provider/model" :skills skills} prompt "r")]
         {:command (select-keys c [:argv :stdin]) :profile (:agent-profile c)})
       (catch clojure.lang.ExceptionInfo _ {:threw? true})))

(deftest plugins-are-found
  (is (<= 3 (count (plugin-names))) "opencode, kiro and hermes at least"))

(deftest every-plugin-meets-the-contract
  (doseq [plugin (plugin-names)]
    (testing plugin
      (testing "it has a built-in harness (add one to selfdidactic.timetable/builtin)"
        (is (some? (harness-for plugin))))
      (let [harness (harness-for plugin)
            {:keys [command profile threw?]} (outcome plugin [])]
        (testing "a skill-free agent builds a sound command"
          (is (not threw?))
          (is (empty? (command-problems harness prompt command))))
        (testing "its profile, if any, is sound and selected with --agent"
          (is (empty? (profile-problems profile)))
          (when profile
            (is (some #{(:id profile)} (:argv command)))))
        (testing "an empty prompt is refused with ex-info"
          (is (thrown? clojure.lang.ExceptionInfo
                       (plugins/build-command! {:plugin plugin} harness {:model "m"} ""))))
        (testing "a prompt starting with - is safe"
          (is (empty? (command-problems harness "-dash prompt"
                                        (plugins/build-command! {:plugin plugin} harness {:model "m"} "-dash prompt")))))
        (testing "skills are delivered or rejected, never dropped"
          (is (empty? (skill-problems [:acd :team/review] (outcome plugin [:acd :team/review])))))
        (testing "exit reasons are well formed and the harness can extend them"
          (is (empty? (exit-reason-problems (plugins/exit-reasons {:plugin plugin} harness))))
          (is (= :custom (get (plugins/exit-reasons {:plugin plugin} (assoc harness :exit-codes {99 :custom})) 99))))))))
