(ns selfdidactic.plugins.kiro
  "Turn a kiro-cli harness/agent/prompt into the kiro-cli command."
  (:require [clojure.data.json :as json]
            [selfdidactic.plugins :as plugins]
            [selfdidactic.plugins.flags :as flags]))

(def exit-reasons
  "What kiro-cli's exit codes mean. 1, 3 and 4 are from Kiro's exit-codes
  reference (kiro.dev/docs/reference/exit-codes); 1 was also probed (unknown
  model). 143 is SIGTERM as plain signal death (probed). A tool call that
  isn't pre-approved is denied and the run continues with exit 0."
  {1   :error
   3   :mcp-startup-failed
   4   :agent-not-found
   143 :interrupted})

(defn build-command
  "Calculate the kiro-cli command for running one agent against a prompt:
  {:argv [...] :stdin prompt}.

  Always runs `kiro-cli chat --no-interactive`. The prompt goes on stdin, which
  avoids argv length limits and prompts that look like flags. kiro-cli has no
  skills flag: an agent's :skills reach it through the generated agent
  profile. The harness's :extra-params (tool trust, --agent) are passed
  through verbatim."
  [harness agent prompt]
  (when-not (and (string? prompt) (seq prompt))
    (throw (ex-info "Run requires a non-empty prompt" {:prompt prompt})))
  {:argv (vec (concat [(:command harness) "chat" "--no-interactive"
                       "--output-format" "stream-json"]
                      (flags/flag-args (:model harness) (:model agent))
                      (:extra-params harness)))
   :stdin prompt})

(defn- translate-update
  [{:keys [sessionUpdate content toolCallId title rawInput rawOutput status]}]
  (case sessionUpdate
    "agent_message_chunk" [{:kind :message :text (:text content)}]
    "agent_thought_chunk" [{:kind :thought :text (:text content)}]
    "tool_call" [{:kind :tool-call :id toolCallId :name title :input rawInput}]
    "tool_call_update" (if (#{"completed" "failed"} status)
                         [{:kind :tool-result :id toolCallId :output rawOutput
                           :error? (= "failed" status)}]
                         [])
    nil))

(defn translate
  "Calculate the common events for one parsed stream-json line; nil when the
  line type is unknown."
  [{:keys [type data]}]
  (case type
    ("runStarted" "metadata" "runFinished") []
    "sessionUpdate" (translate-update (:update data))
    nil))

(defn- skill-resources
  "Calculate the profile's skill:// resources, one per agent skill."
  [skills]
  (mapv #(str "skill://.kiro/skills/" (flags/arg-str %) "/SKILL.md") skills))

(defn agent-profile [agent-id {:keys [model description skills]}]
  {:directory [".kiro" "agents"]
   :skills-directory [".kiro" "skills"]
   :suffix ".json"
   :contents (json/write-str
              ;; kiro-cli ignores a profile without a name matching its file.
              (cond-> {:name (plugins/profile-name agent-id)
                       :model model
                       :description (or description (str "Switchfield agent " agent-id))
                       :prompt ""}
                (seq skills) (assoc :resources (skill-resources skills)))
              :escape-slash false)})
