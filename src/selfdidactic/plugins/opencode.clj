(ns selfdidactic.plugins.opencode
  "Turn an opencode harness/agent/prompt into the opencode command."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [selfdidactic.plugins.flags :as flags]))

(def exit-reasons
  "What opencode's exit codes mean (probed against the real binary). It exits
  1 for every error it reports itself (bad model, no credentials, server
  error, missing message, bad flag). SIGINT and SIGTERM both exit 130 (it
  handles SIGTERM itself); SIGKILL surfaces as 137."
  {1   :error
   130 :interrupted
   137 :killed})

(defn build-command
  "Calculate the opencode command for running one agent against a prompt:
  {:argv [...] :stdin prompt}.

  Always runs via `opencode run`, which is non-interactive. The prompt goes on
  stdin: opencode reads its message from there, which avoids argv length
  limits and prompts that look like flags. --standalone keeps the agent in this
  process's tree: with the shared background service, killing the command
  leaves the agent working. opencode has no skills flag: an
  agent's :skills reach it through the generated agent profile. The
  harness's :extra-params are passed through verbatim."
  [harness agent prompt]
  (when-not (and (string? prompt) (seq prompt))
    (throw (ex-info "Run requires a non-empty prompt" {:prompt prompt})))
  {:argv (vec (concat [(:command harness) "run" "--standalone" "--format" "json" "--thinking"]
                      (flags/flag-args (:model harness) (:model agent))
                      (:extra-params harness)))
   :stdin prompt})

(defn translate
  "Calculate the common events for one parsed `--format json` line; nil when
  the line type is unknown."
  [{:keys [type part error]}]
  (case type
    ("step_start" "step_finish") []
    "text" [{:kind :message :text (str (:text part) "\n")}]
    "reasoning" [{:kind :thought :text (str (:text part) "\n")}]
    "tool_use" (let [{:keys [id tool] {:keys [input output status] :as state} :state} part]
                 [{:kind :tool-call :id id :name tool :input input}
                  {:kind :tool-result :id id :output (or output (:error state)) :error? (= "error" status)}])
    "error" [{:kind :error
              :text (if (string? error) error (json/write-str error :escape-slash false))}]
    nil))

(defn- skill-permissions
  "Calculate the profile's permission rules: only the agent's skills are
  allowed. An agent without :skills keeps opencode's defaults."
  [skills]
  (when (seq skills)
    (str "permissions:\n"
         "  - {action: skill, resource: \"*\", effect: deny}\n"
         (str/join (for [id skills]
                     (str "  - {action: skill, resource: "
                          (json/write-str (flags/arg-str id) :escape-slash false) ", effect: allow}\n"))))))

(defn agent-profile [agent-id {:keys [model description skills]} _harness]
  {:directory [".opencode" "agents"]
   :skills-directory [".opencode" "skills"]
   :suffix ".md"
   :contents (str "---\nmode: primary\ndescription: "
                  (json/write-str (or description (str "Switchfield agent " agent-id)) :escape-slash false)
                  "\nmodel: " (json/write-str model :escape-slash false) "\n"
                  (skill-permissions skills) "---\n")})
