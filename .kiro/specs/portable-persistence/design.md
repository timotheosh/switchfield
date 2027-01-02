# Design: Portable JVM distribution and Datahike persistence

Requirements: `requirements.md`. Full background and evidence: `docs/superpowers/specs/2026-12-31-portable-persistence-design.md` and `experiments/datahike/results.md`.

## Overview

`selfdidactic.state` is the only persistence boundary. It keeps its public API. Its implementation moves from Datalevin and the custom MVStore adapter to Datahike over Konserve JDBC. H2 is the embedded default and PostgreSQL is the server option. Packaging splits so the base JAR needs no JavaFX or native code. Legacy data is never read: it is detected and refused (R7, no migration by user decision).

Datahike evaluates Datalog and maintains its indexes. PostgreSQL holds Konserve's serialized index data, not relational tables per entity. Do not use pg-datahike.

## Decisions

| Decision | Choice | Reason |
|---|---|---|
| Engine | Datahike + Konserve JDBC | One query and transaction implementation, no native code. Smoke-tested on file, H2 and TLS PostgreSQL. |
| Local default | Embedded H2 | Shares the JDBC adapter with PostgreSQL and avoids directory-sync issues. Promotion depends on P02, P08, P14. |
| File store | Out of scope for this release | H2 and PostgreSQL are sufficient. The file store refuses directory-sync failures by default, which may affect Windows. |
| Nested values | Versioned EDN string, strict reader, no tag readers | Lossless for keyword and integer keys, sets and nil. JSON would not be. |
| Rejected options | Direct JDBC rewrite, Datalevin over PostgreSQL, remote-only Datalevin | Larger rewrites, or still need native code. Direct JDBC stays as the fallback. |

### Dependency baseline (mandatory constraint, requirement R10)

| Dependency | Version |
|---|---|
| org.replikativ/datahike | 0.8.1804 |
| org.replikativ/konserve | 0.9.378 |
| org.replikativ/konserve-jdbc | 0.2.101 |
| at.yawk.lz4/lz4-java | 1.15.0 |
| com.h2database/h2 | 2.3.232 |
| org.postgresql/postgresql | 42.7.15 |
| org.roaringbitmap/RoaringBitmap | 1.6.29 |

Exclude `org.lz4/lz4-java` on both the Datahike and Konserve JDBC paths. RoaringBitmap 1.6.29 is pinned explicitly in the root `deps.edn` (without it Datahike resolves 1.6.20) and is part of the audit basis. tools.logging stays at 1.2.4. Do not upgrade any pin without a new feasibility pass.
pgjdbc moved from 42.7.4 to 42.7.15 after a feasibility pass at the phase 1 checkpoint (R10). 42.7.4 is affected by CVE-2025-49146 (fixed in 42.7.7) and by later pgjdbc advisories on channel binding, `requireAuth`, padding and TLS enforcement, all fixed by 42.7.15. On 42.7.15 the CAS spike, the freshness spike and the audit smoke all pass, over TLS, against a real PostgreSQL server. See `experiments/datahike/audit/audit.md`.

Datahike 0.8.2029 does not work with JDBC 0.2.101, because Konserve 0.9.418 calls a protocol method the JDBC backend lacks. Track an upstream compatible release.

## Architecture

```
runner.clj ── state.clj (public API, unchanged) ──┬─ Datahike adapter ── Konserve JDBC ── H2 | PostgreSQL
config.clj ── store descriptor, binding, redaction
```

Action versus calculation split:
- **Calculations:** schema, codec (encode and decode), scope-to-store-id and table-name derivation, config validation, redaction, resume-plan reads over plain data.
- **Actions:** connection open and release, transactions, writer lock.

## Components

### State adapter (`state.clj` + new Datahike namespace)
- Store descriptor selects the backend: `datahike-h2`, `datahike-postgresql`.
- Dispatch is `case` on the backend inside `state.clj` while legacy code still exists. After step 4 only Datahike remains.
- `open-interval!` returns only after its transaction is durably published. The runner dispatches an agent only after that return (R5.2).
- Reads and pulls decode the nested attributes. Transactions encode them. No Datahike object leaves the adapter.

### Data model (strict schema-on-write, `keep-history? false`)

| Entity | Typed attributes | EDN-encoded |
|---|---|---|
| Run | id (string), scope (string, remote), generation (long), status (keyword), worktree? (boolean), baseline-tree, baseline-head (strings) | cursor, feedback |
| Stage | run (ref), group (long), fingerprint, after-tree (strings) | entering |
| Interval | run (ref), step (long), status (keyword) | findings, result |

Plus a store-format version marker. Engine-assigned numeric IDs provide ordering. Add an explicit logical sequence only if tests show the ordering contract fails. Optional absent scalars are omitted.

### Store identity and scope
- Scope is the hostname plus the canonical branch-state directory, preserving existing Switchfield semantics (R3.2).
- Store UUID and table name derive from at least 128 bits of the SHA-256 scope digest. The full scope is stored and validated on open.
- Local H2 lives under `db/<datahike subdirectory>` with a manifest and UUID. The local binding file records backend and store UUID, no secrets.

### Configuration
Embedded H2 (default). No `[postgresql]` table is allowed with this backend, and validation rejects one:
```toml
[storage]
backend = "datahike-h2"
```

PostgreSQL. `[postgresql]` is required with this backend:
```toml
[storage]
backend = "datahike-postgresql"

[postgresql]
host = "db.example.com"
port = 5432
database = "switchfield"
user = "switchfield"
sslmode = "verify-full"
# Credential: normally exactly one of the following. If several are set,
# command wins, then env, then plaintext.
password_command = ["pass", "show", "switchfield/postgresql"]
# password_env = "SWITCHFIELD_DB_PASSWORD"
# password = "..."   # plaintext, discouraged
```
Absent versus inaccessible PostgreSQL storage (R3.5). The tested Konserve JDBC existence check can swallow an exception and return false, so `database-exists?` is never trusted alone. A store-state calculation runs first, over a direct JDBC connection opened with the same settings and a plain `SELECT 1`:
- connection, TLS or authentication failure: raise the redacted `:remote-state-unavailable` error. This is never reported as an absent store.
- connected, and the scope's table is not listed by `DatabaseMetaData.getTables` (a parameterized lookup on the derived table name): the store is absent. Reads return nil or `[]` and create nothing.
- connected and the table exists: connect through Datahike. Any failure here is an error, not absence.
Only a write path that needs a new store (`begin-run!`) creates it, and only after the checks above show a healthy connection and no table. A failure during creation is an error, and a table that appears mid-creation fails closed.

Legacy `[datalevin]`, `datalevin` and `mvstore` configuration is refused with a `:legacy-state-detected` error (config.clj); legacy `db/` contents are refused with `:legacy-state-detected` (task 6.2). Any error from a remote backend throws a redacted `ex-info` with no cause, and never falls back to local storage.

### Credential handling
Configuration loading writes no intermediate file. Today `config.clj` (`read-via-yogthos!`, lines 101–108) serializes the parsed TOML map to a temporary EDN file and reads it back through `yogthos/config`, which would copy a plaintext `password` to disk. The TOML parse already yields the EDN map, and the round trip adds nothing, so `load-config!` returns the parsed map directly and `read-via-yogthos!` is deleted. Its docstring says it is the only use of `config.core`, so check that and drop the `yogthos/config` dependency if nothing else uses it. A test fails if loading a config containing a password creates any file.

Source resolution is a calculation that selects which configured source applies, in the order command, env, plaintext. Reading the source is an action performed only when a store is opened. The selection is made from the configuration alone, so a selected source that fails (command error, unset variable) is an error and does not fall through to a weaker one. This avoids silently using a stale plaintext password. When several sources are present a warning names them without values.

`password_command` runs as an argument vector with no shell, a timeout, and stdin closed. Stdout is the password with one trailing newline trimmed. Non-zero exit, timeout or empty output fails closed with a generic error. Stderr is discarded because helpers may echo secrets. The command's environment is the normal one.

Trust boundary (decided): `password_command` executes whatever the configuration names, and `password` places a secret in a file. A switchfield.toml that arrives with a cloned repository could therefore run a command or carry a shared password. So `password_command` and `password` are honored only from the user-level config, `$XDG_CONFIG_HOME/switchfield/switchfield.toml` (falling back to `~/.config/switchfield/switchfield.toml`). That file may contain only a `[postgresql]` table with the three credential keys. A repository-level config may use only `password_env`; `load-config!` rejects `password_command` or `password` there with an `:invalid-config` error that names the key and no value. `config/load-user-credentials!` reads the user-level file and `config/effective-credentials` combines it with the repository's `password_env` (user-level keys win). Credential selection and resolution live in `selfdidactic.credential` (`select-source`, `resolve-password!`); the user-level credentials are not merged into the displayed config. Document this in the manual.

Trusted Switchfield children resolve the credential themselves or receive the variable when `password_env` is the selected source. Trusted Switchfield children get it. The environment given to external agents and harness commands is built by removing the variable named by `password_env` (when configured, whichever source is selected). This prevents accidental inheritance only. It is not isolation: an agent running as the same OS account can still read the credential from other places, such as sibling process environments (`/proc/<pid>/environ`), the shell profile or config files that set the variable, and it has the same network path to the database. Mitigations are operational and documented in the manual: give Switchfield a least-privilege database account limited to its own tables, avoid storing the password in files the agent can read, and run untrusted agents under a separate OS account or sandbox when stronger isolation is needed.

### Concurrency and ownership
- Writer config: `:require-fencing :machine` for H2, `:global` for PostgreSQL. Boolean true is not used.
- Switchfield's local interprocess run lock (the existing branch lock, with stale-lock recovery) is held for the whole run on every backend, PostgreSQL included. The worktree, logs and agent processes are local, so this lock is what protects them. Datahike's fencing and the epoch protect database publication only. H2's file lock protects the database file from concurrent opens. None of these replaces the run lock, and the run lock does not replace the database lock.
- `--force-unlock`. Today `acquire-lock!` in `runner.clj` deletes the lock file whenever `force?` is set, whether or not the holder is alive, so a forced run can take the lock while the original runner's agents keep running against the same worktree. The new behavior: force clears the lock only when the existing calculation `lock-problem` classifies it as `:stale-lock` (same host, holder pid not alive). A live holder, a lock held on another host, or an unreadable lock returns `:run-in-progress` (or the existing problem) and nothing is deleted. The delete and re-create is done with the same atomic create-new step, so two forced runs cannot both win (R6.11).
- Ownership loss. Any of these means ownership is lost: the local lock no longer names this process, the PostgreSQL lock session is gone, or a publish is rejected by the epoch check. The response is, in order: stop dispatching, terminate every active agent process tree using the existing stop-run mechanism (`2026-12-25-stop-run-design.md`), then abort the run. Terminating agents matters because epoch rejection stops the database write but cannot undo a Git worktree edit by an agent that is still running.
- Detection while agents run. The lease watch runs on a timer for the duration of every agent, not only before dispatch and publish, because agents run for a long time. The poll interval is the window in which a displaced runner's agent could still touch the worktree. After that window the agent is killed and the next run's existing Git reconciliation and checkpoint rollback repair the worktree. The poll interval is a documented, configurable constant. Shortening it is the upgrade path if measurements show the window is too large.
- PostgreSQL run lock: a session-level advisory lock keyed on the scope digest, held on a dedicated JDBC connection that is separate from Datahike's connections and held for the whole run. A second run on the same scope fails fast before dispatch.
- PostgreSQL stale-writer protection. Datahike's connection can stay healthy after the advisory-lock session is lost, so a lost lock must be made to block publishing by Switchfield itself, in two layers:
  1. Ownership epoch (the safety guarantee). The scope's store has one `:store/epoch` datom. Acquiring the run lock increments it with a compare-and-set transaction and keeps the new value. Every transaction the runner publishes also carries a compare-and-set on `:store/epoch` against the held value, so the update commits only if no newer owner has bumped the epoch. A displaced runner's next publish is rejected by the database even though its connection is fine. The compare-and-set is evaluated inside Datahike's single serialized writer, so it is atomic with the data change.
  2. Lease watch (prompt abort). Before each dispatch and before each publish, the runner checks that the lock connection is alive and still holds the lock. If not, it stops dispatching, aborts the run and does not acquire a replacement. This is best effort, so it narrows the window but is not relied on for correctness.
  Residual case: if the session drops and nobody takes over, the old runner may publish until its next lease check. That cannot conflict with another writer, and the next check aborts the run.
  Spike result (task 1.2, R6.4), Datahike 0.8.1804 / Konserve 0.9.378 / konserve-jdbc 0.2.101, code in `experiments/datahike/cas/` (`clojure -M -m cas-spike h2|postgresql`):
  - H2: VERIFIED. `[:db/cas [:store/id "s"] :store/epoch old new]` through the `:self` shared writer (`:require-fencing :machine`) passes all of: success via lookup ref, stale expected value rejected with epoch unchanged, a failing cas rolls back the datoms in the same transaction, a passing cas commits its data in the same transaction, a second connection's epoch bump makes the first connection's publish fail, 8 concurrent cas from the same value give exactly one winner, and the epoch survives reconnect. No fallback is needed on H2. Rejection is thrown from `d/transact` as an exception, so the adapter maps any exception from a cas publish to ownership loss.
  - PostgreSQL: VERIFIED (phase 1 checkpoint), same seven checks all pass through the `:self` shared writer with `:require-fencing :global`, over TLS (`ssl=true&sslmode=require` in the JDBC URL; the server's `pg_hba.conf` rejects unencrypted connections, and the same URL with `sslmode=disable` fails to connect), on both pgjdbc 42.7.4 and 42.7.15. Unique table `sf_cas_<uuid>` per run, deleted in `finally`. No fallback is needed, so the epoch design above stands on both backends and task 4.4 can proceed.
  Still to prove in task 4.6: killing the lock session with `pg_terminate_backend` while the Datahike connection stays open, then showing the old runner's publish fails. The spike's displaced-runner check already shows that a second connection's epoch bump rejects the first connection's publish.
- H2 ownership: the same run lock (a lock file held by the Switchfield process for the run) provides pipeline ownership and the same epoch check applies to publishes. H2's file lock is not used for ownership. Shared network filesystems are out of scope.
- H2 interprocess reader (resolved by task 1.4, R2.1, R6.3). An embedded H2 file admits one opening process at a time, yet the UI must read state while a pipeline child writes. Decision: **open per call, plain embedded H2, no `AUTO_SERVER`, no snapshot files.** Every `state.clj` call connects, acts and releases, in the pipeline child and in the UI alike, so H2's file lock is held only for the milliseconds of one call. Neither side holds an H2 connection between calls. Switchfield's run lock stays the only ownership mechanism.
  Spike result (`experiments/datahike/h2reader/h2reader.clj`, run `clojure -M -m h2reader`; one writer JVM and one reader JVM per scenario, Datahike 0.8.1804 / Konserve 0.9.378 / konserve-jdbc 0.2.101, H2 2.3.232, shared writer, `:require-fencing :machine`):

  | Candidate | Reader sees acked commit | Reader failures under a 60-commit write burst | Second opener while writer is active | After `kill -9` of the writer |
  |---|---|---|---|---|
  | Per-call open (chosen) | yes, ~30 ms per read | 0 of 145 reads, 0 writer errors | not applicable, writer holds the file only during a call | reader reads all 61 commits, 24 ms |
  | Writer holds connection, plain embedded (baseline) | no, "Connections could not be acquired", the c3p0 retry stalls a read for about 30 s | every read | rejected by H2 file lock | reader reads 61 commits |
  | Writer holds connection, `AUTO_SERVER=TRUE` | yes, ~26 ms | 0 of 49 | **accepted: a second writer committed** | reader reads 61 commits, but the first read took 3.5 s and `db.lock.db` was left behind |
  | Snapshot read-through (writer publishes an EDN file per commit) | yes, if the writer publishes it | 0 of 1000, reads cost 0 ms | not applicable | reader reads the last published snapshot |

  Why per-call:
  - It already is the design's default (see Freshness) and it needs no new mechanism. Reconnecting readers passed the freshness spike on H2.
  - `AUTO_SERVER` starts a TCP listener on the writer for the whole run and removes H2's file lock as a barrier against a stray second opener: the second writer above succeeded. The run lock and the epoch check would still reject a displaced runner's publish, but defence in depth is lost for no gain. After a writer crash the reader's first call was slow and left a lock file.
  - Snapshot read-through adds a second persistence path that every commit must keep in step with the database. A crash between commit and snapshot leaves the UI stale, and the UI is no longer reading the state of record.
  - Cost: contention slows the writer. 60 commits took about 14 s with a reader polling in a tight loop, against about 5 s with an idle reader (the per-call open dominates, a held connection took 1.4 s). The UI polls far less often, and benchmark task 9 measures the real overhead.
  Constraints this puts on the adapter (task 4.1):
  - The pipeline child must not cache an H2 connection across calls. The mitigation "cache a connection per invocation" in Risks applies to PostgreSQL only. If per-call open proves too slow on H2, the next step is `AUTO_SERVER` with the second-writer gap covered by the run lock and epoch, and that needs a new decision here.
  - A held embedded connection makes the other process's calls fail only after a long retry. Set a short acquire retry on the H2 pool (c3p0 defaults retry 30 times at 1 s) and map a lock failure to a bounded retry, then a clear "state is busy" error. Test it with a writer that holds the file.
  - The UI reader must treat a lock failure as transient and retry on its next poll, never as an absent store (R2.4, R3.5).
- The runner takes the run lock first, then reads the resume plan, then dispatches. Feedback completion's read-modify-write runs inside the writer's serialization.
- Freshness (R6.10). A new snapshot from an open connection does not by itself prove it reflects another process's commits. A Datahike connection holds the database value it last saw, and whether it re-reads shared storage depends on the pinned version and writer settings. So the design does not assume it. Default: `state.clj` keeps its present shape of connect, read or write, release for each call, so each call starts from the stored root. A held snapshot is an immutable value and is never updated in place. Keeping a connection open across calls is allowed only if the freshness test below passes on the pinned versions, on H2 and PostgreSQL.
  Freshness test (task 4.5a), run against Datahike 0.8.1804, Konserve 0.9.378 and JDBC 0.2.101: JVM A holds a connection and reads, JVM B commits and is acknowledged, then A takes a new snapshot from the same connection and must see the commit. Run the same check for a reconnecting reader. Record which cases pass. Any case that fails is a case the adapter must avoid.
  Spike result (task 1.3, `experiments/datahike/freshness/freshness.clj`, run `clojure -M -m freshness h2|postgresql`; two separate JVMs, B's `d/transact` returned before A read; shared writer `:writer-ownership :shared`):
  - H2: held connection, new snapshot after B's acknowledged commit: sees it (pass). Reconnecting reader (release, then connect): sees both acknowledged commits (pass). Embedded H2 admits one opening process, so the test opens the file with `;AUTO_SERVER=TRUE` appended to `:dbname`. The adapter's H2 mode must do the same for any two-process use; this result holds only for AUTO_SERVER, not plain embedded.
  - PostgreSQL: VERIFIED (phase 1 checkpoint), over TLS, on pgjdbc 42.7.4 and 42.7.15. Held connection, new snapshot after B's acknowledged commit: sees it (pass). Reconnecting reader: sees both acknowledged commits (pass). The child JVMs receive the config without the password; they read it from the inherited environment.
  - Decision: per-call connect, read or write, release stays the design on both backends (user decision at the checkpoint, accepting the H2 cost below provisionally). Both cases pass on both backends, so caching a connection per invocation on PostgreSQL is permitted by this test if benchmarks (task 5) call for it. On H2 the held-connection pass holds only under `AUTO_SERVER`, which the H2 reader decision rejects.
- Ambiguous commit: fail the invocation. On restart, read committed history and reconcile before dispatch.

### Packaging
- `deps.edn`: base deps hold Datahike, JDBC drivers and Clojure libraries. Alias `:desktop` holds JavaFX. Datalevin, the MVStore adapter and `datalevin_compat` are removed (task 6.1); the `:desktop` split is task 7.1.
- `build.clj`: new `uber-jvm` task builds `target/switchfield-jvm.jar` from the base basis. The `uber` task builds with `:desktop`. Both use the same compiled frontend.
- Packaging excludes optional native resources: the uberjar build drops LZ4's JNI binaries, and a build-time scan fails if any native binary remains in the JAR.
- Launcher: reuse the lightweight Java launcher with explicit capability metadata, or add a JVM-only launcher. No args in the portable JAR means `--headless`. `ui/runs.clj` launches children without Datalevin `--add-opens`.
- CI: build once, download the artifact into per-OS smoke jobs, attach to release.

### Legacy state (no migration)
Decision (user, task 6.1): export, import, ID remapping and fresh-history commands are cancelled. Legacy Datalevin and MVStore state is detected and refused with a clear error (task 6.2). The source is never deleted, moved, overwritten or ignored; the operator removes or archives it. Unfinished legacy runs do not resume.
## Error handling
- Config and credential errors: raised before any I/O, with sanitized messages.
- Unsupported values: rejected before commit, naming the attribute only.
- Remote failures: generic message, no URI, no cause chain.
- Backend mismatch: `:backend-change-refused`. Legacy data present: refused with `:legacy-state-detected` (task 6.2).

## Testing strategy
- Contract tests: run the existing `state_test` and `runner_test` suites on `datahike-h2` by default (`*backend*`), with a PostgreSQL parameterization. PostgreSQL tests are gated on an env var for a disposable database.
- New tests: native-free classpath and load audit, config and redaction, scope isolation, crash injection in subprocesses, two-JVM writer exclusion, stale-writer and lost-session, ambiguous-commit reconciliation, legacy-state detection, leak checks.
- Benchmark: a reproducible script under `experiments/` or `dev/`, not part of the shipped runtime, covering 100, 1k and 10k intervals against the current backends (R9.1).
- Release: the packaged JAR smoke test runs the real pipeline and UI child-run stop and resume (P01–P14).

## Risks
- Pinned to an older Datahike because of the JDBC mismatch. Mitigation: track upstream, and keep direct JDBC as the fallback.
- Per-call connection open may be slow with H2. Mitigation: benchmark (R9). On PostgreSQL a connection may then be cached per invocation. On H2 it may not (see the H2 reader decision).
- TLS `verify-full` is untested in production configuration. Covered by R4 tests.
- konserve-jdbc 0.2.101 passes only `:dbtype :jdbcUrl :host :port :dbname :classname :user :password` (and pool keys) to the driver. `:ssl` and `:sslmode` given as store keys are silently dropped: with them the c3p0 URL had no parameters, and `:sslmode "bogus"` still connected. TLS settings therefore take effect only inside `:jdbcUrl`. The PostgreSQL store config (task 3.6) must build `:jdbcUrl` with `ssl=true&sslmode=<mode>` (default `verify-full`) and no credentials, and task 3.8 must check the setting reaches the driver (a wrong hostname and an invalid mode both fail). The earlier probe's `:sslmode` key was not applied either; its TLS came from the driver default `prefer` against a server that requires TLS.

### Commit durability (task 4.10, corrected)
The earlier note said closing the last H2 connection flushes the file, so a commit reaches disk before the caller sees the acknowledgement. That was wrong: a `kill -9` after an acknowledged commit and before the connection close lost the commit (crash_commit_test `record-stage` killed `:after`, read `[0 []]` instead of `[1 [0]]`). The cause is the H2 MVStore `WRITE_DELAY`, default 500 ms: a commit is written to the file up to 500 ms later, so the acknowledgement does not imply durability. Experiment (H2 2.3.232, plain JDBC child, insert, commit, kill -9 on the commit marker, reopen, 15 trials): 15/15 lost with the default, 0/15 lost with `;WRITE_DELAY=0`.

Fix: `store-config :datahike-h2` in `src/selfdidactic/datahike.clj` appends `;WRITE_DELAY=0` to the H2 database name, so every commit is synced before the acknowledgement. Measured cost on the per-call open/transact/release path (`open-interval!`, 30 calls, p50): about 48 ms without, about 109 ms with. `crash_commit_test` passed 6 of 6 runs with the setting.

`with-conn` still releases the per-call connection in a `finally` (pool and last H2 connection closed); that is resource hygiene and `leak_test.clj` covers it, but it is not the durability mechanism. A kill between Datahike's acknowledgement and the caller seeing it is still handled by the ambiguous-acknowledgement path, which reconciles from committed history.

PostgreSQL: a commit is durable on the server when `COMMIT` returns under the default `synchronous_commit=on` (WAL flushed before the acknowledgement), so a client `kill -9` cannot lose an acknowledged commit and nothing is configured client-side. This is PostgreSQL's documented behaviour; it was not exercised against a live server here.

### Benchmark results (task 5.1, R9.1, R9.2)

Script and raw results: `experiments/bench/` (`bench.py`, `child.clj`, `results.md`). Each measurement is a child JVM with `-Xmx1g`, run sequentially with a timeout, in a temp dir. One sample per cell. PostgreSQL is supported through `SWITCHFIELD_TEST_PG_*` and was not run. Windows durability was not measured.

| backend | n | write p50 ms (open-interval) | restart first read ms | storage MB | used heap after GC MB |
|---|---|---|---|---|---|
| datalevin | 100 / 1,000 / 10,000 | 11 / 7 / 6 | 240 / 516 / 1,021 | 0.5 / 3.2 / 28 | 107 / 107 / 121 |
| mvstore | 100 / 1,000 / 10,000 | 6 / 12 / did not finish (timeouts at 1500 s and 3000 s) | 249 / 2,001 / none | 10 / 888 / 5,500 at 6,500 intervals | 106 / 109 / none |
| datahike-h2 | 100 / 1,000 / 10,000 | 82 / 97 / 149 | 1,350 / 1,468 / 2,986 | 26 / 715 / 10,178 | 112 / 118 / 157 |

- No whole-history serialization per write on Datahike H2: 100x more history gave 1.8x the write p50, where proportional cost would be about 100x. Latency still creeps up (last-decile mean 188 ms at 10,000).
- Regressions against Datalevin: H2 writes are 7 to 25 times slower (per-call open plus commit), restart is 3 times slower at 10,000, and **storage is 10.2 GB at 10,000 intervals against 28 MB, about 0.5 MB per write, roughly linear.** Cause verified in task 5.2: superseded Konserve index nodes that nothing collected. The automatic collection below caps it.
- Heap is 105 to 157 MB used after GC on every backend, peak under 700 MB with a 1 GB cap.
- Legacy MVStore also degrades badly (888 MB at 1,000 intervals, no completion at 10,000), so Datalevin is the only usable baseline at 10,000.

### Storage growth and automatic collection (task 5.2)

Evidence: `experiments/bench/results.md`, "Storage growth investigation" (`growth.py`, `growth.clj`, raw data in `growth-results.jsonl`).

Cause. The growth is superseded Konserve index nodes, not H2 free space. Each publish rewrites the touched index path (nodes of 20 to 35 KB at the default branching factor 512) and keeps the old nodes. Logical bytes in the Konserve table are 80 to 92% of the H2 file, growing about 0.65 MB per interval. `datahike.api/gc-storage` deleted 99.6% of the rows (130 MB to 0.6 MB logical at 300 intervals). H2 `SHUTDOWN COMPACT` alone packs the live chunks but removes no rows, and the file regrows faster afterwards. After gc, H2 reuses the freed space, so no compaction is needed.

Policy (implemented). `state/maintain!` collects garbage at safe points, and the runner calls it. It is an operating mechanism and needs no manual command:
- When: after each stage commit (`complete-stage!`) once this process has made `gc-every-publishes` (200) publishes since the last collection, and always after `finish-run!`. Both points hold the run lock and no call is mid-write. The count is per JVM, so a resumed run starts at zero and its finish still collects.
- How: `gc-storage` with `remove-before` = now, inside the same per-call connection and JVM monitor as every other state call. `:min-age-ms` is 0 on H2, because the embedded file admits one process and only the run-lock owner writes. It is 60 s on PostgreSQL as a margin against other processes. The promise is awaited with a 10-minute bound.
- Guard: a runner whose epoch is no longer held skips collection. `maintain!` never throws. A failure is logged as a warning and retried at the next threshold, and it never fails a run.
- What it keeps: the current database value, which holds every run, interval, stage, cursor, feedback entry and the epoch. What it drops: Datahike commit snapshots older than now. No requirement reads them. Requirement "history" (R5.4, R6.8, R7) means Switchfield's own records, and the store already uses `:keep-history? false`.
- Crash safety: a `kill -9` mid-collection left committed state intact, and the next collection finished the job. Fingerprints of the resumable state were identical before and after every collection.
- Cost, measured at 8,000 intervals: the file peaked at 65 MB and ended at 18 MB (10 GB without collection at 10,000). Each collection took 0.4 to 2.3 s, about 9% of write time. No interval was lost, checked every 50 intervals. During a collection an H2 reader (UI) waits on the file like any other call. Collections are under 3 s, inside the 3 s checkout timeout, but near it, so a UI poll may occasionally report busy and retry.
- Ceiling: the trigger counts publishes and ignores value size (`ponytail:` note in code). A size-based trigger is the upgrade path if payloads grow.

Rejected at the source:
- Datahike's `:online-gc` (in-commit deletion of freed addresses) was not adopted. It deletes inside every commit and is an additional writer path. The explicit collection is enough.
- Branching factor 64 cut uncollected growth to about 0.3 MB per interval. It was rejected because it silently lost committed intervals twice, at the same point (7,200 to 7,250 intervals, with collection), and hit `:state-busy` without collection. The root cause is not established. The default factor showed neither problem.
- H2 `RETENTION_TIME=0` and `MAX_COMPACT_TIME` made no difference.

Open for 5.2: PostgreSQL growth and gc timing are not measured. The command is in `results.md`, and the user runs it. Windows durability is still unmeasured.

### Proposed performance budget (proposal only, not approved)

For embedded H2 at 10,000 intervals on the benchmark machine:

| metric | proposed budget | measured |
|---|---|---|
| write (open-interval) p50 / p95 | ≤ 200 / ≤ 300 ms | 149 / 227 ms |
| restart first read | ≤ 4 s | 3.0 s |
| storage | ≤ 100 MB, and no growth proportional to writes | 65 MB peak at 8,000 intervals with the policy. Without it, 10 GB |
| used heap after GC | ≤ 200 MB | 157 MB |
| single collection | ≤ 3 s (the H2 checkout timeout) | ≤ 2.3 s |

The default backend is **not decided**. That decision and this budget wait for the checkpoint, the PostgreSQL measurement and the Windows durability run.

## Open questions
None. Resolved by the user:
- `password_command` and plaintext `password` are honored only from the user-level config. A repository-level config may use only `password_env`.
- Specifying several credential options is not an error: the priority order (command, env, plaintext) applies and a warning names the options present, never their values.
