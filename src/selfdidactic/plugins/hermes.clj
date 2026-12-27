(ns selfdidactic.plugins.hermes
  "Turn a hermes harness/agent/prompt into the hermes command line."
  (:require [selfdidactic.plugins.flags :as flags]))

(def exit-reasons
  "What hermes chat's exit codes mean."
  {1   :failed
   130 :interrupted})

(def skills
  "`--skills` finds only skills installed for hermes, so each run copies its
  own under hermes' home, in :directory/<run id>, and removes them after."
  {:home-env "HERMES_HOME" :home ".hermes" :directory ["skills" "switchfield"]
   ;; A profile, chosen by flag or `hermes profile use`, moves the home.
   :profile-flags #{"-p" "--profile"} :active-profile "active_profile"})

(defn build-command
  "Calculate the hermes command for running one agent against a prompt:
  {:argv [...] :stdin prompt}.

  Always runs `hermes chat --format stream-json`, reading the query from stdin,
  which avoids argv length limits and prompts that look like flags. --yolo
  bypasses approval prompts, which nobody could answer. The harness's
  :extra-params are passed through verbatim."
  [harness agent prompt]
  (when-not (and (string? prompt) (seq prompt))
    (throw (ex-info "Run requires a non-empty prompt" {:prompt prompt})))
  {:argv (vec (concat [(:command harness) "chat" "--query-file" "-"
                       "--format" "stream-json" "--yolo"]
                      (flags/flag-args (:model harness) (:model agent))
                      (flags/flag-args (:skill harness) (:skills agent))
                      (:extra-params harness)))
   :stdin prompt})

(defn translate
  "Calculate the common events for one parsed stream-json line; nil when the
  line type is unknown. Hermes currently sends no tool_call_id, so :id is nil."
  [{:keys [type text tool_call_id name input output is_error error]}]
  (case type
    "system" []
    "text" [{:kind :message :text text}]
    "tool_use" [{:kind :tool-call :id tool_call_id :name name :input input}]
    "tool_result" [{:kind :tool-result :id tool_call_id :output output :error? (boolean is_error)}]
    "result" (cond-> [{:kind :reply :text text}]
               error (conj {:kind :error :text error}))
    nil))
