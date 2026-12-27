(ns selfdidactic.plugins.codex
  "Turn a Codex CLI harness/agent/prompt into the codex command."
  (:require [selfdidactic.plugins.flags :as flags]))

(def exit-reasons
  "What codex exec's exit codes mean (probed against the real binary): 1 for a
  rejected model, 143 for SIGTERM, which leaves no processes behind."
  {1   :error
   143 :interrupted})

(def skills
  "Neither a skills flag nor an agent file: skills are copied where the tool
  keeps a project's, and the prompt names them."
  {:directory [".agents" "skills"]})

(defn build-command
  "Calculate the codex command for running one agent against a prompt:
  {:argv [...] :stdin prompt}.

  Always runs `codex exec`, which is non-interactive. The trailing - reads the
  prompt from stdin. codex has no per-run agent or skills flag: see `skills`. The harness's
  :extra-params (sandbox) are passed through verbatim."
  [harness agent prompt]
  (when-not (and (string? prompt) (seq prompt))
    (throw (ex-info "Run requires a non-empty prompt" {:prompt prompt})))
  {:argv (vec (concat [(:command harness) "exec" "--json"]
                      (flags/flag-args (:model harness) (:model agent))
                      (flags/flag-args (:skill harness) (:skills agent))
                      (:extra-params harness)
                      ["-"]))
   :stdin prompt})

(defn- tool
  "Calculate the event for a tool item: the call when it starts, the result
  when it completes."
  [started? {:keys [id status] :as item} tool-name input output]
  (if started?
    [{:kind :tool-call :id id :name tool-name :input (input item)}]
    [{:kind :tool-result :id id :output (output item) :error? (= "failed" status)}]))

(defn- translate-item
  [phase {:keys [type text message server] :as item}]
  (let [started? (= "item.started" phase)]
    (case type
      "command_execution" (tool started? item "shell" #(select-keys % [:command]) :aggregated_output)
      "mcp_tool_call" (tool started? item (str server "/" (:tool item)) :arguments #(or (:result %) (:error %)))
      "file_change" (tool started? item "file_change" :changes :changes)
      "web_search" (tool started? item "web_search" #(select-keys % [:query]) :query)
      "agent_message" [{:kind :message :text (str text "\n")} {:kind :reply :text text}]
      "reasoning" [{:kind :thought :text (str text "\n")}]
      "error" [{:kind :error :text message}]
      "todo_list" []
      nil)))

(defn translate
  "Calculate the common events for one parsed `--json` line; nil when the line
  type is unknown. Each agent message is also a :reply, so the answer is the
  last one and not the narration before it."
  [{:keys [type item message error]}]
  (case type
    ("thread.started" "turn.started" "turn.completed") []
    ("item.started" "item.completed") (translate-item type item)
    "item.updated" []
    "turn.failed" [{:kind :error :text (:message error)}]
    "error" [{:kind :error :text message}]
    nil))
