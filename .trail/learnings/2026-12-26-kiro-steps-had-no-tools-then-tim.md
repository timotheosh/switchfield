---
title: "Kiro steps had no tools, then no approvals"
author: Tim
date: 2026-12-26
branch: claude/elegant-elbakyan-404d3c
cost: { minutes: 1, tokens: 1311 }
id: l-d33ddc7c
scope: repo
status: active
src: agent
touches:
  - "src/selfdidactic/plugins/kiro.clj#agent-profile"
---

A generated Kiro agent profile needs "tools": ["*"] or the agent has no tools. kiro-cli 3.14.0 also ignores --trust-tools for that profile (tried fs_read,fs_write and read,write,shell; both denied), so the harness's list is repeated as allowedTools, with execute_bash written as shell. Chosen over hardcoding read/write so trust settings keep their meaning. Kiro exits 0 on a denial, so the step is recorded ok; check the step log, not the status.
