# Live run view: design

Date: 2026-12-25. Status: approved 2026-12-25.

## Intent

A running pipeline shows only stage status. The user wants to watch what the
working agent is doing, including its reasoning where the harness sends it.
Structured events are part of the plugin API, so later plugins (Claude, Codex)
reuse them.

## Goals

- While a run is going: pipeline in a left sidebar, the selected stage's live
  log in the main area.
- The sidebar and log stay after the run ends, until closed.
- One shared events module. A plugin adds only what is specific to its harness.
- opencode, Kiro and Hermes emit structured events.
- Verdicts, findings, violations and retries behave as they do now.

## Non-goals

- Claude and Codex plugins (the API must leave room for them).
- Talking to an agent mid-run, or ACP server mode.
- Choosing models or reasoning levels for the user.

## Approaches

1. **Plain-text tail.** Least code, every harness, but no separation of
   thoughts, tool calls and replies.
2. **Structured events, shared module + per-plugin translator.** Chosen.
3. **Sidebar only, log after each step.** No view of the running agent.

## Design

### Events module: `selfdidactic.plugins.events`

Calculations only. It owns the common event shape, which is plain data:

| `:kind` | keys |
|---|---|
| `:thought`, `:message` | `:text` |
| `:tool-call` | `:id` `:name` `:input` |
| `:tool-result` | `:id` `:output` `:error?` |
| `:reply` | `:text` (the harness's own final answer) |
| `:error` | `:text` |
| `:raw` | `:text` (a line that is not JSON) |

It also does everything that is the same for every harness:

- split output into complete lines and parse JSON (a bad line becomes `:raw`,
  never an exception);
- run the plugin's translator over each line;
- join adjacent `:thought` or `:message` fragments (Kiro sends small chunks);
- compute the reply text: `:reply` if present, else the `:message` texts in
  order;
- treat output of a harness without a translator as `:raw` (command steps and
  future plain plugins get a live view for free).

### Plugin API

One new optional var beside `build-command`, `agent-profile`, `exit-reasons`:

```clojure
(defn translate
  "Calculate the common events (a seq, possibly empty) in one parsed JSON line."
  [line] ...)
```

The plugin's `build-command` adds its own streaming flags. A plugin without
`translate` behaves as today. `doc/plugins/writing-a-plugin.org` documents both.

| Plugin | Command change | Reasoning |
|---|---|---|
| opencode | add `--format json --thinking` | Yes, with a reasoning variant such as `#high`; whole blocks |
| Kiro | add `--output-format stream-json` (ACP events) | Yes; small chunks |
| Hermes | `chat --query-file - --format stream-json --yolo` | No: Hermes leaves it out of this protocol |

The Kiro and opencode shapes come from real runs; Hermes from its 0.21.4 source
(`hermes_cli/stream_json.py`), not yet from a run. Keep a captured sample of each
as a test fixture.

Hermes changes beyond output format:

- `--yolo` keeps today's behaviour: `-z` bypasses approvals, `chat` denies
  dangerous commands without it.
- The prompt moves from argv to stdin.
- Exit reasons become `{1 :failed, 130 :interrupted}`.
- `--skill` in the built-in harness becomes `--skills`; check `-m`/`-s` in `chat`.

### Runner

- A step's stdout and stderr go straight into files under
  `.switchfield/<branch>/logs/<log-id>/`, one pair per attempt, redirects
  included. These are kept. `harness/start` takes the paths as options and keeps
  its temp files otherwise.
- At step start the record gains an entry naming the step and its files.
  Concurrent steps each get one.
- After exit, the step's `:out` is the reply text from the events module. The
  run record, verdict parsing and artifacts see what they see now.

### Failures

- **Display problems never fail a step.** An unknown event type or unreadable
  line is shown as `:raw`. If the server or UI cannot read a log, only the view
  shows an error.
- **Logging problems never fail a step.** If a log file cannot be created, the
  runner uses a temp file as it does today and warns. That step has no live view.
- **An unreadable answer fails only a step that needs it.** Exit 0 with non-empty
  output in which `translate` recognises nothing means the harness's format has
  changed. A step with `:redirect` or `:expects` is a `:harness-error` naming the
  file, because otherwise a review could pass as having no findings. Any other
  step warns and continues.

### Server

One endpoint returns the events of a log file from a byte offset, translated
with the configured plugin, plus the next offset. It returns complete lines only
and is limited to `logs/`, like `read-log`. stderr is returned as `:raw`.

### UI

```
┌ pipeline ───────────┬ #2 :code-writer · running ───────────────┐
│ ✓ #0 test-impl      │ ▸ thought: the failing test expects…     │
│ ✓ #1 test-reviewer  │ ⚙ read src/gimel/core.clj        ▸       │
│ ● #2 code-writer    │ I'll add the missing branch.             │
│ ○ #3 code-reviewer  │                             [follow ✓]   │
└─────────────────────┴──────────────────────────────────────────┘
```

- Appears when a run starts; a close button returns to the pipeline view.
- Follows the running stage. Clicking a stage shows its latest attempt.
- Thoughts and tool input/output are collapsible. `follow` keeps it scrolled to
  the end and turns off when the user scrolls up.
- Polls on the existing 2 s cycle.
- The sidebar draws the redirect arrows and the "back to #n" label. The view
  uses the full window width.

## Testing

- Events module and each `translate`: unit tests on captured fixtures.
- Runner: a stub harness emitting JSON lines (reply, findings; unrecognised
  output on a step that needs the answer and on one that does not; a log file
  that cannot be created).
- One real run per harness before calling it done.

## Left to the builder

File and entry names, the endpoint's path, visual styling.
