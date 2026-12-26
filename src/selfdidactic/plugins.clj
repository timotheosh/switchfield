(ns selfdidactic.plugins
  "Find the pieces of the configured plugin: the config's `plugin` key names a
  namespace under selfdidactic.plugins that defines `build-command`, returning
  {:argv [...] :stdin text-or-nil}, and optionally `agent-profile`, which
  describes a native profile file, and `exit-reasons`, a map from
  the harness's exit codes to reason keywords."
  (:require [clojure.string :as str]))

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

(defn step-command!
  "Build a command and attach a native profile when the plugin supports it."
  [config harness agent-id agent prompt]
  (let [command (build-command! config harness agent prompt)]
    (if (some #(or (= "--agent" %) (str/starts-with? % "--agent=")) (:argv command))
      command
      (if-let [profile (ns-resolve (symbol (plugin-ns config)) 'agent-profile)]
        (let [id (profile-name agent-id)]
          (-> command
              (update :argv into ["--agent" id])
              (assoc :agent-profile (assoc (profile agent-id agent harness) :id id))))
        command))))
