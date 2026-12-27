(ns selfdidactic.plugins.crush
  "Turn a crush harness/agent/prompt into the crush command."
  (:require [selfdidactic.plugins.flags :as flags]))

(def exit-reasons
  "What crush run's exit codes mean (probed against the real binary): 1 for an
  unknown model, 143 for SIGTERM, which leaves no processes behind."
  {1   :error
   143 :interrupted})

(def skills
  "Neither a skills flag nor an agent file: skills are copied where the tool
  keeps a project's, and the prompt names them."
  {:directory [".agents" "skills"]})

(defn build-command
  "Calculate the crush command for running one agent against a prompt:
  {:argv [...] :stdin prompt}.

  Always runs `crush run --quiet`, which approves every permission request. The
  prompt goes on stdin, which avoids argv length limits and prompts that look
  like flags. crush has no per-run skills flag: see `skills`. The harness's :extra-params
  (-y) are passed through verbatim. It prints plain text, so there is no
  `translate`."
  [harness agent prompt]
  (when-not (and (string? prompt) (seq prompt))
    (throw (ex-info "Run requires a non-empty prompt" {:prompt prompt})))
  {:argv (vec (concat [(:command harness) "run" "--quiet"]
                      (flags/flag-args (:model harness) (:model agent))
                      (flags/flag-args (:skill harness) (:skills agent))
                      (:extra-params harness)))
   :stdin prompt})
