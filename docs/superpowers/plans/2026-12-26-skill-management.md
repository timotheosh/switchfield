# Skill Management Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A Switchfield skill attached to an agent works on every harness, and a pipeline that cannot finish is refused before it starts.

**Architecture:** Each plugin declares, as data, where its tool reads skills. The core calculates what to copy and what to pass the plugin; the runner does the copying and cleanup. Readiness checks are calculations over facts read beforehand, as prompt texts are today.

**Tech Stack:** Clojure 1.12, clojure.test.

**Spec:** `docs/superpowers/specs/2026-12-26-skill-management-design.md`

## Global Constraints

- Plugins stay calculations: no environment, clock or file access in them.
- opencode, Kiro and Claude Code delivery does not change.
- Hermes gets skills through `--skills`, never the prompt.
- Test command: `clojure -T:build ci` (takes over 10 minutes; run it in the background). One namespace: `clojure -M:test -m cognitect.test-runner -n <ns> </dev/null`.
- Tests never launch a real agent tool. A test that runs a pipeline with a built-in harness must `with-redefs [harness/command-found? (constantly true)]`, since CI has none installed.
- Commit only after the user says yes (commits are GPG-signed). Branch: `claude/skill-management`, stacked on `claude/crush-plugin`.

## Review Focus

- A namespaced skill (`:team/review`) on Codex, Crush and Hermes: copied to a nested folder and referred to by the same path (tests in Tasks 3, 4).
- A repository that already tracks `.agents/skills/<name>`: the copy must not be reported as the agent's `:writes` violation (Task 3).
- `HERMES_HOME` set: skills go there, not `~/.hermes` (Task 4).
- A failed or stopped run: its Hermes folder is still removed (Task 4).
- A harness `:command` written as `~/bin/tool` or `./tool`: found, not reported missing (Task 1).

---

### Task 1: Refuse a pipeline that cannot finish

**Files:**
- Modify: `src/selfdidactic/pipeline.clj` (near `reference-problems`, `pipeline-problems`)
- Modify: `src/selfdidactic/runner.clj` (near `skill-source`, `run-pipeline!`)
- Modify: `src/selfdidactic/ui/timetable_service.clj` (`view*`)
- Test: `test/selfdidactic/pipeline_test.clj`, `test/selfdidactic/runner_test.clj`, `test/selfdidactic/ui/timetable_service_test.clj`

**Interfaces:**
- Produces: `(pipeline/readiness-problems timetable facts i step)` → problem maps; `facts` is `{:skill-folders {id boolean} :programs {harness-id boolean}}`; an absent entry is not a problem.
- Produces: `(runner/readiness-facts root dirs timetable pipeline-name)` → `facts`. A skill folder is true when `skill-source` finds it and it holds `SKILL.md`.

Problems, each with `:step`, `:agent` and a `:message`:

| `:problem` | Extra keys | `:message` |
|---|---|---|
| `:unknown-skill` | `:skill` | `skill <name> is not defined: define it or remove it from agent <agent>` |
| `:missing-skill-folder` | `:skill` | `skill <name> has no folder with a SKILL.md: restore it or remove it from agent <agent>` |
| `:harness-not-found` | `:harness`, `:command` | `program <command> was not found: install it or set the command of harness <harness>` |

- [ ] **Step 1: Write the failing tests** — `readiness-problems-test`: one assertion per table row with those exact keys and messages; `(is (empty? ...))` for a sound step, for a command step, and for `facts` = `{}` with a defined skill. `run-refuses-an-unready-pipeline` (runner): status `:problems`, nothing launched, and *every* problem of a two-step pipeline listed. `readiness-facts`: false for a folder without `SKILL.md`; true for harness commands `~/…` and `./tool`. `removing-an-override-may-leave-an-agent-broken` (service): `remove-override!` succeeds and `:pipeline-problems` of the returned view contains `:unknown-skill`.
- [ ] **Step 2: Run them; expect FAIL** (unresolved `readiness-problems`).
- [ ] **Step 3: Implement.** `pipeline-problems` reads `(:facts ctx)`; `run-pipeline!` sets it with `readiness-facts` next to `:prompt-texts`; `view*` calls the same function for every pipeline. `:unknown-skill` needs no facts.
- [ ] **Step 4: Run CI; expect 0 failures.** Stub `command-found?` in existing tests that now report `:harness-not-found`.
- [ ] **Step 5: Show the problems in the editor.** Start the UI on a project with an undefined skill and confirm the `:message` is visible; if the editor shows only the keyword, render `:message` in `src-cljs/switchfield/ui/`.
- [ ] **Step 6: Commit** — `feat: refuse a pipeline with missing skills or harness programs`

### Task 2: Raw EDN cannot remove a skill in use

**Files:**
- Modify: `src/selfdidactic/ui/timetable_service.clj` (`save-text!`)
- Test: `test/selfdidactic/ui/timetable_service_test.clj`

**Interfaces:**
- Consumes: `model/used-by`.

- [ ] **Step 1: Write the failing test** — `save-text-keeps-used-skills`: saving a fragment without a used skill returns `{:error "<skill> is in use by agents: <a>, <b>"}` and leaves the file unchanged; removing the skill and its references in the same save succeeds; a skill still defined by another fragment may be removed from this one.
- [ ] **Step 2: Run; expect FAIL.**
- [ ] **Step 3: Implement** by comparing the merged timetable before and after: refuse when a skill defined before is undefined after and `used-by` on the *after* timetable is non-empty. Same wording as `in-use-error`.
- [ ] **Step 4: Run; expect PASS.**
- [ ] **Step 5: Commit** — `fix: keep Raw EDN from deleting a skill in use`

### Task 3: Deliver skills to Codex and Crush

**Files:**
- Modify: `src/selfdidactic/plugins.clj` (`step-command!`), `src/selfdidactic/pipeline.clj` (`step-command`), `src/selfdidactic/runner.clj` (`prepare-member!`)
- Modify: `src/selfdidactic/plugins/codex.clj`, `crush.clj`
- Modify: `doc/plugins/codex.org`, `crush.org`, `writing-a-plugin.org`
- Test: `test/selfdidactic/plugins_test.clj`, `runner_test.clj`, `plugins/contract_test.clj`

**Interfaces:**
- Produces: a plugin var `(def skills {:directory [".agents" "skills"]})`.
- Produces: `(plugins/step-command! config harness agent-id agent prompt run-id)`. With a `skills` declaration and a non-empty `:skills`, the plugin's `build-command` receives the agent without `:skills`, the prompt ends with the text below, and the command carries `:skill-copy {:directory [...] :ids [...]}`.

Prompt suffix, one line per skill:

```
## Skills

Before you start, read and follow each of these:
- .agents/skills/<name>/SKILL.md
```

- [ ] **Step 1: Write the failing tests** — `step-command-delivers-declared-skills`: for `"codex"` and `"crush"` with `[:acd :team/review]`, the `:stdin` contains both paths, `:argv` has no `--skills`, and `:skill-copy` is as above; no skills means no suffix and no `:skill-copy`. Runner: `skills-are-copied-before-the-agent-runs` (files exist under `.agents/skills/` when the stubbed `harness/start` is called) and `a-tracked-skill-folder-is-not-a-violation`.
- [ ] **Step 2: Run; expect FAIL** (arity).
- [ ] **Step 3: Implement.** `prepare-member!` passes `:skill-copy` to `copy-skills!` as `{:skills-directory directory}`, before the baseline snapshot; an `IOException` becomes `:launch-error` `Cannot copy skills: …`. Update the other `step-command!` callers.
- [ ] **Step 4: Run; expect PASS.** The contract test's "delivered or rejected" now passes by delivery.
- [ ] **Step 5: Update the three docs**: replace "rejected" with where skills are copied, and that the agent can also see other skills there.
- [ ] **Step 6: Commit** — `fix: deliver timetable skills to Codex and Crush`

### Task 4: Deliver skills to Hermes through `--skills`

**Files:**
- Modify: `src/selfdidactic/plugins/hermes.clj`, `src/selfdidactic/plugins.clj`, `src/selfdidactic/runner.clj`
- Modify: `doc/plugins/hermes.org`, `doc/manual.org` (skills section)
- Test: `test/selfdidactic/plugins_test.clj`, `runner_test.clj`

**Interfaces:**
- Consumes: `:skill-copy` and `step-command!` from Task 3.
- Produces: `(def skills {:home-env "HERMES_HOME" :home ".hermes" :directory ["skills" "switchfield"]})`. A declaration with `:home` means: copy under `<$HERMES_HOME, else ~/.hermes>/skills/switchfield/<run-id>/`, give `build-command` the skills as `switchfield/<run-id>/<name>`, and add no prompt text. `:skill-copy` keeps `:home-env` and `:home`, and its `:directory` ends with the run id.
- Produces: `(runner/skill-home env decl)` → path, and `(runner/remove-run-skills! home decl run-id)`.

- [ ] **Step 1: Write the failing tests** — `hermes-skills-are-run-scoped`: with run id `"r1"` and `[:acd :team/review]`, `:argv` contains `"--skills" "switchfield/r1/acd" "--skills" "switchfield/r1/team/review"` and `:stdin` contains neither. `skill-home`: `HERMES_HOME` wins, else `<user.home>/.hermes`. Runner, using a temp `HERMES_HOME` (stub the env read): files exist during the step; the `r1` folder is gone after success, after `:step-failed` and after a stop; a sibling run's folder and a user skill are untouched.
- [ ] **Step 2: Run; expect FAIL.**
- [ ] **Step 3: Implement.** Call `remove-run-skills!` from the `release!` function `run-pipeline!` gives `with-stopping`. It deletes only `skills/switchfield/<run-id>`, without following links.
- [ ] **Step 4: Run CI; expect 0 failures.**
- [ ] **Step 5: Real check.** Build the jar (`clojure -T:build uber`) and run a one-step pipeline with a skill on each of Hermes, Codex and Crush in a scratch project; each writes the skill's secret word, and `~/.hermes/skills/switchfield/` holds no folder for the run afterwards.
- [ ] **Step 6: Update the docs**, including that a killed run can leave its folder, safe to delete.
- [ ] **Step 7: Commit** — `fix: deliver timetable skills to Hermes`
