# Datahike feasibility: first executable results

2026-12-31, Linux x86_64, OpenJDK 21.0.13.1, Clojure 1.12.6.
Production code and dependency configuration unchanged.

## Resolved candidates

The isolated `deps.edn` pins Datahike 0.8.2029, Konserve JDBC 0.2.101,
PostgreSQL JDBC 42.7.4 and H2 2.3.232. Datahike brings Konserve 0.9.418;
the JDBC backend was published against Konserve 0.9.378.
The isolated basis also pins RoaringBitmap 1.6.29 (rather than Datahike's
1.6.20) and tools.logging 1.2.4 (rather than JDBC's transitive 1.2.1):
these versions were already resolved/cached by the parent project.
The complete classpath and dependency tree resolved without further downloads.

## File store: PASS (limited smoke)

`probe.clj` created a strict-schema file database with `:keep-history? false`,
`:writer-ownership :shared` and `:require-fencing :machine`. The last
option requires a **domain keyword**, not a Boolean; initial attempt with
`true` was rejected by the pinned release. Konserve's file store declares
machine-local fencing; JDBC source declares global fencing for PostgreSQL.

Separate JVMs (no Datalevin JVM opens) produced:

    Seed committed, run and interval IDs: 20 21
    Reopen, query, pull, EDN, interval and stage atomic rollback verified.

This proves creation, release/reopen, Datalog scalar and collection finds,
input binding, wildcard pull including nested ref shape, temporary numeric
IDs, strict schema validation, a successful stage+cursor transaction and
successful interval+feedback transaction. A rejected stage transaction left
both cursor and stage count unchanged. A synthetic representative payload
included a 90,000-character string, Unicode, nested maps with integer keys,
sets, lists, nil, booleans and feedback IDs; it round-tripped with EDN.
The live runner and the full state/runner contract tests have not been ported
or executed; crash recovery, concurrent writers, migration, and performance
are not established.

Datahike emits a warning when value caps are unspecified. Determine explicit
caps or a chunked/alternative value encoding from the real runner workload;
do not blindly enable defaults if they truncate or reject legitimate output.
Datahike also logs transaction data and exception details on invalid writes;
production integration must prevent sensitive state and credentials from
escaping through library logging.

## Native dependencies: partial PASS

Class-path archive inspection found native resources in only one dependency,
`at.yawk.lz4/lz4-java 1.15.0` (nine JNI binaries). The artifact also contains
pure-Java implementations; Konserve defaults to uncompressed storage, and its
zstd-java 0.1.16 dependency is pure Java (no native resource found).

Across the seed, reopen and explicit additional reopen with all nine LZ4
native files removed from a scratch copy of the JAR and an empty
`java.library.path`, the audit recorded only `libjsvml.so` and JDK
`libnio.so`, `libzip.so`, `libjimage.so`, `libnet.so`. No application
native library loaded. The stripped-classpath reopen passed. The modified
JAR was for testing only, not a published dependency or production deliverable.
A fully native-resource-free release remains a packaging acceptance task;
prefer supported JVM-only dependencies or explicit audited filtering of
optional LZ4 resources, with full packaged tests.

The Konserve file-store implementation fails on directory-open/force errors
by default, including Windows AccessDeniedException, rather than claim false
durability. Its explicitly unsafe directory-sync override is not acceptable as
an automatic production workaround. Windows viability of the proposed default
file backend must be tested, with an alternative portable local store if needed.

## JDBC H2: FAIL — upstream version incompatibility

H2 was used only as a disposable local JDBC smoke test, not as a substitute
for a PostgreSQL verification. Database creation failed before application
transactions:

    java.lang.AbstractMethodError: Receiver class konserve_jdbc.core.JDBCTable
    does not define or inherit an implementation of ... _store_exists_QMARK_
    of interface konserve.impl.storage_layout.PBackingStore

Follow-on error:

    No implementation of method: :-assoc-serializers ... for class
    clojure.lang.PersistentArrayMap

Source inside the installed JARs confirms that Konserve 0.9.418 requires
`(-store-exists? [this env])` on PBackingStore, and JDBC 0.2.101's JDBCTable
does not implement it. This is a shared JDBC backing protocol problem, not an
H2 SQL dialect error. The JDBC source implements a high-level store-exists
multimethod but that does not implement the new low-level protocol method.
The JDBC artifact declares Konserve 0.9.378. PostgreSQL is not verified and
is expected to hit this same shared backend incompatibility.

A public Clojars candidate, Datahike 0.8.1804, declares Konserve 0.9.378,
matching JDBC 0.2.101:
https://clojars.org/org.replikativ/datahike/versions/0.8.1804
. It is a candidate only: verify API, known bugs, security, fencing and
durability on that release rather than forcing today's Datahike to use an
older Konserve or patching the protocol locally. Alternatively prefer an
upstream JDBC release compatible with Konserve 0.9.418 or newer matched pair.

PostgreSQL client and driver are installed but no disposable local server
is available (server binaries absent, pg_isready reports no response,
Podman cannot create runtime state under the sandbox). No external server
was contacted.

## Reproduce

From this directory, after priming the dependencies:

    python3 run.py --backend file
    python3 run.py --backend file --without-lz4-natives
    python3 run.py --backend h2

The wrapper creates a new scratch directory per invocation, saves dependency
and native-load evidence, fails on unexpected native libraries, and uses two
distinct Java processes. The underlying commands used for this report are
the corresponding seed and verify calls; the convenience wrapper was written
afterward and syntax checked, not separately run. The H2 run is expected to
fail with the pinned pair.

Existing raw evidence:
- /tmp/switchfield-datahike.HyJMrB (file and native-free reopen)
- /tmp/switchfield-datahike-h2.hBy1lR (JDBC failure)
- /tmp/switchfield-datahike-tree (resolved tree before adding H2)

These are disposable scratch locations. Regenerate them using the probe.

## Initial verdict (superseded by subsequent results)

File Datalog persistence is promising. Gate 0 is **not passed**: the pinned
JDBC pair is incompatible, and required runner, crash/concurrency, real
PostgreSQL, migration, Windows and packaging validations remain.
Do not promote the migration or remove Datalevin on this evidence alone.

## Matched release experiment (2026-12-31)

The user subsequently cached Datahike 0.8.1804. The resolved graph uses
Konserve 0.9.378 for both Datahike and Konserve JDBC 0.2.101. One correction to
the initial diagnosis: the low-level protocol method already existed in
0.9.378, but its `connect-default-store` unconditionally calls
`-create-store`; 0.9.418 now calls the missing `-store-exists?` method.
The older matched release avoids the incompatible invocation, not a SQL
dialect issue. This does not establish that the older store has the newer
strict create/connect semantics; explicitly test absence and concurrent
initialization at the application boundary.

Both file and H2 2.3.232 JDBC smoke tests passed in separate seed and reopen
JVMs with the same test assertions as above. Each returned exit 0:
run ID 20, interval ID 21, nested EDN and Datalog query/pull verified,
invalid transaction rejected without altering the stage count or cursor.
Native logs recorded only JDK/system libraries (H2 additionally used the
JDK's management libraries).

The older graph includes `org.lz4/lz4-java 1.8.0`, affected by published
security advisories CVE-2025-12183 and CVE-2025-66566:
- https://github.com/advisories/GHSA-vqf4-7m7x-wgfc
- https://github.com/advisories/GHSA-cmp6-m4wj-q63q

Exclude that coordinate from both Datahike and Konserve JDBC dependency
paths and explicitly select `at.yawk.lz4/lz4-java 1.15.0`, already present
in the newer candidate. The resolved graph confirmed the old coordinate was
excluded. This addresses those known LZ4 issues, not a full dependency security
audit of the older graph.

The actual wrapper run succeeded:

    python3 run.py --candidate matched-patched --backend h2 --without-lz4-natives

    Seed committed, run and interval IDs: 20 21
    Reopen, query, pull, EDN, interval and stage atomic rollback verified.
    Both JVMs passed native-load audit.

This run used a new H2 database, two independent processes, an empty native
library path and a scratch JAR retaining the pure Java LZ4 implementations
without the nine native binaries. It proves the matched JDBC stack with
the LZ4 fix does not need application native code for the tested workload.

Evidence:
- /tmp/switchfield-datahike-1804-file.oAZYSu
- /tmp/switchfield-datahike-1804-h2.0osqdU
- /tmp/switchfield-datahike-fc0slnbm (patched H2 wrapper, dependency tree,
  native resource inventory, seed and reopen logs)
- /tmp/switchfield-datahike-1804.tree and /tmp/switchfield-datahike-1804-fixed.tree

## Next: real PostgreSQL smoke

A PostgreSQL mode is now provided in the probe, but has not been run. Use a
**disposable database** and account permitted to create tables. The probe
derives a unique table and store UUID from its scratch directory; it never
drops the database or any pre-existing table. A successful run leaves its
probe table in the disposable database; dispose of the database separately.
The script uses environment-based settings rather than credential command
arguments; retain the scratch logs privately.

From this directory, set:

    export SWITCHFIELD_PROBE_PG_DISPOSABLE=yes
    export SWITCHFIELD_PROBE_PG_HOST=127.0.0.1
    export SWITCHFIELD_PROBE_PG_PORT=5432
    export SWITCHFIELD_PROBE_PG_DATABASE=switchfield_probe
    export SWITCHFIELD_PROBE_PG_USER=switchfield_probe
    # Supply SWITCHFIELD_PROBE_PG_PASSWORD securely in the environment.
    # Default SSL mode is verify-full. For disposable loopback-only testing:
    export SWITCHFIELD_PROBE_PG_SSLMODE=disable
    python3 run.py --candidate matched-patched --backend postgresql --without-lz4-natives

The PostgreSQL mode has passed Clojure reader and Python syntax checks, not
an actual server test. H2 is not proof of PostgreSQL behavior.

## Intermediate verdict (superseded by PostgreSQL result)

The JDBC feasibility blocker has been resolved for H2 with a matched release.
Datahike 0.8.1804 + Konserve 0.9.378 + JDBC 0.2.101 with the explicit patched
LZ4 replacement is the preferred executable candidate to investigate next.
H2 is a viable candidate for embedded portable storage alongside the file
backend, especially if Windows file-store directory syncing prevents use.
Gate 0 is still open for real PostgreSQL, crash/concurrency, current runner
contract tests, full dependency/security/license audit and packaging. No
production dependencies or implementation changed.

## PostgreSQL connectivity update

The supplied LAN database endpoint was checked from the sandbox with
`getent hosts`, `pg_isready` and Python `socket.getaddrinfo`.
Name resolution failed (gaierror EAI_NONAME / Name or service not known);
the server was not contacted and no data was written. Credentials were not
used or recorded. Run the prepared PostgreSQL probe from the user's LAN
outside the sandbox, ideally with `verify-full` and a trusted server CA.
For an explicitly scoped disposable LAN test `sslmode=require` enforces
encryption but does not verify server identity.

## Real PostgreSQL smoke: PASS (2026-12-31, workstation)

The user ran the prepared matched-patched probe outside the sandbox against
a designated PostgreSQL database on the LAN with `sslmode=require`. The
reported output was independently verified against the actual scratch
artifacts accessible from the workspace:

    Seed committed, run and interval IDs: 20 21
    Reopen, query, pull, EDN, interval and stage atomic rollback verified.
    Both JVMs passed native-load audit.

Evidence: `/tmp/switchfield-datahike-a17zmqbv` (dependency-tree.txt,
native-resources.txt, seed/verify logs and native-load logs).
The resolved dependency tree confirms Datahike 0.8.1804, Konserve 0.9.378,
Konserve JDBC 0.2.101, excluded org.lz4/lz4-java 1.8.0 and explicit
at.yawk.lz4/lz4-java 1.15.0. The probe excluded the optional LZ4 native
resources from a scratch copy and used separate JVMs with an empty native
library search path. Native logs show only JDK libraries (including
management, network and extnet) and libjsvml.so, under Temurin 21.0.11.

This establishes the actual PostgreSQL JDBC dialect, creation of an isolated
store, durable successful transactions across JVM exit and reopen, Datalog,
pull, the synthetic nested EDN value, stable IDs, and failed typed transaction
rollback. Datahike accepted the global fencing configuration in this
scenario; contention and stale-writer behavior remain untested. TLS
`require` enforces encryption; it does not establish server identity.
Production must validate `verify-full` against a trusted certificate.
The probe did not remove the isolated table it created.

### Revised feasibility decision

All three candidate storage modes have now passed the basic executable smoke.
The previous JDBC initialization blocker is resolved for both H2 and actual
PostgreSQL with the matched-patched dependency set (the latest pair is still
incompatible). Proceed to implementation planning and backend contract tests
with this set as the implementation baseline. **Feasibility: PASS.**
Actual runner contracts and records, multi-writer/concurrency and failure
injection, power-loss/crash recovery, migration, Windows portability,
packaged artifact and dependency/security/license audit are implementation
and release acceptance work, not a further technology-choice gate.
No credentials are recorded here and no production code or dependencies
have changed.
