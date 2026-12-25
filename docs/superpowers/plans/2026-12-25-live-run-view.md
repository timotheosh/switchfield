# Live Run View Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Show the running pipeline in a sidebar with the working agent's live events (thoughts, tool calls, replies) beside it.

**Architecture:** One `.cljc` module owns a common event shape; each plugin adds a pure `translate` function. The runner sends agent output straight to kept files and derives the step's reply from them. The server translates new bytes on request and the UI polls.

**Tech Stack:** Clojure 1.12, data.json, JDK HttpServer, ClojureScript + Reagent, clojure.test.

**Spec:** `docs/superpowers/specs/2026-12-25-live-run-view-design.md`

## Global Constraints

- No new dependencies.
- Display and logging problems never fail a step.
- An unreadable answer fails only a step with `:redirect` or `:expects`.
- Verdicts, findings, violations and retries behave as they do now.
- Calculations stay pure; I/O stays in runner, harness, server and UI.
- **Ask the user before every `git commit`** (commits are GPG-signed). Each "Commit" step means: stage, then ask.

Test command for one namespace (all tests: `clojure -T:build test`):

```bash
clojure -M:test -m cognitect.test-runner -n selfdidactic.plugins.events-test
```

If it fails on missing Java classes, run `clojure -T:build test` once first.

## Review Focus

1. A very long single line (a tool result of megabytes): the view stays usable and the server does not stall (Task 6).
2. A log ending in a half-written line, or half a UTF-8 character: nothing garbled, shown on a later poll (Task 6).
3. A crashed or timed-out agent whose error arrives as a JSON event: the record still says why (Task 5).
4. A second run or a branch switch while the view is open: old events are not mixed with new ones (Task 7).
5. A harness printing a warning line among its JSON: shown as raw, reply unaffected (Task 1).

---

### Task 1: Events module

**Files:**
- Create: `src/selfdidactic/plugins/events.cljc`
- Test: `test/selfdidactic/plugins/events_test.clj`

**Interfaces — Produces:**
- Event: `{:kind k ...}` with `:thought`/`:message`/`:reply`/`:error`/`:raw` carrying `:text`; `:tool-call` `:id :name :input`; `:tool-result` `:id :output :error?`.
- A translator is `(fn [parsed-json-map-with-keyword-keys])` returning a seq of events (`[]` for a known line with nothing to show) or `nil` for an unknown one.
- `(events translate text)` → vector (JVM only). `translate` nil: every line is `:raw`. A line that is not a JSON object, an unknown line, or one that makes `translate` throw becomes `:raw`.
- `(coalesce events)` → vector; joins adjacent `:thought` or adjacent `:message` texts with `""`. Available to CLJS.
- `(reply events)` → the last `:reply` text; else the coalesced `:message` texts joined with `"\n"`; else `nil`.

- [ ] **Step 1: Write the failing tests**

```clojure
(defn- tr [{:keys [t x]}] (case t "m" [{:kind :message :text x}] "skip" [] "boom" (throw (Exception.)) nil))

(deftest translation
  (is (= [{:kind :message :text "a"}] (e/events tr "{\"t\":\"m\",\"x\":\"a\"}\n{\"t\":\"skip\"}\n")))
  (is (= [{:kind :raw :text "Warning: x"}] (e/events tr "Warning: x\n")))
  (is (= [{:kind :raw :text "{\"t\":\"new\"}"}] (e/events tr "{\"t\":\"new\"}\n")))
  (is (= [{:kind :raw :text "{\"t\":\"boom\"}"}] (e/events tr "{\"t\":\"boom\"}\n")))
  (is (= [{:kind :raw :text "plain"}] (e/events nil "plain\n"))))

(deftest replies
  (is (= "ab" (e/reply [{:kind :message :text "a"} {:kind :message :text "b"}])))
  (is (= "a\nb" (e/reply [{:kind :message :text "a"} {:kind :tool-call} {:kind :message :text "b"}])))
  (is (= "final" (e/reply [{:kind :message :text "a"} {:kind :reply :text "final"}])))
  (is (nil? (e/reply [{:kind :raw :text "x"}]))))
```

- [ ] **Step 2: Run; expect FAIL** (namespace not found).
- [ ] **Step 3: Implement** the signatures above. JSON parsing and `events` go behind `#?(:clj ...)`.
- [ ] **Step 4: Run; expect PASS.**
- [ ] **Step 5: Commit** `feat: common agent event module`

### Task 2: opencode and Kiro translators

**Files:**
- Modify: `src/selfdidactic/plugins/opencode.clj`, `src/selfdidactic/plugins/kiro.clj`
- Test: their `_test.clj` files; fixtures `test/fixtures/events/{opencode,kiro}.jsonl` (already captured from real runs)

**Interfaces — Consumes:** Task 1. **Produces:** `opencode/translate`, `kiro/translate`.

opencode (`:type`, data in `:part`):

| line | events |
|---|---|
| `step_start`, `step_finish` | `[]` |
| `text` | `:message`, text `(:text part)` plus `"\n"` |
| `reasoning` | `:thought`, same way |
| `tool_use` | `:tool-call` (`:id part`, `:tool part`, `[:state :input]`) then `:tool-result` (`[:state :output]`, `:error?` when `[:state :status]` is `"error"`) |
| `error` | `:error`, the line's `:error` rendered as a string |

Kiro (`:type`, data in `:data`):

| line | events |
|---|---|
| `runStarted`, `metadata`, `runFinished` | `[]` |
| `sessionUpdate` `agent_message_chunk` / `agent_thought_chunk` | `:message` / `:thought`, `[:update :content :text]` |
| `tool_call` | `:tool-call`: `:toolCallId`, `:title`, `:rawInput` |
| `tool_call_update` with status `completed` or `failed` | `:tool-result`: `:toolCallId`, `:rawOutput`, `:error?` on `failed` |
| other `tool_call_update` | `[]` |

`build-command` gains `"--format" "json" "--thinking"` (opencode) and `"--output-format" "stream-json"` (Kiro), after the fixed subcommand arguments and before model and `:extra-params`.

- [ ] **Step 1: Write failing tests**, and update the existing argv expectations in both test files and `plugins/contract_test.clj`:

```clojure
(deftest translates-a-real-run
  (let [evs (e/events sut/translate (slurp "test/fixtures/events/opencode.jsonl"))]
    (is (not-any? #(= :raw (:kind %)) evs))
    (is (some #(= :thought (:kind %)) evs))
    (is (some #(= :tool-call (:kind %)) evs))
    (is (str/includes? (e/reply evs) "4 and 29"))))
```

The Kiro test is the same with its fixture and `(str/includes? (e/reply evs) "33")`.

- [ ] **Step 2: Run both namespaces; expect FAIL.**
- [ ] **Step 3: Implement** the two tables.
- [ ] **Step 4: Run both and the contract test; expect PASS.**
- [ ] **Step 5: Commit** `feat: structured events for opencode and Kiro`

### Task 3: Hermes

**Files:**
- Modify: `src/selfdidactic/plugins/hermes.clj`, `src/selfdidactic/timetable.clj` (built-in `:skill` parameter `"--skill"` → `"--skills"`)
- Test: `test/selfdidactic/plugins/hermes_test.clj`, fixture `test/fixtures/events/hermes.jsonl`

**Interfaces — Produces:** `hermes/translate`; `build-command` → `{:argv [...] :stdin prompt}`.

argv: `[command "chat" "--query-file" "-" "--format" "stream-json" "--yolo" <model> <skills> <extra-params>]`. Exit reasons: `{1 :failed, 130 :interrupted}`.

| `:type` | events |
|---|---|
| `system` | `[]` |
| `text` | `:message`, `:text` |
| `tool_use` | `:tool-call`: `:tool_call_id`, `:name`, `:input` |
| `tool_result` | `:tool-result`: `:tool_call_id`, `:output`, `:is_error` |
| `result` | `:reply` `:text`, plus `:error` when `:error` is present |

- [ ] **Step 1: One real run** to capture the fixture (uses model quota; ask the user first), from an empty scratch directory containing `nums.txt`:

```bash
echo "Read nums.txt and say which two numbers sum closest to 30." | hermes chat --query-file - --format stream-json --yolo > hermes.jsonl
```

Check that it exits 0, that the lines match the table, and that `hermes chat` accepts `-m` and `--skills`. Also confirm `--yolo` is what `-z` did. If any differs, stop and tell the user.

- [ ] **Step 2: Write failing tests:** the argv above with model `"m"` and skill `:acd`; `:stdin` equals the prompt; the fixture test as in Task 2 (no `:thought` assertion). Replace the old `--oneshot=` expectations.
- [ ] **Step 3: Run; expect FAIL.**
- [ ] **Step 4: Implement.**
- [ ] **Step 5: Run hermes, contract and timetable tests; expect PASS.**
- [ ] **Step 6: Commit** `feat: structured events for Hermes`

### Task 4: Harness writes kept files

**Files:**
- Modify: `src/selfdidactic/harness.clj` (`start`)
- Test: `test/selfdidactic/harness_test.clj`

**Interfaces — Produces:** `start` accepts `:out-file` and `:err-file` (path strings). Parent directories are created; the files are kept; `:out`/`:err` are returned as before. If either cannot be created, temp files are used and the result carries `:log-failed <message>`.

- [ ] **Step 1: Write failing tests:**

```clojure
(deftest keeps-output-files
  (let [d (str (java.nio.file.Files/createTempDirectory "h" (make-array java.nio.file.attribute.FileAttribute 0)))
        r (sut/start ["sh" "-c" "echo hi; echo no >&2"] d {:out-file (str d "/l/o") :err-file (str d "/l/e")})]
    (is (= ["hi\n" "no\n"] [(:out r) (:err r)]))
    (is (= "hi\n" (slurp (str d "/l/o"))))))

(deftest unwritable-log-still-runs
  (let [r (sut/start ["sh" "-c" "echo hi"] "." {:out-file "/dev/null/x/o" :err-file "/dev/null/x/e"})]
    (is (= :ok (:process r)))
    (is (= "hi\n" (:out r)))
    (is (:log-failed r))))
```

- [ ] **Step 2: Run; expect FAIL.**
- [ ] **Step 3: Implement.** Only temp files are deleted in `finally`.
- [ ] **Step 4: Run; expect PASS.**
- [ ] **Step 5: Commit** `feat: harness can keep output files`

### Task 5: Runner records live files and reads the reply

**Files:**
- Modify: `src/selfdidactic/plugins.clj`, `src/selfdidactic/runner.clj` (`launch-member!`, `run-attempt!`)
- Create: `test/selfdidactic/plugins/fake_events.clj`
- Test: `test/selfdidactic/runner_test.clj`

**Interfaces — Consumes:** Tasks 1, 4. **Produces:**
- `(plugins/translator config)` → the plugin's `translate` fn or `nil`. Command steps always use `nil`.
- Record entry, appended for every member **before** the first watch snapshot: `{:entry :step-log :step i :plugin "<name>"-or-nil :out path :err path}`.
- Files: `<dir>/logs/<log-id>/step-<i>.<interval>.out` and `.err`.

After a member exits, when its translator is non-nil:
- `:out` becomes `(or (events/reply evs) "")`.
- `:error` event texts are appended to `:err`.
- Unreadable = process `:ok`, raw output non-blank, and `reply` is nil. (Stricter than "nothing recognised": it also catches a renamed text event.)
- Unreadable and the step has `:redirect` or its agent has `:expects`: `:process :harness-error`, `:err` names the `.out` file, and no `:malformed-output` violation is added, so the step is not retried.
- Unreadable otherwise: `log/warn` naming the file.
- `:log-failed`: `log/warn`.

- [ ] **Step 1: Add the fake plugin** (same as `fake.clj`, plus):

```clojure
(defn translate [{:keys [type text]}]
  (case type "text" [{:kind :message :text text}] "error" [{:kind :error :text text}] nil))
```

- [ ] **Step 2: Write failing tests** using `setup!`, `run-it!` with `{:config {:plugin "fake-events"}}` and `script-agent`:
  - `reply-comes-from-events`: script echoes a `text` line holding an edn block with one finding; agent `:expects :findings` → `:success`-path attempt, `:out` is the text, no violations.
  - `record-names-the-live-files`: a `:step-log` entry precedes the `:attempt`, and `(slurp (:out entry))` is the raw JSON.
  - `unreadable-answer-fails-a-step-that-needs-it`: script echoes `{"type":"new"}`; agent `:expects :findings` → status `:step-failed`, one attempt, `:process :harness-error`.
  - `unreadable-answer-is-tolerated-elsewhere`: same script, no `:expects`/`:redirect` → `:success`.
  - `crash-keeps-the-error-event`: script echoes an `error` line `"bad key"` and exits 1 → `:err` contains `"bad key"`.
  - `unwritable-log-does-not-fail`: create a plain file at `<dir>/logs` before the run → `:success`. If another runner write needs that directory, make only the step's `.out` path a directory instead.
- [ ] **Step 3: Run; expect FAIL.**
- [ ] **Step 4: Implement.** The interval number is `(:interval interval)` from `intervals` in `run-attempt!`; it is not in the member context yet, so pass it to the launch plan. Fix any existing test that compares the whole entry sequence.
- [ ] **Step 5: Run runner tests, then all; expect PASS** (including `worktree-run-does-not-flag-the-runners-own-step-log`).
- [ ] **Step 6: Commit** `feat: stream agent output to the run's logs`

### Task 6: Events endpoint

**Files:**
- Modify: `src/selfdidactic/ui/runs.clj`, `src/selfdidactic/ui/server.clj`
- Test: `test/selfdidactic/ui/runs_test.clj`, `server_test.clj`

**Interfaces — Produces:**
- `(runs/read-chunk dir path offset done?)` → `{:text s :offset n}`: whole lines only, at most 262144 bytes per call; with `done?` the unterminated tail is included. A single line longer than the limit is returned cut, so the offset always advances. Same containment rule as `read-log` (share it).
- `GET /api/events?<offset>:<path>` → `{:events [...] :offset n}`. The plugin comes from the record's `:step-log` entry naming that path (`:out` translated; `:err` and command steps raw). A path in no entry: 404. `done?` is true unless the lock is `:running`. Each `:text`/`:output` is cut at 20000 characters.

- [ ] **Step 1: Write failing tests:** `read-chunk` on `"a\nb"` at 0 → `{:text "a\n" :offset 2}`; with `done?` → `"a\nb"`, 3; a half-written two-byte character stays unread; a 300000-byte line advances the offset; a path outside `logs/` throws `:forbidden`. Server: an unlisted path is 404; a listed `.out` returns translated events.
- [ ] **Step 2: Run; expect FAIL.**
- [ ] **Step 3: Implement**, following the `/api/log` route and adding the path to `bad-request`'s missing-query set.
- [ ] **Step 4: Run; expect PASS.**
- [ ] **Step 5: Commit** `feat: serve live agent events`

### Task 7: Sidebar and live log

**Files:**
- Create: `src-cljs/switchfield/ui/live.cljs`
- Modify: `src/selfdidactic/ui/model.cljc`, `src-cljs/switchfield/ui/core.cljs`, `state.cljs`, `run.cljs`, `resources/public/style.css`
- Test: `test/selfdidactic/ui/model_test.clj`

**Interfaces — Consumes:** Tasks 1, 6. **Produces:**
- `(model/step-logs entries)` → `{step-index {:out p :err p}}`, latest attempt, only entries since the last `:header`.
- `(model/live-step view-steps selected)` → `selected` if set; else the first `:running` index; else the last index that has run.

- [ ] **Step 1: Write failing tests** for both functions, including that a second `:header` hides earlier logs.
- [ ] **Step 2: Run; expect FAIL. Implement; expect PASS.**
- [ ] **Step 3: Build the screen** as sketched in the spec:
  - State `:live {:open? :step :path :offset :events :follow?}`.
  - Opens when the polled lock turns `:running`; stays after the run; a close button returns to the pipeline view; while closed during a run, a "Live view" button reopens it.
  - Shown in place of the pipeline tab's content only.
  - Sidebar: stage number, name, status, "back to #n" for redirects; click selects. No arrows.
  - Each poll fetches from `:offset`, appends with `events/coalesce`, keeps the last 500 events. A changed path resets offset and events; a response for a path no longer selected is dropped. Fetch `.err` once the step has finished and show it below.
  - `:thought`, `:tool-call`, `:tool-result` are `[:details]`; `:message`, `:raw` are preformatted; `:error` uses the existing `.error` class.
  - `follow` scrolls to the end after each update and turns off when the user scrolls up.
- [ ] **Step 4: Build:** `npx shadow-cljs release app`; expect no warnings.
- [ ] **Step 5: Verify in the browser** with a command-step pipeline (no model cost) such as `for i in 1 2 3 4 5; do echo line $i; sleep 2; done`: lines appear during the run, view stays afterwards, close works, a second run shows only new lines.
- [ ] **Step 6: Commit** `feat: live run view`

### Task 8: Docs and real runs

**Files:** `doc/plugins/writing-a-plugin.org`, `opencode.org`, `kiro.org`, `hermes.org`, `README.org`

- [ ] **Step 1:** Document `translate` and the event shape (from Task 1), each plugin's new flags and reasoning support (opencode needs a variant such as `#high`), Hermes `--yolo` and stdin, and the live view.
- [ ] **Step 2:** Ask the user, then do one real pipeline run per harness. Expect: events appear live and a reviewer's findings are recorded.
- [ ] **Step 3: Commit** `docs: live run view and translate`
