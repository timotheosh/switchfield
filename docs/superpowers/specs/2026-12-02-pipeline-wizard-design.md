# Pipelines: read-only view and draft-based wizard — design (CSA-6733 follow-up)

Amends `2026-12-02-web-ui-design.md`. Where this document disagrees, this one wins for the Pipelines tab.

## Intent and the why
The Pipelines tab opens a pipeline straight into edit mode, so you edit "whether you want to or not". Make it a read-only view by default; changing a pipeline happens only in a wizard that works on a draft.

## Goals
- Pipelines tab starts with nothing selected. No pipelines defined: "No pipelines yet" and **New pipeline**. Otherwise a list of pipelines (repo/branch badge, draft badge when a draft exists).
- Opening a pipeline shows a read-only graph: arrows, problems on nodes, run status, Run/Resume/Restart, and the item buttons (Delete, Create/Remove branch override). No reorder, concurrent or redirect controls.
- **Edit pipeline** and **New pipeline** open the wizard. Steps: (1) name (new only), (2) steps: add agent step / add command step, remove, reorder, edit fields (agent, prompt, verdict, command args), (3) concurrent groups and redirects, (4) review: validation problems for the draft, the fragment file that will be written, the resulting EDN, then **Save**.
- The wizard edits an in-memory draft. Nothing touches the real fragments until Save. **Cancel** discards the draft after a confirmation.
- The draft is saved to disk after about 3 s of idle, and immediately whenever another action is chosen (another tab, another pipeline, Save-review step, page hidden). Reopening a pipeline that has a draft offers **Resume draft** or **Discard draft**.
- "Nothing in Datalevin": the UI still never reads Datalevin; "nothing" means no pipelines defined and no run record for the branch, and then the Pipelines tab shows only the empty state.

## Non-goals
Multi-user drafts; comment preservation inside a pipeline's `:steps` on Save (see below); prompt text editing; server-side edit lock (unchanged: UI-only).

## Decisions and constraints
- **Draft location:** `<branch dir>/logs/drafts/<name>.edn` (one file per pipeline name; new pipelines use the typed name). `logs/` is the one place the runner's snapshots, watchers and rollbacks ignore (README: `db/` and `logs/` are not snapshotted, watched or rolled back) and it is gitignored, so an autosave can never look like an out-of-jurisdiction change during a run. The timetable loader reads only `*.edn` directly in the branch dir, so a drafts subdirectory is never loaded as a fragment.
- **Save semantics:** existing pipeline: `:assoc-in [:pipelines <name> :steps] <draft steps>` through the existing path rules; new pipeline: `:assoc-in [:pipelines <name>] <draft>`. Comments inside the replaced `:steps` vector are lost; comments elsewhere in the file survive. Save of an unchanged draft is a no-op. After Save the draft file is deleted.
- **Validation:** the review step shows problems for the draft by previewing the op in memory (refactor `timetable-service/apply-ops!` to expose a preview that returns the view without writing). Saving an invalid draft is allowed, as with all edits today.
- **API (EDN, all POSTs carry `:branch`, same guards as today):** `GET /api/timetable` view gains `:drafts {name {:value .. :saved-at ..}}`; `POST /api/draft` `{:name :value}` writes a draft; `POST /api/draft/discard` `{:name}`; `POST /api/preview` `{:ops [...]}` returns problems without writing. Draft names must satisfy `valid-item-name?`; every write is confined to `<branch dir>/logs/drafts/` with the same canonical-path guard as fragments.
- **Lock:** the wizard cannot be opened while the lock is `:running`; if a run starts while it is open, Save is disabled with the existing banner and the draft stays on disk.
- **Wizard operations are pure functions** over the draft pipeline value (in `model.cljc`, JVM-tested): add/remove/move step, set concurrent, set redirect, set step field.
- The existing live-edit canvas controls move into the wizard unchanged in behavior (reorder, concurrent, redirect select, drag handle), now writing to the draft instead of POST /api/apply.

## Approaches considered
- **A. Draft in the browser (localStorage):** simplest, but not on disk, not shared between browsers, lost with site data.
- **B. Draft file inside the branch dir next to fragments:** visible on disk, but the runner's out-of-jurisdiction watcher would flag an autosave during a run and the loader could pick it up.
- **C. Draft under `logs/drafts/` (chosen):** on disk as asked, invisible to snapshots and watchers, never loaded as a fragment. Cost: a slightly odd home name.

## Left to the builder
Wizard component layout, the exact idle timer implementation (debounce 3 s), wizard step navigation details, list/empty-state styling.

## Required tests
JVM: draft write/read/discard confined to `logs/drafts/` (a name like `../x` refused); preview returns problems without writing; each pure wizard operation; Save of unchanged draft is a no-op op list. Browser check: read-only view has no edit controls; wizard autosaves after idle; reopening offers Resume/Discard.
