# Portable JVM distribution and Datahike persistence

Date: 2026-12-31. Status: feasibility passed; ready for implementation. Release acceptance pending.
Repository baseline: `88bb3d6` (Fix Windows harness executable discovery).

## Intent

Switchfield shall be distributable as a single platform-independent headless
JAR, runnable on a supported JVM without JavaFX, Datalevin/LMDB, or any
third-party native library. It shall retain durable, resumable execution and
Datalog queries, with local persistence for users who do not operate a database
server and PostgreSQL persistence for users who do.

Git remains the authority for work products; the state database remains the
authority for execution checkpoints. The native coding harness is a separate
feature and is not a prerequisite for this work. Git on PATH, a compatible JVM
(Java 21, the current CI baseline), and any external commands selected by a
pipeline remain runtime prerequisites. JVM portability does not guarantee that
every external harness runs on every OS.

## Findings from the current repository

| Component | Current behavior / implication |
|---|---|
| `deps.edn` | Datalevin 1.2.11, H2 2.3.232 and JavaFX Web are unconditional dependencies. |
| `src/selfdidactic/state.clj` | The sole production persistence boundary. Contains schema, connection lifecycle, Datalog queries, pulls, transactions and backend selection. |
| `src/selfdidactic/mvstore.clj` | Switchfield-specific implementation of Datalevin internals; writes an entire serialized state snapshot and returns collection datoms for queries. |
| `src/selfdidactic/datalevin_compat.clj` | Runtime compatibility fix for uncompressed remote connections. |
| `src/selfdidactic/runner.clj` | Selects a local or remote store in `run-pipeline!`; otherwise uses the state API. Opens intervals before dispatch, completes them in member order and checkpoints stages. |
| `src/selfdidactic/feedback.clj` | Pure feedback calculations; finding identity contains the originating interval's numeric ID. |
| `src/selfdidactic/config.clj` | Validates `[storage]` and `[datalevin]`, redacts URI user info. |
| `build.clj` | Builds one platform-resolved uberjar; compiles both Java launchers and Clojure main/CLI; requires prebuilt JS. |
| `src-java/selfdidactic/Launcher.java` | Already delays JavaFX startup by reflection, but no args launch desktop. |
| `src/selfdidactic/switchfield.clj`, `launcher.clj`, `ui/runs.clj` | Source and packaged entry points differ; UI launches pipeline children with current classpath and Datalevin-specific JVM opens. |
| `.github/workflows/ci.yml`, `dev/release_smoke.clj` | Four platform packaging jobs; release smoke requires WebKit and exercises default Datalevin. |
| `test/selfdidactic/state_test.clj`, `runner_test.clj` | Already parameterized for alternative local backends. Remote, MVStore, native-free and config tests provide additional contracts. |

The MVStore experiment in `experiments/mvstore/results.org` reports 75 tests
and 410 assertions passing with no application native loads. That is historical
evidence, not a new test run. The same report documents the cost of the
Datalevin-internal compatibility work, linear scans, full snapshot writes and
unverified crash/concurrent-process behavior. The production MVStore path is
already selectable; it is not necessary to build another Datalevin storage fork.

### Persistence API inventory

Retain the signatures and plain-data results of `runs`, `unfinished-run`,
`begin-run!`, `restore-feedback!`, `pending-findings`, `open-interval!`,
`complete-interval!`, `record-stage!` and `finish-run!`. Store construction
may evolve; runner behavior must not.

The state implementation uses only Datalog collection finds with input bindings,
attribute existence, equality and parent references; wildcard pull; map
transactions, numeric temporary IDs and transaction reports. It does not need
full-text/vector search, recursive Datalog, Datalevin KV APIs, or native indexes.

Compatibility is not just renaming the require:

- The current Datalevin schema declares eight typed attributes and implicitly
  stores the rest, including arbitrary nested values. Datahike defaults to
  validating an explicit schema.
- Logical snapshots use numeric entity IDs to order runs, stages and intervals.
  Interval IDs also appear in log paths, result records and nested feedback.
- Datahike database creation, schema installation, connection release,
  transaction arguments/results and durable publish semantics must be adapted
  and verified rather than assumed identical.

## Proposed decision

Replace Datalevin and the custom MVStore adapter in normal runtime distributions
with Datahike and the supported Konserve JDBC backends. Use embedded H2 as
the proposed local default and PostgreSQL as the server option; retain the
Datahike file store as an experimental comparison, not an implicit fallback.
H2 and PostgreSQL share the same adapter and avoid relying on platform-specific
directory-sync behavior. The backend feasibility investigation has passed;
implementation can proceed. Production promotion is subject to acceptance
criteria P01–P14, not a further feasibility gate.
Keep legacy data readable through an isolated migration tool, not a native
dependency in the portable runtime.

Datahike itself evaluates Datalog and maintains its indexes. PostgreSQL stores
the serialized durable index data via Konserve JDBC; it is not a relational
translation of each Datalog query. SQL visibility into normal application
entities is not a requirement. Do not add pg-datahike (which exposes Datahike
as a PostgreSQL-compatible server, the opposite direction).

| Alternative | Assessment |
|---|---|
| Datahike + Konserve | Preferred: one query/transaction implementation and supported storage abstraction; verify release maturity, native transitives and writer ownership. |
| Retain Datalevin + MVStore | Proven useful locally, but coupled to internal APIs and snapshot costs; no maintained PostgreSQL backend established. |
| Datalevin remote-only | Native-free client execution already demonstrated, but server still needs native libraries; no standalone portable default. |
| Direct PostgreSQL + H2 SQL via JDBC | Viable fallback, good database-native tools, but rewrites query and persistence code and requires relational schemas and backend parity. |
| Datalevin storage protocol over PostgreSQL | Reimplements another storage engine against internal APIs; not justified for the existing workload. |

## Completed feasibility investigation

**Result: PASS.** The isolated experiments established that Datahike can
provide the required basic Datalog and transaction behavior with filesystem,
embedded H2 and actual TLS PostgreSQL persistence, using separate JVM
processes and without application-native-library loads. This resolves the
technology-choice blocker. See the evidence below; no production code has
been changed.

The smoke test validates creation, schema, cross-JVM persistence, query/pull,
numeric temporary IDs, nested EDN round trips, and rejection of an invalid
typed transaction without moving the cursor or adding a stage. The real
PostgreSQL test validates the same storage contract over JDBC. It does not
purport to be a finished Switchfield integration test, crash test, migration,
security review or packaged distribution. Those are implementation and
release acceptance requirements, enumerated separately below.

**Executable investigation update (2026-12-31):** see
[results](../../../experiments/datahike/results.md) and the isolated
[probe](../../../experiments/datahike/probe.clj). The user primed the Maven
cache. Datahike 0.8.2029 file storage passed cross-JVM Datalog/transaction
smoke tests and the native-load audit, including an additional reopen with
optional LZ4 JNI resources absent. The published JDBC 0.2.101 backend
requires Konserve 0.9.378, but Datahike resolves 0.9.418; JDBC creation
failed when the newer implementation invoked a missing low-level
backing-store protocol method in H2.

**Matched-release follow-up:** Datahike 0.8.1804 + Konserve 0.9.378 +
Konserve JDBC 0.2.101 passed both file and H2 JDBC cross-JVM smoke tests.
The older graph contains vulnerable org.lz4/lz4-java 1.8.0; exclude it on
both dependency paths and use at.yawk.lz4/lz4-java 1.15.0. The resulting
H2 seed/reopen test passed with optional LZ4 JNI resources removed from
a scratch JAR and an empty native library path. This is the preferred
implementation baseline following the subsequent PostgreSQL test, not yet
an audited production version set. A complete vulnerability/license audit is still needed, and older
create/connect semantics require explicit validation.

**Real PostgreSQL follow-up:** the user ran the matched-patched probe against
a disposable LAN PostgreSQL database with TLS required and optional LZ4 JNI
resources absent. The actual dependency tree, seed/reopen logs and library
load audit were verified. PostgreSQL passed the same Datalog, typed rollback,
nested EDN, cross-JVM durability and native-free-execution smoke criteria
as H2. Datahike accepted global fencing; contention/stale-writer tests remain
outstanding. Evidence: `/tmp/switchfield-datahike-a17zmqbv` (disposable).
The production TLS identity-verification configuration is untested.
All three backends have passed the feasibility smoke tests; use the matched-patched
version set as the implementation baseline. No production runtime changed.

The pinned writer API uses `:require-fencing :machine` for file and
`:require-fencing :global` for PostgreSQL, not Boolean true. The file
backend refuses directory-sync failures by default (potential Windows issue).
The LZ4 dependency bundles optional JNI resources; the recorded experiment
proves they are not needed for the tested default workload, not that the
final release is already native-resource-free.

### Implementation baseline and acceptance work

| Dependency | Tested version / requirement |
|---|---|
| org.replikativ/datahike | 0.8.1804 |
| org.replikativ/konserve | 0.9.378 |
| org.replikativ/konserve-jdbc | 0.2.101 |
| com.h2database/h2 | 2.3.232 |
| org.postgresql/postgresql | 42.7.4 |
| at.yawk.lz4/lz4-java | 1.15.0; exclude org.lz4/lz4-java 1.8.0 from both dependency paths |
| org.roaringbitmap/RoaringBitmap | 1.6.29 (existing-project override) |
| org.clojure/tools.logging | 1.2.4 (existing-project override) |

The matched graph is an executable baseline, not a production security or
maintenance sign-off. Track an upstream compatible JDBC release with newer
Datahike rather than indefinitely maintaining an old pin.

- [x] Resolve candidate dependency graph; identify native resources and incompatible JDBC version pair.
- [x] Strict-schema and representative EDN smoke, Datalog/pull, numeric temp IDs,
      cross-JVM persistence and rejected-transaction rollback on all three stores.
- [x] Real TLS PostgreSQL seed/reopen; H2/PostgreSQL smoke without LZ4 JNI.
- [ ] Full dependency/license/security audit and supported Java 21 compatibility.
- [ ] Run actual existing state and runner contracts against embedded H2 and
      real PostgreSQL, including real output/feedback round trips; validate file
      store too if selecting it as a supported backend.
- [ ] Prove same-scope writer exclusion, different-scope parallelism, loss of
      remote lock/session, stale-writer fencing, and fresh reads after commits.
- [ ] Inject process crashes and ambiguous commit acknowledgement; prove recovery.
- [ ] Confirm TLS verify-full, safe logging and credential redaction.
- [ ] Benchmark representative workloads against Datalevin/MVStore; decide
      whether H2 meets the local persistence budget and Windows durability needs.
- [ ] Migration, packaged JAR and cross-platform release acceptance (P01–P14).

## Functional requirements

### Storage configuration

Proposed public configuration (names are part of this specification):

Proposed embedded default, also selectable explicitly:

```toml
[storage]
backend = "datahike-h2"
```

The filesystem backend remains an optional candidate (`datahike-file`) pending
the local backend decision; do not silently switch between them.

Remote PostgreSQL:

```toml
[storage]
backend = "datahike-postgresql"

[postgresql]
host = "db.example.com"
port = 5432
database = "switchfield"
user = "switchfield"
password = "example-password"
sslmode = "verify-full"
```

- Local embedded H2 store under the branch's existing `db/` directory, in a
  dedicated Datahike subdirectory, with a versioned store manifest and stable
  UUID. Use a file-backed H2 database, not in-memory mode. If file storage is
  selected instead, use a distinct backend marker and storage subdirectory.
  No configured PostgreSQL service needed for the default.
- PostgreSQL uses a pre-provisioned database and application account.
  Do not create or drop the user's database. Specify required schema/table
  permissions in the manual; no superuser requirement.
- Derive a stable scope from hostname and canonical branch-state path exactly
  as today. Derive one deterministic store UUID and SQL-safe table name from
  this scope; the complete SHA-256 scope digest is the input, use at least
  128 bits of it within PostgreSQL's identifier limit and validate the stored
  full scope/format on open. Never interpolate untrusted identifiers into SQL.
  Konserve documents that UUID alone does not namespace a JDBC table. Each
  scope must have a distinct physical store, not merely a different ID.
- A scope is a checkout identity, not a security principal. Moving a checkout
  or machine still changes remote scope, as currently. Database credentials
  control access. Keep worktrees, locks, logs and run records local.
- Validate backend, settings, port, TLS mode, credential source and conflicts
  before execution. Fail closed on missing credentials or inaccessible
  database. Never switch to local storage after a remote error.
- PostgreSQL configuration requires exactly one of three mutually exclusive
  password sources:
  - `password = "example-password"`: literal plaintext in the operator's
    Switchfield configuration file.
  - `password_env = "SWITCHFIELD_DB_PASSWORD"`: read the named environment
    variable when opening the store.
  - `password_command = ["pass", "show", "switchfield/postgresql"]`: execute
    the configured argument vector directly, without implicit shell expansion,
    when opening the store. The command is trusted operator configuration.
    It must be non-interactive and return exactly one nonempty password line
    on standard output, removing only the trailing line ending. Missing
    executable, nonzero exit, timeout, empty or multiline output are sanitized
    credential errors; never log subprocess output. Use a bounded timeout.
    Validate the command's shape without executing it during config inspection.
- Literal plaintext is permitted in the original operator-authored config.
  Never copy resolved passwords into generated configuration, command-line
  arguments, exception causes, log output, displayed configuration, UI JSON,
  binding metadata or agent input. Do not expose password-command output or
  potentially sensitive command arguments in errors or diagnostics.
- Switchfield configuration is for the operator and trusted runtime only.
  Agents and harnesses must not be given the config, its path, or instructions
  to read it. Strip the configured password environment variable from external
  agent/harness subprocesses; preserve it for trusted Switchfield children.
  Document keeping the config outside the agent worktree and version control,
  with user-only file permissions where supported. This prevents intentional
  disclosure but is not OS-level isolation from agents running under the same
  account; use separate identities or sandboxing where enforcement is needed.
- Verify TLS including hostname by default; document deliberate local
  development overrides.
- Legacy `[datalevin]`, explicit `datalevin`/ `mvstore`, or existing
  legacy local files are migration-required errors in the new runtime, not
  silently translated. Reject unknown/mixed/inapplicable configurations.
- Once a branch adopts a backend/store, persist non-secret binding metadata
  locally; changing it requires explicit migration or explicit new-history
  initialization. Detect existing unmarked legacy local db/ contents (even
  when selecting remote) and fail rather than creating parallel history.
  Missing local data on first read returns nil/[] without creating a db/.
  Remote reads of an absent scoped store return nil/[] without initializing
  history; unreachable is an error, not a missing store.
- H2 is the preferred local candidate based on the matched-release test and
  shared JDBC storage adapter. Verify the same state/runner, crash,
  interprocess ownership, performance and Windows packaging tests before
  promoting it to the default. Keep the H2 dependency when retiring MVStore
  if H2 is selected. Do not ship an unverified filesystem fallback.

### Data model

Use strict schema-on-write; supply schema as Datahike schema transactions.
One logical entity per run, completed stage and interval. No automatic
historical time-travel index required; retain all explicit run/stage/interval
entities and use `keep-history? false` if verified compatible with durability.

| Entity | Typed scalar / reference attributes | Encoded Clojure values |
|---|---|---|
| Run | id string; scope string when remote; generation long; status keyword; worktree? boolean; baseline-tree and optional baseline-head strings | cursor, feedback |
| Stage | run ref; group long; fingerprint and after-tree strings | entering |
| Interval | run ref; step long; status keyword | findings, result |

Add a store-format/version marker and explicit monotonically increasing
logical ordering if engine-assigned IDs cannot meet the existing ordering
contract. Numeric IDs returned by `begin-run!` / `open-interval!` remain
stable within the store, including across reopen. Do not use run/id as a
unique key: restarts may share a run ID and differ by generation.

For the encoded attributes use a versioned, lossless EDN string codec (strict
reader, no arbitrary tagged readers or evaluation). Verify round-trip
fidelity of actual runner inputs as part of implementation acceptance. Keep encoding/decoding at the persistence
boundary. Reject unsupported values before committing, with field-specific,
non-sensitive errors; never silently coerce them to strings. Verify large
values are supported and do not cause unbounded index growth; if the codec
fails the workload, evaluate a pure-JVM binary codec with tagged/versioned
encoding and the same round-trip contract. No JSON conversion of keyword or
integer keys. Omit optional absent scalars; distinguish absent and encoded nil
where the existing API distinguishes them.

Read results must match existing plain-data structures: `runs` chronological;
`unfinished-run` is the latest run unless its status is success or superseded;
`intervals` retains raw public attribute names (including ref shape and
`:db/id`) and decoded inputs/results; stages returned in completion order.
Do not leak Datahike connection/entity objects into calculations.

### Durability, process ownership and concurrency

- Keep transactions as the present state boundary: create interval before
  any agent starts; complete interval and update/acknowledge feedback together;
  persist stage and cursor together. Every successful call returns only after
  durable publication; no fire-and-forget commits or dropped errors.
- The read/modify/write performed by feedback completion is one logical
  operation. Serialize the whole operation under the supported writer
  mechanism; serializing only the final transacts is insufficient.
- Retain branch lock semantics and stale lock recovery. Move the authoritative
  resume read under the acquired run lock (or re-read and reconstruct the
  resume plan there) to avoid two racing invocations using a stale checkpoint.
  No agents or worktree modifications before storage ownership is established.
- For PostgreSQL, one writer per scoped store is sufficient for the existing
  workload. Enforce it across JVMs, e.g. a dedicated session-held PostgreSQL
  advisory lock associated with the scope for the complete run, plus the
  same protocol for migrations and other writers. Fail fast on concurrent
  writers; distinct scopes may execute independently. Pin verified Datahike
  ownership/fencing settings; do not trust a local-only lock for remote state.
  If the session drops, stop dispatch immediately, abort the run and do not
  transparently acquire a replacement writer lease. Prove that a stale writer
  cannot publish after another takes ownership (require backend fencing if
  needed). Local embedded H2 (and file storage if supported) must likewise
  have enforceable interprocess ownership; unsupported shared filesystems
  are out of scope.
- UI/read-only operations may read safely published snapshots; reopening or
  caching connections must not conceal commits from another invocation.
  Ensure all resources (Datahike connection, store, JDBC pool and lock
  session) release reliably. Keep lock endpoints/config out of log strings.
- On ambiguous commit (network break around acknowledgment), fail the
  invocation and on restart inspect authoritative history before dispatch;
  never assume failure means no commit or retry arbitrary mutations blindly.
- Preserve Git reconciliation, restart/supersession, checkpoint rollback,
  feedback identity, stop/resume and local log paths.

## Packaging

Split base JVM runtime dependencies from optional `:desktop` JavaFX
dependencies and isolated `:legacy-migration` dependencies. Keep desktop
functionality; do not ship desktop source/classes or JavaFX in the portable
artifact. Legacy adapter source must not be on the portable runtime classpath.
Remove Datalevin-specific module opens when no longer needed; if another
dependency needs an open, document and test it on the actual JAR.

Add `clojure -T:build uber-jvm` (proposed command) producing
`target/switchfield-jvm.jar` from the base basis only. Existing desktop
`uber` target builds with the desktop alias. Both consume the same compiled
frontend resources; building the JVM artifact must not resolve JavaFX or
compile `DesktopStartup.java`. The JS build can still require Node at build
time, not at runtime. Missing compiled frontend is a clear build error.

Reuse the existing lightweight Java launcher with explicit build capability
metadata, or a separate JVM-only launcher. No arguments in the portable JAR
start the same loopback web server as `--headless`; existing desktop no-args
behavior remains unchanged. Help/version/validate/pipeline/explicit
`--headless` retain their meanings. Both the source entry and the child-run
classpath path must work without resolving JavaFX; test detached browser
runs with the portable JAR alone. Java 21 and Git are the supported baseline.

CI builds the portable artifact once, tests that exact artifact on available
different OS/architecture runners (not a rebuild per platform), and includes
it as `switchfield-jvm.jar` in releases. Maintain existing desktop packaging
matrix. A separate portable job/artifact should succeed even if a desktop
runner is unavailable; update release orchestration accordingly. Smoke test
the JAR directly, not merely a developer classpath stripped of native files.

## Legacy history migration

No in-place mutation of Datalevin/MVStore files. The portable runtime does not
open legacy data or request native libraries. Before removing legacy runtime
support, deliver a separately built exporter using the existing adapters
or a documented compatible legacy release/tool; it exports versioned plain
data for exactly one branch/scope with all runs, generation/status, checkpoint,
stages, intervals, feedback and IDs. Import into an empty Datahike store with
an explicit operator command while no runner owns either store. Include
local Datalevin, MVStore and scoped remote Datalevin exports.

Preserve logical IDs if possible; if IDs must be remapped, maintain stable
legacy public IDs and translate internal refs, or prove a complete remapping
including cursors, finding IDs/source, interval results and references from
existing logs. Merely copying transaction data is not sufficient. Preserve
chronology and Git tree hashes; never mutate work products or logs for import.

Verify source/target logical equality, counts and ordering, references, scope
and resume plan before publishing a migration-complete marker and switching the
branch binding. Partial/failed imports must not be runnable or replace old
history; retry safely or require explicit cleanup of the staging target.
Retain untouched source backup and document rollback before new writes.
After new writes, rolling back requires migration/reconciliation of that
new history (do not discard it silently). Export files can contain agent
output: protect them and never include database credentials. Explicit
fresh-history workflow must warn that old unfinished runs will not resume
from the new store. No automatic migration at application startup.

## Acceptance specification

Reuse the existing state/runner tests for embedded H2 and real PostgreSQL;
include Datahike file storage if retained as a supported backend.
Write new integration tests before changing production storage; test using
temporary stores and disposable DB credentials, never personal history.

| ID | Observable acceptance criterion |
|---|---|
| P01 | Base artifact dependency tree and contents contain no JavaFX, Datalevin, LMDB, or other application native binaries. JVM load logs confirm only JVM/system libraries on JAR execution, not merely on --version. |
| P02 | Fresh default embedded store runs a command pipeline with no external DB, then reopens in a different JVM and resumes with same run ID, skipping completed stages. Read of unused branch creates nothing. |
| P03 | PostgreSQL configuration runs same scenario without local db/ history. Separate checkouts/scopes share one PostgreSQL database without visibility or interference. Changing the scope changes physical store deterministically. |
| P04 | Successful stage/cursor or interval/result/feedback commit persists both facts across reopen; invalid type raises an error and neither fact changes. |
| P05 | Nested real runner records, multiple redirects and feedback identities survive round-trip exactly, including empty/nil nested values and large output. Failed/restored intervals do not acknowledge input; restore preserves history. |
| P06 | Run ordering, latest-run selection, generations, restart, fingerprint invalidation, Git rollback, stop/resume, and log references match existing state and runner contract tests. |
| P07 | Separate process or connection cannot overwrite another writer's state; same-scope concurrent run fails before dispatch, distinct scopes succeed concurrently. Test dropped lease/session and stale-writer rejection. |
| P08 | Kill at transaction boundaries; after restart only whole commits are visible. Connection loss around PostgreSQL commit yields explicit failure and resume reconciles actual committed state. No silent fallback. |
| P09 | Literal, environment and command password sources each authenticate successfully; missing or conflicting sources, failed/timed-out commands or invalid output, malformed config, unreachable server and invalid TLS fail safely. Command execution is deferred until credential resolution. CLI, logs, generated config and API never expose passwords, including nested exceptions; agent/harness environments and inputs exclude credentials and operator configuration. |
| P10 | Legacy source detection never overwrites or reads source db/ and never starts an unfinished legacy run from zero: legacy state is detected and refused (R7; migration was cancelled by user decision in task 6.1, so there is nothing to migrate). |
| P11 | The exact same portable artifact starts CLI and browser UI with correct assets; UI can launch child run, stop it and resume it. No JavaFX runtime needed. Desktop JAR still opens desktop UI and uses new state engine. |
| P12 | CI runs portable smoke on Linux and Windows at minimum; exercise Linux ARM64, FreeBSD and macOS where available; do not claim support for untested platforms. Release contains portable artifact independently of desktop builds. |
| P13 | Repeated open/release and failure paths do not leak file handles, connection pools, locks or worker threads. Exit is clean after pipeline completion. |
| P14 | Compare state read/write and restart latency, storage size and heap at 100, 1,000 and 10,000 representative intervals against current Datalevin/MVStore; publish actual measurements and regressions. No mandatory whole-history serialization per write. Propose performance budget from measurements before promotion. |

## Delivery order / affected files

0. **Completed:** technology feasibility and real PostgreSQL smoke test.
   Matched-patched version set established; proceed to implementation.
1. Audit pinned dependencies/licenses and extract plain state codec/schema
   calculations and Datahike connection actions within or behind `state.clj`.
   Keep Datalog and runner state APIs. Parameterize state/runner test suites
   for embedded H2 and PostgreSQL; file backend is an experimental comparison.
2. Store descriptors, backend binding, ownership, config validation and
   redaction; implement all three credential sources and agent subprocess
   credential handling; adapt runner lock/read order. Add remote integration
   and native-free tests. Update `resources/switchfield.toml` with examples.
3. Test full runner contracts and real records, crash/concurrency and remote
   fencing, TLS verification, and benchmark representative histories. Fix
   any regressions before promoting the new backend.
4. Isolate legacy code (`mvstore.clj`, `datalevin_compat.clj`, old state
   access) in migration-only source/dependencies; deliver and test export/import.
5. Split dependency bases and launch sources; update `build.clj`,
   `src-java`, `switchfield.clj`, `launcher.clj`, `ui/runs.clj`, CI and
   release smoke. Preserve existing CLI/UI contracts.
6. Update `README.org` and `doc/manual.org` (portable artifact, config,
   permissions/TLS, supported JVM/OS, migration, backup and recovery).
   Run both packaged and source test suites before promotion.

Non-goals: native coding agent, moving Git worktrees between machines,
arbitrary SQL querying of Datahike's storage tables, new UI workflows,
supporting every Konserve backend, and a database-engine fork.

Vector/semantic retrieval is explicitly out of scope for pipeline persistence.
Datalevin's native indexes, optimized query planner and integrated full-text/
vector search are useful capabilities, but none is used by the current state
API. Benchmark the current workload rather than assume equivalent performance.
A future JVM coding harness may use separate pgvector tables on PostgreSQL
or an independent vector store. Replikativ Proximum is another candidate
for JVM vector indexing; newer Datahike documentation describes secondary
index integration, but Proximum requires Java 22+ and compatibility with the
tested older Datahike is unproven. It must not change the Java 21 base runtime
requirement or become a persistence migration prerequisite.

## Research references

- Datahike published artifact / dependencies:
  https://clojars.org/org.replikativ/datahike
- Datahike storage backends:
  https://github.com/replikativ/datahike/blob/main/doc/storage-backends.md
- Datahike schema behavior:
  https://cljdoc.org/d/org.replikativ/datahike/0.8.1920/doc/getting-started/schema
- Datahike writer model and fencing:
  https://github.com/replikativ/datahike/blob/main/doc/distributed.md
- Konserve JDBC setup, physical table boundaries and connection pooling:
  https://github.com/replikativ/konserve-jdbc
- Published JDBC candidate:
  https://clojars.org/org.replikativ/konserve-jdbc/versions/0.2.101
- Persistent sorted set dependencies:
  https://clojars.org/org.replikativ/persistent-sorted-set/versions/0.5.151
- PostgreSQL wire compatibility (not the chosen persistence mechanism):
  https://github.com/replikativ/pg-datahike
- Future vector retrieval options (not part of this migration):
  https://github.com/pgvector/pgvector
  https://github.com/replikativ/proximum
  https://github.com/replikativ/datahike/blob/main/doc/secondary-indices.md

Upstream main-branch docs may describe changes newer than published artifacts.
The implementation must verify assumptions against the pinned versions.
Feasibility has passed; implementation and release acceptance remain.
This specification does not authorize deletion of existing history.
