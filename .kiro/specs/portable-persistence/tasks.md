# Implementation Plan: Portable JVM distribution and Datahike persistence

Each task references requirements in `requirements.md` and design sections in `design.md`. Write tests before the production change they cover. Use temporary stores and disposable credentials only, never personal history. Keep the R10 dependency pins. Do not upgrade any of them.

Tasks marked **[PG]** need a disposable PostgreSQL database and are gated on `SWITCHFIELD_TEST_PG_*` environment variables. Missing PostgreSQL credentials skip only the PostgreSQL variant of a test. The H2 counterpart of every backend-parameterized test must still run, and a test run with no PostgreSQL settings must report the PostgreSQL cases as skipped, not passed. Add a check that fails if the PostgreSQL variants are absent from a run that has the variables set.

Ordering constraint: task 1.2 must be resolved, and any fallback recorded in `design.md`, before task 4 starts. Tasks 4.4 and 4.6 depend on it.

- [x] 1. Dependencies and de-risking spikes
  - [x] 1.1 Add the exact R10 baseline to `deps.edn`, with `org.lz4/lz4-java` excluded on both the Datahike and Konserve JDBC paths. Confirm `clojure -Stree` resolves with Datalevin still present and that no pin moved
    - _Requirements: R10.1, R10.2_
  - [x] 1.2 Spike: confirm `:db/cas` works inside the pinned Datahike writer on H2 and PostgreSQL **[PG]**. If it does not, choose and record the fallback in `design.md` now, before any phase 4 task. Task 4.4 depends on this. H2 is verified even when PostgreSQL is unavailable
    - _Requirements: R6.4_
  - [x] 1.3 Spike: cross-JVM freshness test on the pinned versions for H2 and PostgreSQL **[PG]**. Cases: a held connection that takes a new snapshot after another JVM commits, and a reconnecting reader. Record which cases see acknowledged commits. Keep connect-per-call unless a held connection passes
    - _Requirements: R6.10_
  - [x] 1.4 Spike: decide how an embedded H2 store serves a UI reader while a pipeline child writes (per-call open, `AUTO_SERVER`, or snapshot read-through). Keep Switchfield's own run lock as the ownership mechanism. Record the choice in `design.md`
    - _Requirements: R2.1, R6.3_
  - [x] 1.5 Record the license, vulnerability and Java 21 audit, and the inventory of optional native resources per dependency, in `docs/` or `experiments/datahike/`
    - _Requirements: R1.1, R9.4_
  - [x] **Checkpoint:** review the spike results with the user. Update `design.md` where a spike changed an assumption. Phase 4 does not start until 1.2 has a confirmed mechanism or a recorded fallback

- [x] 2. Datahike state adapter (H2)
  - [x] 2.1 Add the strict schema, EDN codec (strict reader, no tag readers) and store config as calculations in a new Datahike namespace. Unit-test round trips of keyword and integer keys, sets, lists, nil, Unicode and large strings, and rejection of unsupported values with a field-specific, non-sensitive error
    - _Requirements: R5.3_
  - [x] 2.2 Add connection open and release, create-if-absent with schema, and encode and decode wrappers behind `state.clj`, dispatching on backend. Keep the public API and plain-data results
    - _Requirements: R2.1, R5.1, R5.7_
  - [x] 2.3 Parameterize `state_test` and `runner_test` over `datahike-h2` with a new `datahike_test.clj` (copy the MVStore wrapper pattern) and make them pass
    - _Requirements: R5.2, R5.4, R5.5, R5.6, R2.4_
  - [x] 2.4 Test atomic stage and cursor rollback on an invalid value, ID stability across reopen, and resume from a separate JVM with the same run ID and skipped stages
    - _Requirements: R2.3, R5.2, R5.6_
  - [x] 2.5 Test that an interval is durably readable from a second connection before its agent is dispatched
    - _Requirements: R5.2_
  - [x] 2.6 Test that reading a branch that never ran creates no `db/` directory
    - _Requirements: R2.4_

- [x] 3. Configuration, credentials and store identity
  - [x] 3.1 Delete `read-via-yogthos!` so `load-config!` returns the parsed map directly. Remove the `yogthos/config` dependency if nothing else uses it. Test that loading a config containing a password creates no file
    - _Requirements: R4.2_
  - [x] 3.2 Add `datahike-h2` and `datahike-postgresql` to `config.clj` validation. Reject `datahike-h2` with a `[postgresql]` table, `datahike-postgresql` without one, legacy `[datalevin]`, `datalevin` and `mvstore` (as migration-required errors), unknown keys, a bad port and an invalid `sslmode`. Remove `datahike-file` from any accepted values
    - _Requirements: R4.1, R4.3, R7.2_
  - [x] 3.3 Implement credential source selection (command, then env, then plaintext) as a calculation, and the resolver action: no-shell command execution with timeout, trimmed stdout, fail-closed on non-zero exit, timeout or empty output, no fall-through when a selected source fails, a names-only warning when several are set, and a validation failure when none is. Test each case, including that secrets are absent from errors and logs
    - _Requirements: R4.2, R4.4_
  - [x] 3.4 Derive the store UUID and SQL-safe table name from at least 128 bits of the SHA-256 scope digest (scope = hostname plus canonical branch-state directory). Store the full scope and validate it on open. Test determinism, isolation between scopes and identifier safety
    - _Requirements: R3.2, R3.3, R3.6_
  - [x] 3.5 Implement the local binding and manifest file (backend, store UUID, store-format version, no secrets). Refuse a backend change without explicit migration or explicit new-history initialization
    - _Requirements: R2.1, R4.6_
  - [x] 3.6 Implement the PostgreSQL store, including a direct connectivity probe and a parameterized table lookup before any Datahike existence check. Absent returns nil or `[]` and creates nothing. Connection, TLS and authentication failures raise a redacted `:remote-state-unavailable` error, never absence and never a fallback. Only `begin-run!` creates a store. Test an unreachable host, bad credentials, a genuinely absent store, and a case where Konserve's existence check would return false on error **[PG]**
    - _Requirements: R3.1, R3.4, R3.5, R4.4_
  - [x] 3.7 Implement redaction across exceptions (nested causes included), logs, CLI output, displayed config and UI JSON, with tests that scan them for the password and URI user info
    - _Requirements: R4.2, R4.4_
  - [x] 3.8 Test TLS: `verify-full` is the default, a wrong hostname fails, and a deliberate documented override works **[PG]**
    - _Requirements: R4.3_
  - [x] 3.9 Strip the variable named by `password_env` from the environment given to external agents and harness commands. Trusted Switchfield children keep it or resolve the credential themselves. Test both directions
    - _Requirements: R4.5_
  - [x] 3.10 Run the contract suites against a disposable PostgreSQL database and add a two-scope isolation test in one database **[PG]**
    - _Requirements: R3.1, R3.3, R5.5_
  - [x] 3.11 Update `resources/switchfield.toml` with the new defaults and settings
  - [x] **Decision needed before 3.3 ships:** whether `password_command` and plaintext `password` are honored from a repository-level config or only from a user-level config (`design.md`, Open questions). Ask the user

- [x] 4. Run ownership and concurrency
  - [x] 4.1 Move the authoritative resume read under the acquired run lock in `runner.clj`. Ensure no agent or worktree change happens before ownership is established
    - _Requirements: R6.3, R6.6_
  - [x] 4.2 Hold the local interprocess run lock (existing branch lock, with stale-lock recovery) for the whole run on every backend, PostgreSQL included. Change `acquire-lock!` so `--force-unlock` clears the lock only when `lock-problem` classifies it as stale (same host, holder dead). Test, on H2 and PostgreSQL configurations, that with a live runner holding the lock and an agent running, `--force-unlock` fails, leaves the lock and the agent untouched, and does not let the second run publish or modify the worktree. Also test a lock held on another host and an unreadable lock file (both refused), a genuinely stale lock (cleared), and two simultaneous forced runs (only one wins)
    - _Requirements: R6.3, R6.5, R6.11_
  - [x] 4.3 Implement the PostgreSQL run lock on a dedicated JDBC connection separate from Datahike's, held for the whole run, so that a second run on the same scope fails before dispatch and distinct scopes run in parallel **[PG]**
    - _Requirements: R6.3_
  - [x] 4.4 (depends on 1.2) Implement the `:store/epoch` datom: acquiring ownership increments it by compare-and-set, and every publish carries a compare-and-set against the held value, on H2 and PostgreSQL. Test that a displaced runner's publish is rejected even though its Datahike connection is healthy
    - _Requirements: R6.4_
  - [x] 4.5 Add a lease watch on a timer that runs while agents execute (not only before dispatch and publish), checking the local lock, the PostgreSQL session and the epoch. Make the poll interval a documented configurable constant
    - _Requirements: R6.5_
  - [x] 4.6 On ownership loss (local lock taken, PostgreSQL session gone, epoch rejection), stop dispatching, terminate every active agent process tree via the existing stop-run mechanism, then abort the run without acquiring a replacement lease. Test with a long-running agent that is killed, and that the next run's Git reconciliation repairs its worktree changes. Test with `pg_terminate_backend` on the lock session while the Datahike connection stays open **[PG]**
    - _Requirements: R6.5_
  - [x] 4.7 Serialize feedback completion's read-modify-write as one writer operation, and test that concurrent writers cannot lose an update
    - _Requirements: R6.2, R6.4_
  - [x] 4.8 Test two JVMs on the same scope (second fails before dispatch), on distinct scopes (both succeed), and fresh reads after acknowledged commits on every pattern the adapter uses **[PG]**
    - _Requirements: R6.3, R6.4, R6.10_
  - [x] 4.9 Test kill-at-commit in subprocesses, with whole-commit visibility on restart, and ambiguous-acknowledgement reconciliation (fail the invocation, inspect committed history before dispatch, no blind retry) **[PG]**
    - _Requirements: R6.1, R6.7, R6.8_
  - [x] 4.10 Test for leaked file handles, connection pools, locks and threads across repeated open, release and failure paths, and a clean exit after a pipeline
    - _Requirements: R6.9_

- [x] 5. Benchmark and decide the default
  - [x] 5.1 Write a reproducible benchmark script, outside the shipped runtime, for 100, 1,000 and 10,000 representative intervals. Measure read and write latency, restart latency, storage size and heap against Datalevin and MVStore, and publish the results and any regressions. Confirm there is no whole-history serialization per write
    - _Requirements: R9.1, R9.2_
  - [x] 5.2 Propose the performance budget and decide whether embedded H2 becomes the default, based on P02, P08 and P14 and including Windows durability
    - _Requirements: R9.3, R2.1_
  - [x] **Checkpoint:** user approves the budget and the default before the legacy code is isolated

- [x] 6. Legacy removal and detection (no migration: user decision, supersedes R7 export/import)
  - [x] 6.1 Remove Datalevin and MVStore from the runtime: delete `mvstore.clj`, `datalevin_compat.clj` and the legacy branches in `state.clj`, `runner.clj` and `cli.clj`, drop the Datalevin dependency and its `--add-opens` needs, and delete the legacy tests (`mvstore_test`, `mvstore_native_free_test`, `datalevin_compat_test`, and the Datalevin-backend parameterization of `state_test`, `runner_test` and `remote_state_test`). Make `datahike-h2` the backend the contract suites run on by default. Update `requirements.md` R7 and `design.md` to record that export, import, ID remapping and fresh-history commands are cancelled
    - _Requirements: R7.1_
  - [x] 6.2 Detect legacy databases (a legacy `db/` directory without a binding, Datalevin or MVStore files, and a legacy `[datalevin]` or `mvstore` configuration) and fail with a clear `:legacy-state-detected` error that tells the operator to remove or archive the directory. Never delete, move, overwrite or ignore the source. Cover a remote backend selected while legacy local `db/` contents exist. Test each case and that the source is left byte-identical
    - _Requirements: R7.2_
  - [x] 6.3 Document the breaking change in the release notes (existing Datalevin and MVStore state is not read; unfinished runs do not resume; how to archive the old `db/`)
    - _Requirements: R7.2, R11.1_

- [x] 7. Packaging and launch
  - [x] 7.1 Split `deps.edn` into base and `:desktop` (JavaFX). Datalevin and the MVStore adapter are already gone (6.1). Remove the Datalevin `--add-opens` flags where no longer needed. Document and test any that remain on the real JAR
    - _Requirements: R1.1, R1.7_
  - [x] 7.2 Add `uber-jvm` to `build.clj`, producing `target/switchfield-jvm.jar` from the base basis without resolving JavaFX or compiling `DesktopStartup.java`. A missing compiled frontend is a clear build error. Exclude the optional LZ4 JNI resources during packaging and fail the build if any native binary remains in the JAR
    - _Requirements: R1.1, R1.7_
  - [x] 7.3 Update the Java launcher, `switchfield.clj`, `launcher.clj` and `ui/runs.clj` so no arguments in the portable JAR means `--headless`, help, version, validate, pipeline and explicit `--headless` keep their meanings, and child runs work without JavaFX
    - _Requirements: R1.3, R1.4, R1.5_
  - [x] 7.4 Confirm the desktop `uber` still opens the desktop UI and uses the new state engine
    - _Requirements: R1.6_
  - [x] 7.5 Add the native-free artifact test: dependency and content scan, plus a JVM library-load audit during a real pipeline run (not only `--version`)
    - _Requirements: R1.1, R1.2_
  - [x] 7.6 Test the exact portable JAR end to end: the browser UI launches a child run, stops it and resumes it, with correct assets
    - _Requirements: R1.5_

- [x] 8. CI and release
  - [x] 8.1 Add a CI job that builds the portable JAR once and uploads it
    - _Requirements: R8.1_
  - [x] 8.2 Add smoke jobs that download that exact JAR and run it on Linux and Windows, plus Linux ARM64, macOS and FreeBSD where runners exist. Claim support only for platforms actually tested
    - _Requirements: R8.2_
  - [x] 8.3 Update release orchestration and `dev/release_smoke.clj` so `switchfield-jvm.jar` ships independently of the desktop matrix, and keep the existing desktop packaging jobs
    - _Requirements: R8.3_

- [x] 9. Documentation and final acceptance
  - [x] 9.1 Update `README.org` and `doc/manual.org`: the portable artifact, both configuration examples, the three credential sources and their trust boundary (a repository-supplied `password_command` runs a command, plaintext puts a secret in a file), database permissions, TLS, supported JVM and OS, the breaking change for legacy state (no migration), backup and recovery, and the automatic storage collection
    - _Requirements: R3.4, R4.2, R11.1_
  - [x] 9.2 Document credential isolation limits: removing the variable only prevents accidental inheritance. Recommend a least-privilege database account, keeping the password out of files an agent can read, and a separate OS account or sandbox for untrusted agents
    - _Requirements: R4.5, R11.1_
  - [x] 9.3 Run the source and packaged test suites, including the **[PG]** tasks against a disposable database, and verify acceptance P01–P14 against the exact release artifact
    - _Requirements: R11.2_

- [x] 10. Follow-up: TLS trust
  - [x] 10.1 Add an optional `sslrootcert` setting to `[postgresql]` (a file path, passed to the driver through the JDBC URL) so `verify-full` works with a private CA. Validate the path, test it live against the throwaway database (real host name succeeds, wrong host fails on host name), update the manual and acceptance.md, rebuild the portable JAR and rerun `dev/verify_jvm_jar.sh`
    - _Requirements: R4.3_

- [x] 11. Follow-up: unattended commits
  - [x] 11.1 Every Git commit made by the Switchfield orchestrator (`git.clj` and any other commit site) runs with `commit.gpgsign=false` (and `tag.gpgsign=false` if it tags), so a service without a pinentry or agent never blocks or fails on signing. Apply it at the shared Git invocation point, not per caller. Test that a repository with `commit.gpgsign=true` and an unusable `gpg.program` still commits. Remove the workaround from the dev scripts that make temp-repo commits, and document it in the manual
    - _Requirements: R1.5_

- [x] 12. Follow-up: CI fix for PR 67
  - [x] 12.1 Fix the `jvm-jar` CI failure: the leftover-process check in `dev/verify_jvm_jar.sh` matches its own command line when the JAR path is passed as an argument (CI does, local default does not). Match only java processes, audit the other dev scripts for the same self-match, make the smoke call use `--portable`, and reproduce by running the script exactly as CI does (with the argument)
    - _Requirements: R8.1_

- [x] 13. Manual verification
  - [x] 13.1 Rebuild `target/switchfield-jvm.jar` and run the Linux UI stop, start and resume flow against it, then check what the UI itself reports
    - _Requirements: R1.5_

- [x] 14. Release 0.2.0-beta.1
  - [x] 14.1 Prepare the release commit on branch `release-0.2.0-beta.1`: bump `program-version` to `0.2.0-beta.1` (and any other place that hard-codes the version), move the CHANGELOG `Unreleased` section under a `0.2.0-beta.1` heading with the date, and check the release notes text for the GitHub release. Do not commit
    - _Requirements: R8.3_

- [x] 15. Fix flaky leak test
  - [x] 15.1 `h2-repeated-open-release-and-failures-leak-nothing` failed once on master CI (`leak_test.clj:113`, threads 18 after against 17 before) and passes locally and on the PR. Find which thread is slow to exit, and make the check robust (wait for the thread set to settle within a bounded timeout, and report the extra thread names on failure) without weakening what it proves: a real leak must still fail. Do not commit
    - _Requirements: R6.9_

- [x] 16. Follow-up: macOS smoke leg is advisory
  - [x] 16.1 In `.github/workflows/ci.yml` make the macOS smoke leg advisory: `timeout-minutes: 20` on the jvm-smoke job, `continue-on-error` only for the macOS matrix entry, and `release-jvm` requires only the Linux x64, Linux ARM64 and Windows legs to have succeeded (a skipped, cancelled or failed macOS leg must not block it). Reword the CHANGELOG, README and manual platform claims so macOS arm64 is described as smoke-tested in CI when runner capacity allows, and keep the other three platforms as claimed. Do not commit
    - _Requirements: R8.2_
