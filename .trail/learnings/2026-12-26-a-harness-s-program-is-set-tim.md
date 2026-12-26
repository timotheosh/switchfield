---
title: "A harness's program is set by its command alone, with no separate path override"
author: Tim
date: 2026-12-26
branch: claude/run-box
cost: { minutes: 27, tokens: 171374 }
id: l-921b3711
scope: repo
status: active
src: agent
touches:
  - README.org
  - doc/plugins/opencode.org
  - doc/plugins/writing-a-plugin.org
  - docs/superpowers/plans/2026-12-25-stop-run.md
  - docs/superpowers/specs/2026-12-25-stop-run-design.md
  - src-cljs/switchfield/ui/live.cljs
  - src-cljs/switchfield/ui/run.cljs
  - src-cljs/switchfield/ui/state.cljs
  - src/selfdidactic/cli.clj
  - src/selfdidactic/harness.clj
---

## Decided
The user dropped the per-agent and per-harness path overrides. Each harness, built-in ones included, has one editable command: a program on PATH or a path to it. A harness whose program is not found is marked and cannot be picked for an agent. The file picker is in the desktop app only.
In the code: `:command` in harnesses.edn; `command-found?` in selfdidactic.harness; `chooseCommand` in ui/desktop.clj.

## Tried and ruled out
Keeping a harness path beside its command: two settings for one thing. A file picker inside the web page: a browser cannot give a file's real location, and building one would make the local server list the user's folders.

## Watch out
An old `:path` in a project's agents.edn or harnesses.edn is ignored without a warning; rename it to `:command` on a harness. Not found only affects what can be picked, so a run still fails when the step starts.
