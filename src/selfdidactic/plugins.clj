(ns selfdidactic.plugins
  "Find the pieces of the configured plugin: the config's `plugin` key names a
  namespace under selfdidactic.plugins that defines `build-command`, returning
  {:argv [...] :stdin text-or-nil}, and optionally `agent-profile`, which
  describes a native profile file, and `exit-reasons`, a map from
  the harness's exit codes to reason keywords."
  (:require [clojure.string :as str]
            [selfdidactic.plugins.flags :as flags]))

(defn- plugin-ns
  "Calculate the plugin namespace name for the config."
  [config]
  (if-let [plugin (:plugin config)]
    (str "selfdidactic.plugins." plugin)
    (throw (ex-info "No plugin configured; set `plugin` in the config file"
                    {:kind :missing-plugin}))))

(defn builder-symbol
  "Calculate the qualified `build-command` symbol for the config's plugin."
  [config]
  (symbol (plugin-ns config) "build-command"))

(defn build-command!
  "Load the configured plugin and return its command for agent and prompt."
  [config harness agent prompt]
  (let [sym (builder-symbol config)
        f   (try (requiring-resolve sym)
                 (catch java.io.FileNotFoundException e
                   (throw (ex-info (str "Unknown plugin: " (:plugin config))
                                   {:kind :unknown-plugin :symbol sym} e))))]
    (f harness agent prompt)))

(defn exit-reasons
  "Calculate {exit-code reason} for a harness: the plugin's defaults, extended
  and overridden by the harness's own :exit-codes."
  [config harness]
  (merge {}
         (some-> (symbol (plugin-ns config) "exit-reasons") requiring-resolve deref)
         (:exit-codes harness)))

(defn translator
  "The plugin's `translate` fn, from one parsed output line to common events;
  nil when the plugin has none."
  [config]
  (some-> (symbol (plugin-ns config) "translate") requiring-resolve deref))

(defn profile-name
  "Calculate the native profile name (and file stem) for a timetable agent."
  [agent-id]
  (str "switchfield-"
       (str/replace (subs (str agent-id) 1) #"[^a-z0-9-]"
                    #(format "_%x_" (.codePointAt ^String % 0)))))

(defn- skills-prompt
  "Calculate the lines telling a tool with no skills flag what to read."
  [directory ids]
  (str "\n\n## Skills\n\nBefore you start, read and follow each of these:\n"
       (str/join "\n" (for [id ids]
                        (str "- " (str/join "/" directory) "/" (flags/arg-str id) "/SKILL.md")))))

(defn skills-declaration
  "The configured plugin's `skills` var, or nil. A pipeline of commands needs no
  plugin."
  [config]
  (when (:plugin config)
    (try (some-> (symbol (plugin-ns config) "skills") requiring-resolve deref)
         ;; build-command! reports the unknown plugin
         (catch java.io.FileNotFoundException _ nil))))

(defn- skill-delivery
  "Calculate how the agent's skills reach a tool whose plugin declares a
  `skills` var: what to copy, and the agent and prompt to build with."
  [{:keys [directory home] :as decl} harness {:keys [skills] :as agent} prompt run-id]
  (cond
    ;; Without its :skill mapping the flag rejects the skills by their own names.
    (not (and directory (seq skills) (or (not home) (:skill harness))))
    {:agent agent :prompt prompt}
    ;; The tool's own flag, naming the run's copies under its home.
    home {:agent (assoc agent :skills (mapv #(str "switchfield/" run-id "/" (flags/arg-str %)) skills))
          :prompt prompt
          :copy (assoc decl :directory (conj directory run-id) :ids (vec skills))}
    :else {:agent (dissoc agent :skills)
           :prompt (str prompt (skills-prompt directory skills))
           :copy {:directory directory :ids (vec skills)}}))

(defn step-command!
  "Build a command, attaching what the plugin needs written before it runs: a
  native profile, or skill folders to copy (:skill-copy)."
  [config harness agent-id agent prompt run-id]
  (let [{:keys [copy] :as delivery} (skill-delivery (skills-declaration config) harness agent prompt run-id)
        command (cond-> (build-command! config harness (:agent delivery) (:prompt delivery))
                  copy (assoc :skill-copy copy))]
    (if (some #(or (= "--agent" %) (str/starts-with? % "--agent=")) (:argv command))
      command
      (if-let [profile (ns-resolve (symbol (plugin-ns config)) 'agent-profile)]
        (let [id (profile-name agent-id)]
          (-> command
              (update :argv into ["--agent" id])
              (assoc :agent-profile (assoc (profile agent-id agent harness) :id id))))
        command))))
