---
title: "Hermes only loads skills installed in its own home, so each run installs a temporary copy"
author: Tim
date: 2026-12-27
branch: claude/skill-management
cost: { minutes: 88, tokens: 391568 }
id: l-bd62d844
scope: repo
status: active
src: agent
touches:
  - README.org
  - doc/manual.org
  - doc/plugins/crush.org
  - resources/timetable/example-harnesses.edn
  - src/selfdidactic/plugins/crush.clj
  - src/selfdidactic/timetable.clj
  - test/selfdidactic/plugins/crush_test.clj
  - test/selfdidactic/ui/timetable_service_test.clj
  - doc/plugins/claude.org
  - doc/plugins/codex.org
---

## Decided
Skills defined in the timetable reach Hermes through its --skills flag, not the prompt (the user was explicit about this). Because the flag only finds installed skills, each run copies them into a run-named folder under Hermes' own home and removes it when the run ends. The user approved writing there.

In the code: the `skills` var in src/selfdidactic/plugins/hermes.clj; `skill-home` and `remove-run-skills!` in src/selfdidactic/runner.clj.
Tests that run or review a pipeline pretend its harness program is found, because CI installs no agent CLIs. The pre-run check refuses a missing program on purpose, so the fix is in the tests, not the check.

## Tried and ruled out
A skill that exists only in the project (.hermes/skills or .agents/skills), by name or absolute path, gives "Unknown skill(s)" unless the folder is in skills.trusted_project_dirs, and every run uses a new worktree. Verified on Hermes 0.21.4.

## Watch out
An active profile (`hermes profile use`, or -p) moves the home to <home>/profiles/<name>, even when HERMES_HOME points at the root, so the copy has to follow it.
In runner tests, stubbing harness/start also stubs git, which runs through it; stub only non-git argv or the violation checks pass without checking anything.
Such tests pass on a developer machine that has the CLIs and fail only in CI, even when the harness launch itself is stubbed. Reproduce by running the suite with a PATH that omits every agent program, including ones installed in `/usr/bin` such as `kiro`.

In the code: stub `command-found?` in `src/selfdidactic/harness.clj`; a test about detection, like those in `test/selfdidactic/ui/timetable_service_test.clj`, must restore the real function.
