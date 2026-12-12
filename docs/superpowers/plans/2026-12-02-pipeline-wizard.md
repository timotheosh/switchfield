# Pipeline Read-only View and Draft Wizard Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The Pipelines tab opens read-only; changing a pipeline happens only in a wizard that edits a draft, autosaved to disk, and written to the real fragments on Save.

**Architecture:** Pure draft operations live in `model.cljc` (JVM-tested). A new `drafts` namespace stores drafts under `<branch dir>/logs/drafts/`; `timetable-service` gains a no-write preview. The canvas is refactored to take its steps and edit callbacks as arguments, so the read-only view and the wizard share it.

**Tech Stack:** Clojure 1.12 (JDK HttpServer), ClojureScript/Reagent (existing build).

**Spec:** `docs/superpowers/specs/2026-12-02-pipeline-wizard-design.md` (amends `2026-12-02-web-ui-design.md`)

## Global Constraints

- Draft file: `<branch dir>/logs/drafts/<name>.edn`, content `{:value <pipeline map> :original <steps vector or nil> :saved-at "<iso instant>"}`; names must satisfy `model/valid-item-name?`; every write is confined to that directory (canonical-path check, as `timetable-service/write!`).
- Autosave: debounce 3000 ms idle; flush immediately on tab change, pipeline change, entering the review step, and `visibilitychange` to hidden.
- Save: existing pipeline → `{:op :assoc-in :path [:pipelines <name> :steps] :value <draft steps>}` (no op when steps equal the original); new pipeline → `{:op :assoc-in :path [:pipelines <name>] :value <draft>}`. Then discard the draft. Comments inside a replaced `:steps` vector are lost; nothing else in the file changes.
- The wizard cannot be opened while the lock state is `:running`; if one starts meanwhile Save is disabled (banner exists); the draft keeps autosaving.
- All POSTs go through `state/post!` (they carry `:branch`); the Host/Content-Type guards stay as they are; wire format EDN.
- Pipelines tab: nothing selected by default; no pipelines and no drafts → "No pipelines yet." + **New pipeline** only.
- The run view, item panels, raw tab and item buttons (Delete, Create/Remove branch override) keep their behavior.

## Review Focus

1. A draft name like `../x` or `a b`: refused, nothing written outside `logs/drafts/` (Task 2).
2. A corrupt or unreadable draft file: listed with a visible note, never crashes `GET /api/timetable` or the list (Task 2).
3. The pipeline changed on disk after the draft started (raw tab, CLI): the review step warns that Save will overwrite (Task 4).
4. A run starts while the wizard is open: Save disabled, autosave continues without any write outside `logs/` (Task 4).
5. The selected pipeline is deleted or a draft-only pipeline is discarded: the tab returns to the list, no crash (Task 3).

---

### Task 1: Pure draft operations

**Files:**
- Modify: `src/selfdidactic/ui/model.cljc`
- Test: `test/selfdidactic/ui/model_test.clj`

**Interfaces:**
- Produces (all pure, portable cljc; `draft` is a pipeline map `{:steps [step ...]}`):
  - `(draft-add-step draft step) -> draft` (appends)
  - `(draft-remove-step draft i) -> draft` (also drops `:redirect` of later steps whose `:agent` no longer appears earlier, and never leaves `:steps` shorter than 0)
  - `(draft-move-step draft from to) -> draft` (same `:to` semantics as `fragments` `:move`: final index)
  - `(draft-set-concurrent draft i on?) -> draft`
  - `(draft-set-redirect draft i agent) -> draft` (`agent` nil/"" clears `:redirect`; otherwise sets `[:redirect :agent]`, keeping other redirect keys)
  - `(draft-set-redirect-max draft i n) -> draft` (nil removes `:max`)
  - `(draft-set-step-field draft i k v) -> draft` (`v` nil dissocs; for command steps `k` is `:command` and `v` the whole `{:args [...]}` map)
  - `(draft-save-ops name draft original) -> [op ...]` per Global Constraints: `original` nil means a new pipeline; returns `[]` when `(= (:steps draft) original)`.

- [ ] **Step 1: Write failing tests** `draft-ops` in `model_test.clj`: add a command step then an agent step; `draft-move-step` 0→2 reorders; `draft-set-concurrent` toggles `:concurrent true` and removes the key when off; `draft-set-redirect` keeps an existing `:redirect {:agent :a :verdict v}`'s `:verdict` when the agent changes and clears the key on nil; `draft-remove-step` of an agent drops a later redirect that pointed at it; `draft-save-ops` returns `[]` for an unchanged existing draft, the `:steps` `:assoc-in` for a changed one, and the whole-pipeline `:assoc-in` when `original` is nil.
- [ ] **Step 2: Run** `clojure -M:test -m cognitect.test-runner -n selfdidactic.ui.model-test`; expect FAIL (vars missing).
- [ ] **Step 3: Implement** the eight functions in `model.cljc` as specified.
- [ ] **Step 4: Run the namespace's tests; expect PASS.** Commit `CSA-6733: pure draft operations`.

### Task 2: Draft storage, preview and routes

**Files:**
- Create: `src/selfdidactic/ui/drafts.clj`
- Modify: `src/selfdidactic/ui/timetable_service.clj` (add `preview-ops`; expose `branch-dir-ok?` or reuse its logic), `src/selfdidactic/ui/server.clj`
- Test: `test/selfdidactic/ui/drafts_test.clj`, extend `timetable_service_test.clj` and `server_test.clj`

**Interfaces:**
- Produces:
  - `(drafts/read-all root branch) -> {name {:value .. :original .. :saved-at ..}}` (name is a keyword; an unreadable file yields `{name {:error "<message>"}}`).
  - `(drafts/write! root branch name value original) -> {:saved-at s} | {:error ..}` and `(drafts/discard! root branch name) -> {:ok true} | {:error ..}`; both refuse invalid names and any target not directly inside `<branch dir>/logs/drafts/` (canonical-path check); creating the directories as needed.
  - `(timetable-service/preview-ops root branch ops) -> {:view view :files [rel ...]} | {:error ..}`: the same computation as `apply-ops!` without writing.
  - Server: `GET /api/timetable` view gains `:drafts`; `POST /api/draft` `{:name :value :original}`; `POST /api/draft/discard` `{:name}`; `POST /api/preview` `{:ops [...]}` → the `preview-ops` map. Malformed bodies → 400 as the existing routes (`bad-request` entries); all routes keep the detached-HEAD and `:branch` checks.

- [ ] **Step 1: Write failing tests**: write/read/discard round trip in a temp project; name `(keyword "../x")` and `:"a b"` → `{:error}` and no file anywhere outside `logs/drafts/`; a corrupt draft file → `{name {:error _}}` while other drafts load; `preview-ops` returns problems for an invalid pipeline and leaves every fragment byte-identical on disk; server: draft POST then `GET /api/timetable` contains it under `:drafts`; `POST /api/draft` with a non-map body → 400.
- [ ] **Step 2: Run** `-n selfdidactic.ui.drafts-test -n selfdidactic.ui.timetable-service-test -n selfdidactic.ui.server-test`; expect FAIL.
- [ ] **Step 3: Implement** `drafts.clj` (file content is `pr-str` of the map; `saved-at` from `java.time.Instant/now`), refactor `apply-ops!` so `preview-ops` shares its reduce and returns `:files`, and add the routes/validation in `server.clj`.
- [ ] **Step 4: Run those namespaces plus the full suite once; expect PASS.** Commit `CSA-6733: draft storage and preview endpoint`.

### Task 3: Read-only Pipelines tab

**Files:**
- Create: `src-cljs/switchfield/ui/pipelines.cljs`
- Modify: `src-cljs/switchfield/ui/canvas.cljs`, `core.cljs`, `state.cljs`, `resources/public/index.html` (list styles)

**Interfaces:**
- Consumes: `view :drafts` (Task 2), existing `panels/buttons`, `panels/new-item`, `run/controls`, `run/overlay`.
- Produces:
  - `canvas/canvas` takes one map: `{:steps :problems :pipeline-problems :pipeline :run-steps :editable? :ops}` where `:ops` is `{:move (fn [from to]) :concurrent (fn [i on?]) :redirect (fn [i agent]) :max (fn [i n])}`. When `:editable?` is false the ↑/↓, concurrent checkbox, redirect select, max input and drag handle are not rendered; the problems, arrows and run badges still are. The old direct `state/apply!` calls are removed from `canvas.cljs`.
  - `state/app` gains `:mode` (`nil` | `:view` | `:wizard`) and `:draft` (nil until the wizard opens). `show!` no longer auto-selects the first pipeline: `:pipeline` stays nil until chosen, and is reset to nil (mode nil) when it no longer exists in the merged view.
  - `pipelines/tab` renders: no pipelines and no drafts → "No pipelines yet." and **New pipeline**; otherwise a list (name, repo/branch badge, "draft" badge when `:drafts` has the name, draft-only names shown as "name (new, draft)") with **New pipeline**; selecting a pipeline sets `:mode :view` and shows the read-only canvas with the item buttons, `run/controls` and `run/log-pane`; **Edit pipeline** (or **Resume draft** / **Discard draft** when a draft exists) sits in the view header and is disabled while the lock is `:running`. **Edit pipeline**, **New pipeline** and **Resume draft** set `:mode :wizard` (the wizard itself is Task 4; until then they only set the mode and show a placeholder).

- [ ] **Step 1: Refactor `canvas.cljs`** to the map signature with `:editable?`/`:ops`, moving the op-building code out into callers (the old behavior is re-created by Task 4's wizard).
- [ ] **Step 2: Implement** `pipelines.cljs`, the `core.cljs` Pipelines case, and the `state.cljs` changes per the interfaces above.
- [ ] **Step 3: Verify**: `npx shadow-cljs compile app` with 0 warnings; the full suite via `clojure -T:build test`; in the browser against a temp git project (recipe in the earlier task reports): empty project shows only "No pipelines yet." + New pipeline; with pipelines the list shows and nothing is selected; opening one shows no edit controls but arrows, problems and Run; Delete of the selected pipeline returns to the list; the lock `:running` disables Edit/New. Commit `CSA-6733: read-only pipelines view`.

### Task 4: The wizard

**Files:**
- Create: `src-cljs/switchfield/ui/wizard.cljs`
- Modify: `pipelines.cljs`, `state.cljs`, `core.cljs`, `README.org`

**Interfaces:**
- Consumes: Task 1 draft ops; Task 2 `POST /api/draft`, `/api/draft/discard`, `/api/preview`; Task 3 canvas map signature.
- Produces: `wizard/wizard` component and `state/app` `:draft {:name :new? :value :original :step :dirty? :saved-at :preview}`.
  - Steps: 1 Name (new only; `valid-item-name?`, not an existing pipeline); 2 Steps (add agent step via select of agents plus optional prompt select from prompts, add command step with args one-per-line, remove, reorder, edit step fields through `draft-set-step-field`); 3 Concurrent and redirects (the editable canvas fed with the draft, its `:ops` calling the draft operations from Task 1); 4 Review (POST `/api/preview` with `draft-save-ops`; shows the draft's problems and pipeline-problems filtered to this pipeline, the target `:files`, the resulting EDN as `pr-str`, a warning "This pipeline changed on disk since the draft started; Save will overwrite it" when the current merged steps differ from `:original`, **Save** and **Back**).
  - Autosave per Global Constraints via one debounced timer in `wizard.cljs` plus `flush!`; `flush!` is called from the tab buttons, the pipeline-list selection, entering Review, and a `visibilitychange` listener removed on unmount. The UI shows "Draft saved <time>".
  - **Cancel** asks `js/confirm` then discards (`POST /api/draft/discard`) and returns to the list; **Save** posts `/api/apply` with `draft-save-ops` (skipped when `[]`), then discards the draft and returns to `:view` of that pipeline; Save and Edit controls are disabled while the lock is `:running` (banner exists).
  - Reopening: **Resume draft** loads `:drafts` value/original; **Edit pipeline** without a draft starts from the merged pipeline with `:original` = its steps.
- README: replace the Web UI "Editing" text so it describes the read-only view, the wizard, the draft location `<branch dir>/logs/drafts/` and the Save semantics (comments inside replaced `:steps` are lost).

- [ ] **Step 1: Implement** `wizard.cljs` and the state transitions; remove the Task 3 placeholder.
- [ ] **Step 2: Verify** `npx shadow-cljs compile app` (0 warnings) and the full suite; in the browser: create a new pipeline end to end (draft file appears under `logs/drafts/` after ~3 s idle, `git status` of the project is clean while editing, Save writes the fragment and deletes the draft); edit an existing pipeline with a commented fragment (comments outside `:steps` survive; Save of an untouched draft writes nothing); reload mid-edit and Resume draft; edit the pipeline in the Raw tab, then Review shows the overwrite warning; start a run from a terminal while the wizard is open and see Save disabled while autosave still works; Cancel discards. Report what was not verified. Commit `CSA-6733: pipeline draft wizard`.

---

## Self-Review

- Spec coverage: read-only default and empty state (T3), list/badges/draft badge (T3), wizard four steps (T4), draft on disk with idle/flush autosave (T2, T4), location under `logs/drafts` (T2), Save semantics and no-op (T1, T4), validation by in-memory preview (T2, T4), lock behavior (T3, T4), required tests (T1, T2 JVM; T3, T4 browser), name validation and confinement (T2).
- Not in the spec but needed: the `:original` snapshot and overwrite warning (stale draft), and `preview` returning `:files` for the review step.
- Calls left open by the spec and made here: draft file format, debounce 3000 ms, the canvas map signature, Resume/Discard UI placement, add/remove step in the wizard (the spec listed them under step 2).
