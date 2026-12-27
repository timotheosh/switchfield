(ns selfdidactic.plugins.claude
  "Turn a Claude Code harness/agent/prompt into the claude command."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [selfdidactic.plugins :as plugins]
            [selfdidactic.plugins.flags :as flags]))

(def exit-reasons
  "What claude's exit codes mean, probed against the real binary: 1 for its own
  errors (expired login, bad model), 143 for SIGTERM."
  {1   :error
   143 :interrupted})

(defn build-command
  "Calculate the claude command for running one agent against a prompt:
  {:argv [...] :stdin prompt}.

  Always runs `claude -p`, which is non-interactive; stream-json needs
  --verbose there. The prompt goes on stdin, which avoids argv length limits
  and prompts that look like flags. An agent's :skills reach claude through the
  generated agent profile. The harness's :extra-params (permissions, --agent)
  are passed through verbatim."
  [harness agent prompt]
  (when-not (and (string? prompt) (seq prompt))
    (throw (ex-info "Run requires a non-empty prompt" {:prompt prompt})))
  {:argv (vec (concat [(:command harness) "-p" "--output-format" "stream-json" "--verbose"]
                      (flags/flag-args (:model harness) (:model agent))
                      (:extra-params harness)))
   :stdin prompt})

(defn- translate-block
  [{:keys [type text thinking id name input tool_use_id content is_error]}]
  (case type
    "text" {:kind :message :text (str text "\n")}
    "thinking" {:kind :thought :text (str thinking "\n")}
    "tool_use" {:kind :tool-call :id id :name name :input input}
    "tool_result" {:kind :tool-result :id tool_use_id :output content :error? (boolean is_error)}
    nil))

(defn- blocks [{:keys [content]}]
  (if (sequential? content)
    (into [] (keep translate-block) content)
    []))

(defn- denial [{:keys [tool_name tool_input]}]
  {:kind :error
   :text (str "Permission denied: " tool_name " " (json/write-str tool_input :escape-slash false))})

(defn translate
  "Calculate the common events for one parsed stream-json line; nil when the
  line type is unknown. A denied tool call does not fail the run, so the
  result's denials become errors."
  [{:keys [type subtype message result is_error permission_denials]}]
  (case type
    ("system" "rate_limit_event" "stream_event") []
    "assistant" (blocks message)
    ;; A user line's text is what claude feeds itself, such as a skill's body.
    "user" (filterv (comp #{:tool-result} :kind) (blocks message))
    "result" (conj (mapv denial permission_denials)
                   (if is_error
                     {:kind :error :text (or result subtype)}
                     {:kind :reply :text result}))
    nil))

(defn agent-profile
  "Calculate the agent's profile. Its body replaces claude's system prompt, and
  names the skills because `skills:` alone may only apply to subagents."
  [agent-id {:keys [description skills]} _harness]
  (let [ids (mapv flags/arg-str skills)]
    {:directory [".claude" "agents"]
     :skills-directory [".claude" "skills"]
     :suffix ".md"
     :contents (str "---\nname: " (plugins/profile-name agent-id)
                    "\ndescription: "
                    (json/write-str (or description (str "Switchfield agent " agent-id)) :escape-slash false)
                    (when (seq ids) (str "\nskills: " (json/write-str ids :escape-slash false)))
                    "\n---\nYou are a coding agent working in this repository. Complete the task you are given with your tools.\n"
                    (when (seq ids)
                      (str "Before you start, load each of these with the Skill tool: " (str/join ", " ids) "\n")))}))
