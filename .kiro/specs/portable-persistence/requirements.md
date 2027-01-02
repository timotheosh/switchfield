# Requirements: Portable JVM distribution and Datahike persistence

Source: `docs/superpowers/specs/2026-12-31-portable-persistence-design.md` (feasibility passed 2026-12-31; baseline `88bb3d6`).

## Introduction

Switchfield ships as one platform-independent headless JAR that runs on Java 21 without JavaFX, Datalevin/LMDB or any application native library. Durable, resumable execution and Datalog queries stay. Local users get embedded persistence with no database server. Users with a server get PostgreSQL. Git stays the authority for work products. The state database stays the authority for execution checkpoints.

Out of scope: filesystem (Datahike file store) persistence for this release (H2 and PostgreSQL are sufficient), the native coding harness, moving Git worktrees between machines, arbitrary SQL over Datahike tables, new UI workflows, other Konserve backends, forking a database engine, and vector retrieval.

## Requirements

### R1. Native-free portable artifact (P01, P11)

**User story:** As an operator, I want one JAR that runs on any supported JVM, so that I can deploy without platform-specific builds.

1. WHEN the portable JAR is built THEN its dependency tree SHALL contain no JavaFX, Datalevin or LMDB. A dependency MAY bundle optional native resources, but the packaged JAR SHALL contain no native binaries. In particular, the optional LZ4 JNI resources (`.so`, `.dll`, `.dylib`, `.jnilib`) SHALL be excluded during packaging, so that LZ4 uses its pure-Java implementation. Removing them from an assembled release to hide a required dependency does not satisfy this.
2. WHEN the portable JAR executes a pipeline THEN JVM library-load logs SHALL show only JVM and system libraries, not only on `--version`.
3. WHEN the portable JAR starts with no arguments THEN it SHALL start the loopback web server, the same as `--headless`.
4. WHEN help, version, validate, a pipeline, or explicit `--headless` is requested THEN behavior SHALL be unchanged.
5. WHEN the browser UI launches, stops and resumes a child run THEN it SHALL work with the portable JAR alone, with correct assets and no JavaFX.
6. WHEN the desktop JAR starts with no arguments THEN it SHALL open the desktop UI and use the new state engine.
7. Building the portable JAR SHALL NOT resolve JavaFX or compile `DesktopStartup.java`. A missing compiled frontend SHALL be a clear build error.

### R2. Embedded default persistence (P02)

1. WHEN no storage is configured THEN the system SHALL use embedded file-backed H2 through Datahike under the branch's `db/` directory, with a versioned store manifest and stable UUID.
2. WHEN a fresh store runs a command pipeline THEN no external database SHALL be required.
3. WHEN a different JVM reopens the store THEN it SHALL resume with the same run ID and skip completed stages.
4. WHEN a branch that never ran is read THEN no `db/` directory SHALL be created and results SHALL be nil or `[]`.
5. Filesystem persistence (`datahike-file`) is out of scope for this release and SHALL NOT be offered as a backend. The system SHALL NOT switch between backends silently.

### R3. PostgreSQL persistence (P03)

1. WHEN `backend = "datahike-postgresql"` is configured THEN the same scenario as R2 SHALL work with no local `db/` history.
2. A scope SHALL be the hostname plus the canonical branch-state directory, preserving existing Switchfield semantics. Each scope SHALL map deterministically to a distinct physical store: one store UUID and one SQL-safe table name derived from at least 128 bits of the SHA-256 scope digest, with the full scope validated on open.
3. WHEN checkouts with different scopes share one database THEN they SHALL NOT see or interfere with each other.
4. The system SHALL use a pre-provisioned database and account, SHALL NOT create or drop databases, and SHALL NOT require superuser rights. The manual SHALL list the required permissions.
5. WHEN a remote store is absent THEN reads SHALL return nil or `[]` without initializing history. WHEN the server is unreachable THEN the system SHALL fail, not report a missing store.
6. The system SHALL NOT interpolate untrusted identifiers into SQL.

### R4. Configuration, credentials and TLS (P09)

1. WHEN configuration is malformed, mixed, inapplicable, or has a missing credential THEN validation SHALL fail before execution with no fallback to local storage.
2. The PostgreSQL password SHALL come from one of three `[postgresql]` options: `password_command` (an argument array, for example `["pass", "show", "switchfield/postgresql"]`), `password_env` (an environment variable name), or `password` (plaintext). WHEN more than one is configured THEN the system SHALL use the first in the order command, then env, then plaintext, and SHALL log a warning naming the options present but never their values. The password SHALL be resolved only when a store is opened. It SHALL NOT appear in serialized config, command-line arguments, exception causes (nested included), logs, displayed config or UI JSON.
   - `password_command` SHALL run without a shell, with a bounded timeout, SHALL take the password from stdout with one trailing newline removed, and SHALL fail closed on a non-zero exit, timeout or empty output. Its stderr and arguments SHALL NOT be surfaced in errors or logs.
   - WHEN `password_env` is the selected source and the variable is unset or empty THEN the system SHALL NOT fall through to a lower-priority source. A source that is selected and fails is an error. Fall-through applies only to sources that are not configured.
   - `password_command` and `password` SHALL be honored only from the user-level config (`$XDG_CONFIG_HOME/switchfield/switchfield.toml`, else `~/.config/switchfield/switchfield.toml`). A repository-level `switchfield.toml` MAY use only `password_env`. WHEN a repository-level config contains `password_command` or `password` THEN validation SHALL fail with an error that names the key and no value.
   - WHEN none of the three is configured THEN validation SHALL fail before execution.
   - Loading configuration SHALL NOT write its contents, including any plaintext password, to an intermediate file.
3. TLS with hostname verification (`verify-full`) SHALL be the default. Deliberate development overrides SHALL be documented.
4. WHEN the server is unreachable or TLS is invalid THEN the failure SHALL be safe and credential-free in CLI, logs and API.
5. Trusted Switchfield child processes (such as pipeline runs launched by the UI) SHALL receive the database credential environment variable when `password_env` is in use, or SHALL resolve the credential themselves. External coding agents and harness commands SHALL NOT inherit it. The environment passed to them SHALL have it removed, and this SHALL be tested.
6. Once a branch adopts a backend and store, non-secret binding metadata SHALL be persisted locally. A different backend SHALL be refused while the binding exists; the operator removes or archives the branch `db/` directory to start again.

### R5. Persistence API compatibility (P04, P05, P06)

1. The signatures and plain-data results of `runs`, `unfinished-run`, `begin-run!`, `restore-feedback!`, `pending-findings`, `open-interval!`, `complete-interval!`, `record-stage!` and `finish-run!` SHALL be retained.
2. An interval SHALL be durably created before its agent is dispatched. WHEN a stage and cursor, or an interval, result and feedback, commit successfully THEN both facts SHALL persist across reopen. WHEN a typed value is invalid THEN an error SHALL be raised and neither fact SHALL change.
3. Real runner records SHALL round-trip exactly, including keyword and integer keys, sets, lists, empty and nil nested values, Unicode, large output and feedback identities. Unsupported values SHALL be rejected before commit with a field-specific, non-sensitive error.
4. Failed or restored intervals SHALL NOT acknowledge input. Restore SHALL preserve history.
5. Run ordering, latest-run selection, generations, restart, fingerprint invalidation, Git rollback, stop/resume and log references SHALL match the existing state and runner contract tests.
6. Numeric IDs returned by `begin-run!` and `open-interval!` SHALL remain stable across reopen. `run/id` SHALL NOT be a unique key.
7. Datahike connection and entity objects SHALL NOT leak into calculations.

### R6. Durability, ownership and concurrency (P07, P08, P13)

1. Every successful call SHALL return only after durable publication. No fire-and-forget commits or dropped errors.
2. The read-modify-write in feedback completion SHALL be serialized as one operation under the writer mechanism.
3. WHEN two invocations race on the same scope THEN the second SHALL fail before dispatching any agent or touching the worktree. Distinct scopes SHALL run in parallel.
4. WHEN a separate process or connection attempts to write THEN it SHALL NOT overwrite another writer's state. A stale writer SHALL be rejected by backend fencing.
5. WHEN ownership is lost (the PostgreSQL session or lock, the local run lock, or a publish rejected for a newer owner) THEN dispatch SHALL stop, every active agent process tree SHALL be terminated, the run SHALL abort, and no replacement lease SHALL be acquired transparently. A local interprocess run lock SHALL be held for the whole run on every backend, in addition to any database lock.
6. The authoritative resume read SHALL happen under the acquired run lock.
7. WHEN a process is killed at transaction boundaries THEN after restart only whole commits SHALL be visible.
8. WHEN a commit acknowledgement is ambiguous THEN the invocation SHALL fail. On restart the system SHALL inspect committed history before dispatch and SHALL NOT retry mutations blindly.
9. Repeated open, release and failure paths SHALL NOT leak file handles, pools, locks or threads. Exit after a pipeline SHALL be clean.
10. WHEN a new database snapshot is acquired THEN it SHALL see all previously acknowledged commits, including those from other invocations. A snapshot already held SHALL remain immutable.
11. `--force-unlock` SHALL clear a run lock only when its holder is provably stale (its process is dead on this host). WHEN the holder is alive, or is on another host, or cannot be verified THEN `--force-unlock` SHALL fail, SHALL leave the lock in place, and SHALL NOT affect the holder's agents.

### R7. Legacy state detection (P10)
Decision (user, task 6.1): export, import, ID remapping and fresh-history commands are cancelled. There is no database migration. Legacy Datalevin and MVStore state is detected and refused; Switchfield never reads, converts, moves or deletes it.
1. The runtime SHALL NOT open legacy data or load native libraries. Datalevin and MVStore are removed from the runtime.
2. WHEN a legacy `[datalevin]` config, explicit `datalevin` or `mvstore`, or unmarked legacy `db/` contents are found THEN the system SHALL refuse to run with a clear error (`:legacy-state-detected` for legacy `db/` contents, task 6.2) that tells the operator to remove or archive the directory. This includes the case where a remote backend is selected.
3. The source SHALL NOT be deleted, moved, overwritten or ignored.
4. Unfinished legacy runs SHALL NOT resume. The release notes SHALL say so (task 6.3).
### R8. CI and release (P12)

1. CI SHALL build the portable artifact once and test that exact artifact on different OS and architecture runners. It SHALL NOT rebuild per platform.
2. The portable smoke test SHALL run at minimum on Linux and Windows. Linux ARM64, FreeBSD and macOS SHALL be exercised where available. Untested platforms SHALL NOT be claimed as supported.
3. The release SHALL include `switchfield-jvm.jar` independently of desktop builds. The existing desktop matrix SHALL be maintained.

### R9. Performance and dependency hygiene (P14)

1. The implementation SHALL include a reproducible benchmark of state read and write latency, restart latency, storage size and heap at 100, 1,000 and 10,000 representative intervals against Datalevin/MVStore. Its measurements and regressions SHALL be published. Switchfield itself SHALL NOT gain benchmarking functionality.
2. Whole-history serialization SHALL NOT be required per write.
3. A performance budget SHALL be proposed from the measurements before promotion.
4. A dependency, license and security audit and Java 21 compatibility check SHALL be completed. The LZ4 JNI resources SHALL be proven unnecessary in the final release.

### R10. Dependency baseline (mandatory constraint)

1. The implementation SHALL use exactly these tested versions, and SHALL NOT upgrade them without a new feasibility pass:

| Dependency | Version |
|---|---|
| org.replikativ/datahike | 0.8.1804 |
| org.replikativ/konserve | 0.9.378 |
| org.replikativ/konserve-jdbc | 0.2.101 |
| at.yawk.lz4/lz4-java | 1.15.0 |
| com.h2database/h2 | 2.3.232 |
| org.postgresql/postgresql | 42.7.4 |

2. `org.lz4/lz4-java` (1.8.0, vulnerable) SHALL be excluded on both the Datahike and Konserve JDBC dependency paths. Newer Datahike (for example 0.8.2029) is incompatible with konserve-jdbc 0.2.101 and SHALL NOT be used.

### R11. Documentation

1. `README.org` and `doc/manual.org` SHALL cover the portable artifact, configuration, database permissions, TLS, supported JVM and OS, migration, backup and recovery.
2. Both packaged and source test suites SHALL pass before promotion.
