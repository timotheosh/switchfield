---
title: Agent hooks from your personal setup can get a whole pipeline step rolled back
author: Tim
date: 2026-12-26
branch: claude/hungry-darwin-d5bf8a
cost: { minutes: 1, tokens: 2209 }
id: l-c93f1a13
scope: repo
status: active
src: agent
---

## Decided
Claude Code and Codex harnesses keep the user's own config by default, because switching it off also drops their model and tools. The plugin docs give the extra arguments that switch it off.
In the code: claude `--setting-sources project,local`; codex `--ignore-user-config --disable hooks`; both probed with real pipeline runs.

## Tried and ruled out
Widening :writes to cover the hook files, because it takes folders only and fails with :bad-writes-prefix. Ignoring them in .gitignore, because hooks also edit the ignore files and the step fails with out-of-jurisdiction.

## Watch out
The failure looks like a plugin bug ("Restore did not reproduce the snapshot"), but the cause is hook output in the work dir. Claude's acceptEdits let touch run, and a denied command still exits 0.
In the code: run unit tests with `clojure -T:build ci`, because `clojure -M:test` only opens a REPL that waits for input.
