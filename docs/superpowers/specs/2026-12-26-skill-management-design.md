# Skill management and pre-run checks

## Intent

Skills are defined once in Switchfield and attached to agents; Switchfield
configures whatever harness runs the agent. Before running a pipeline,
Switchfield checks that it can be finished.

## Pre-run checks

A run already refuses to start on an unknown agent, harness or prompt, an
unreadable prompt, or a command the plugin rejects. Add:

- an agent's skill that is not defined;
- a defined skill with no folder, or no `SKILL.md`, in the timetable
  directories;
- a harness whose program is not found.

Every problem in the pipeline is listed, each saying what the user must fix.
The same problems show in the pipeline editor. The checks are calculations over
facts gathered beforehand, as prompt texts are today.

## Keeping skills from going missing

- Deleting a skill that any agent uses stays refused (the Delete button, as
  today), and saving Raw EDN that removes one is refused too, naming the agents.
  "Any agent", because agents are shared between pipelines.
- Removing a branch override is allowed even if it leaves an agent broken. The
  pre-run check reports it and the user fixes it before running.
- Files edited or deleted by hand are covered by the pre-run check.

## Delivery

A plugin declares how its tool takes skills; Switchfield does the rest.

| Plugin | Delivery |
|---|---|
| opencode, Kiro, Claude Code | As today: folder copied, agent file refers to it |
| Codex, Crush | Folder copied to `.agents/skills/`, skill named in the prompt |
| Hermes | Folder copied to `~/.hermes/skills/switchfield/<run>/`, passed with `--skills`, removed when the run ends (proposed) |

Hermes skills are used through `--skills`, never the prompt. Tested with 0.21.4:
a skill only in the project is `Unknown skill(s)` unless the project root is in
`skills.trusted_project_dirs`, by name or by path, and each run worktree is a new
root. A skill in a subfolder of `~/.hermes/skills/` loads with
`--skills switchfield-probe/demo/zebra-word`. `HERMES_HOME`, when set, replaces
`~/.hermes`. A folder per run keeps concurrent runs apart; one left by a killed
run is harmless and can be deleted.

A copied skill replaces a same-named folder at the destination. The agent may
also see other skills there or in the user's own setup: skills are delivered,
not restricted.

## Approaches

- **Copy the folder, plugin declares where (chosen).** Keeps the skill's other
  files and loads on demand; plugins stay calculations.
- **Paste `SKILL.md` into the prompt.** Works for every tool, but drops the
  other files and always uses context.

## Not included

Restricting an agent to only its skills on tools that cannot do it.
