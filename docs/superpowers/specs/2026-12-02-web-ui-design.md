# Switchfield web UI — design (CSA-6733)

## Intent
A local, single-user web UI to **author** pipelines visually and **run** them,
because EDN fragments make step order, redirects and concurrent groups hard to
see, and watching a long run from the CLI is opaque. `switchfield --ui` starts
a localhost server for one project root.

## Goals
- Graph canvas is the primary pipeline editor, tied to pipeline operations:
  drag to reorder steps, group steps as concurrent, set a redirect target.
  Steps are nodes, redirects back-arrows, concurrent groups boxes. Layout
  follows the pipeline; no free positioning.
- Agents, harnesses, prompts get plain form/text panels (no graph).
- Each item shows which fragment wins (repo-wide `.switchfield/` vs
  `.switchfield/<branch>/`). The raw-EDN tab edits the actual source fragment,
  never a merged timetable.
- Validation problems (existing timetable/pipeline validation, e.g.
  `:concurrent-writes`) shown on the offending node as you edit.
- Run a pipeline; run view shows stages progressing on the same graph, with
  violations, redirect counts, step logs, exit code.
- Resume is the default for an unfinished run; `--restart` is behind an
  explicit confirmation whose text follows what the CLI does (checked against
  `runner/reconcile!`, `git/reset-to-tree!`, `snapshot`): it names the work dir
  (the run's worktree, or the project root for an in-place run) and says that
  it restores the work directory to the run's starting snapshot, including
  removing files created since then, which loses completed stages' work and
  any uncommitted or untracked changes. Gitignored files are left alone (the
  snapshot honors .gitignore). Kept: Datalevin
  history (old run marked superseded), run records and logs, refs, HEAD, the
  index and (worktree mode) the main checkout. In-place runs also revert
  `.switchfield/` fragments edited since the run began, because the snapshot
  includes them; the dialog warns about that. The UI always restarts in the
  saved run's mode, so the CLI's mode-mismatch case (start a fresh run and
  leave the old worktree alone) never arises.
- **Editing is disabled while the pipeline is running** (see Constraints).

## Non-goals
Auth, multiple repos, hosting, multi-user (all phase 2: shared server).
Rewriting any runner logic in ClojureScript. A new execution path.

## Anti-goals
Saving that mangles hand-written EDN (comments, formatting, unrelated keys).
A UI that can start a run the CLI would refuse, or bypass the lock.

## Constraints
- **Run = subprocess of the existing CLI.** Lock file, resume, `--restart`,
  exit codes 3/4/5, violations rollback behave exactly as today.
- **Edit lock (UI only).** "Running" = the branch's `lock` file is held by a
  live pid (`pipeline/lock-problem` distinguishes `:run-in-progress` from
  `:stale-lock`). While running, edit controls are disabled in the UI. No
  server-side enforcement (user's decision: keep it simple). A stale lock is
  shown as such and does not disable editing; clearing it stays `--force-unlock`.
- Editing is allowed whenever there is no live lock (paused, failed, finished,
  stale lock), including the raw-EDN tab and forms. No resume warning: the
  runner already handles changed fingerprints on resume.
- Server binds 127.0.0.1 only.
- `clojure -T:build ci` runs the front-end compile (shadow-cljs, so Node/npm
  is required wherever it builds) and bundles the assets into the one uberjar.
  Compiled JS is not committed.

## Approaches considered
- **A. JDK `httpserver` + plain HTML/JS, no build step** — smallest, but a rich
  graph editor is a stretch by hand.
- **B. Clojure server + ClojureScript/React app (shadow-cljs)** — real graph
  canvas; adds a second toolchain. **Chosen** because the diagram being the
  editor is the point.
- **C. Separate Node/TS front end** — best ecosystem, but two build systems and
  a JSON API to keep stable; most overhead for a local tool.

## Decided by the user
Local tool, just them; shared server is phase 2. Approach B. Both editing and
running. Editing disabled while running (UI only). Front-end compiled in `ci`.

## Builder's calls (mine, not yet confirmed by the user)
- Canvas primary, raw-EDN fallback tab for anything the graph can't express.
- Saves are minimal rewrites that preserve comments/formatting (a
  rewrite-clj-style zipper over the existing EDN); this is the riskiest part.
- Progress by polling (SSE only if polling proves inadequate), sourced from the
  run's `.edn` record (`runs/<run-id>.edn`), plus Datalevin
  (`selfdidactic.state`) only where the view needs what the record lacks.
- HTTP server library, JSON vs EDN wire format, React wrapper (reagent/helix),
  graph library (e.g. React Flow): left to the builder.

## Answers from the builder check
Found in the code:
- Live progress: the runner appends each entry (header, attempts, redirects,
  terminal) to `runs/<run-id>.edn` as it goes; the record alone drives the run
  view. Datalevin is investigated only if a field the view needs is missing
  from the record; concurrent read access is not assumed or checked upfront.
  A CLI-started run is attachable read-only the same way.
- Validation is pure (`timetable/problems`, spec `explain-data`), so it runs on
  unsaved in-memory edits; problems carry spec paths, which the UI maps to nodes.
  Pipeline-level problems without a step path show on the pipeline header.

My calls (flagged for the user):
- Edits write to the winning fragment for the item; creating a branch override
  is an explicit action. "Current branch" = checked-out HEAD.
- Graph edits only what it understands; anything else (reader tags, computed
  forms, unknown shapes) opens in the raw-EDN tab. rewrite-clj is an acceptable
  new dependency.
- Create, edit and delete are in scope for all item types. Deleting an item
  that only exists in a branch override is a plain delete; deleting a branch
  override of an item that also exists repo-wide is labeled **Remove branch
  override** and says the repo-wide definition will show again; forms are hand-built.
- UI detects an unfinished run per branch and offers Resume / Restart(confirm).
  Stopping the UI server leaves a running child alone (lock still protects it).
- Target: current Chrome/Firefox.

## Left to the builder
Endpoint shapes, exact fragment-write strategy, how step logs are paged,
layout algorithm for the graph, and test strategy beyond the one requirement
below.

## Required test
A commented-EDN fixture proving a visual edit preserves unrelated text
(comments, formatting, other keys) byte for byte.
