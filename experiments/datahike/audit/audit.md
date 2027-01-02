# Dependency, license, vulnerability, Java 21 and native-resource audit

Task 1.5 of portable-persistence. Satisfies R1.1 and R9.4 (audit part).

Date: run on OpenJDK 21.0.11. Basis: `deps.edn` in this directory, which is the root `deps.edn`
minus Datalevin, JavaFX and the UI/build aliases, with the R10 pins and `org.lz4/lz4-java` excluded on the
Datahike, Konserve and Konserve JDBC paths. It also carries RoaringBitmap 1.6.29, now pinned explicitly in the root `deps.edn` as well (without
the pin Datahike resolves 1.6.20). Updated at the phase 1 checkpoint: pgjdbc 42.7.4 -> 42.7.15 after the
feasibility pass in section 6; `tree.txt` and `cp.txt` regenerated (only pgjdbc and checker-qual 3.42.0 -> 3.55.1 changed).

Artifacts here: `tree.txt` (`clojure -Stree`), `cp.txt` (86 resolved jars from `-Spath`),
`native.txt` (native binary scan), `smoke.clj` (Java 21 load check).
Reproduce: `rtk clojure -Stree`, `rtk clojure -Spath | tr ':' '\n'`, scan each jar with `unzip -Z1`.

## 1. Native resources

Scan: every resolved jar, entries ending in `.so`, `.dll`, `.dylib`, `.jnilib`, `.exe` or `lib*.so*`.

| Jar | Native entries |
|---|---|
| `at.yawk.lz4/lz4-java 1.15.0` | `net/jpountz/util/{darwin/aarch64,darwin/x86_64}/liblz4-java.dylib`, `linux/{aarch64,amd64,i386,ppc64le,riscv64,s390x}/liblz4-java.so`, `windows/amd64/liblz4-java.dll` (9 files) |
| All other 85 jars (Datahike 0.8.1804, Konserve 0.9.378, konserve-jdbc 0.2.101, H2 2.3.232, PostgreSQL 42.7.15, c3p0, next.jdbc, logback, jackson, fressian, transit, RoaringBitmap, ...) | none |

So LZ4 is the only dependency in the portable basis with native resources, and R1.1's packaging step
must strip `net/jpountz/util/*/*/*` from the uberjar. Only one tree-resolved jar needs this, but the
build-time scan (`design.md`) must still check the whole JAR, not just this path.

Related observations:

- `org.replikativ/boring 0.1.28` (transitive via Datahike) has no native code but ships Java 22
  bytecode (class major 66) for `org/replikativ/boring/ffm/*` in the main tree, plus sources in a
  `java22/` directory. Those classes are not loaded on the Datahike H2 path under Java 21 (smoke test below),
  and are only a risk if code calls the FFM-backed `boring` mmap path. The Java 21 minimum applies; do not
  enable `boring` mmap features.
- H2 and PostgreSQL JDBC are pure Java. The PostgreSQL driver's optional native bits (GSS/SSPI, junixsocket)
  are not on the classpath.
- `closure-compiler` (class major 65 = Java 21) arrives via ClojureScript through Konserve's
  dependency tree. It is a build-time/CLJS dependency and is not loaded at runtime; it is a candidate to exclude
  from the uberjar to reduce size. Not done here.

### LZ4 JNI resources proven unnecessary (R9.4)

`smoke.clj` creates an H2-backed Datahike store, transacts a schema and data, queries, and deletes it:

| Classpath | Result | `LZ4Factory/fastestInstance` |
|---|---|---|
| lz4-java 1.15.0 as published | works | `LZ4Factory:JNI` (native library extracted and loaded) |
| lz4-java 1.15.0 with `net/jpountz/util/*/*/*` removed (0 native entries) | works, same query result `#{[x]}` | `LZ4Factory:JavaSafe` |

LZ4 falls back to the pure-Java implementation without errors. This proves the resources are
unnecessary on this path (H2, Java 21, Linux). Repeat against the final release JAR per R9.4, and for
the PostgreSQL path when a database is available.

## 2. Vulnerabilities

Sources: web advisories checked on the audit date (links below). This is not a scanner run, so no
OWASP dependency-check or OSV scan has been executed. Re-run one against the final JAR.

| Dependency | Version | Finding |
|---|---|---|
| org.lz4/lz4-java | 1.8.0 (excluded) | CVE-2025-12183 and CVE-2025-66566. Excluded on all paths; confirmed absent from `tree.txt`. |
| at.yawk.lz4/lz4-java | 1.15.0 | Fork with the fixes for those CVEs ([advisory](https://github.com/advisories/GHSA-cmp6-m4wj-q63q): affects 1.10.0 and earlier). 1.15.0 is after the fix. No known issues found. |
| org.postgresql/postgresql | 42.7.15 (was 42.7.4) | 42.7.4 was affected by **CVE-2025-49146** (42.7.4 to 42.7.6, fixed in 42.7.7; [pgjdbc release](https://github.com/pgjdbc/pgjdbc/releases/tag/REL42.7.7)) and by later advisories listed on the [pgjdbc security page](https://jdbc.postgresql.org/security/): CVE-2026-54291 channel-binding downgrade (fixed 42.7.12), CVE-2026-107315 padding with earlier traffic (42.7.4 to 42.7.13, fixed 42.7.14), CVE-2026-107313 GSS buffer leak (fixed 42.7.6). 42.7.15 is the current release and, per the [pgjdbc site](https://jdbc.postgresql.org/), fixes a further set (CVE-2026-134841 to -134848), including TLS settings that were not enforced: an `ssl` value other than `true`/`false`/empty without `sslmode` is now refused. Upgraded after the section 6 feasibility pass. Keep `sslmode` explicit and `ssl=true` (R4.3). |
| com.h2database/h2 | 2.3.232 | No direct vulnerabilities in [Snyk](https://security.snyk.io/package/maven/com.h2database:h2/2.3.232). Historic console/JNDI issues (for example CVE-2021-42392, CVE-2022-23221) are fixed before 2.1.210 and concern the H2 Console, which Switchfield does not start. Some 2026 advisories (WS-2026-0186/0187: SQL injection, deserialization) were reported in an IBM bulletin; version applicability was not confirmed. Do not enable the H2 Console, TCP server with remote access, or `INIT=RUNSCRIPT` from user-supplied URLs. |
| jackson-core/databind 2.21.2, logback 1.5.32, slf4j 2.0.17, Clojure 1.12.6, RoaringBitmap 1.6.29 | current | No findings known. Not independently scanned. |
| c3p0 0.9.5.5 / mchange-commons-java 0.2.19 | | Old library (Java 6 bytecode level), pulled by konserve-jdbc. Historic XXE/deserialization issues were in earlier releases; none found for 0.9.5.5. Confirm with a scanner. |
| javassist 3.18.1-GA, msgpack 0.6.12, json-simple 1.1.1, jaxb-api 2.3.0, hamcrest/junit 4.13.2 | | Old transitive jars via transit-java and Datahike. javassist/msgpack/json-simple are from Konserve's Transit codec path. Re-check with a scanner. junit and hamcrest come in via Datahike and are only test-time; candidates to exclude. |

Fressian and Transit deserialize with the Konserve incognito tag tables; the design's strict EDN codec (task 2.1)
keeps untrusted tag readers off the application path.

## 3. Java 21 compatibility

- Maximum class-file major version across all 86 jars: 66 (Java 22) only in `boring` `ffm/*`, which is not loaded
  (see above). All other jars are at or below 65 (Java 21). All Clojure source-only jars have no class files.
- `smoke.clj` runs Datahike 0.8.1804, Konserve 0.9.378, konserve-jdbc 0.2.101 and H2 2.3.232 on OpenJDK 21.0.11 with
  no `--add-opens` flags. Create, connect, transact, query, release and delete all succeed.
  Observed noise: DEBUG logging from c3p0 and `Table "T" not found` stack traces logged at DEBUG during Konserve's
  existence check on a fresh H2 database. This is expected and not an error, but it relates to the R3.5
  caution that Konserve's existence check treats errors as absence.
- PostgreSQL path: run at the phase 1 checkpoint through the CAS and freshness spikes (section 6). The 42.7.15 jar is
  multi-release with class major 52 (486 classes) and 55 (2 under `META-INF/versions`), no native entries.

## 4. Licenses

All licenses in the portable basis are permissive or weak copyleft. None are GPL/AGPL. No license
blocks distribution of a combined JAR provided notices are included.

| License | Dependencies |
|---|---|
| EPL 1.0 / 2.0 | Clojure and contrib libs, Datahike, Konserve, konserve-jdbc and the replikativ libs (listed as "Eclipse"), next.jdbc, environ, malli, jsonista, medley, fipp, edamame, dynaload, camel-snake-kebab, tools.reader, yogthos/config, spec-tools |
| Apache 2.0 | at.yawk lz4-java, RoaringBitmap, jackson, transit-clj/java, msgpack, json-simple, replikativ/logging, replikativ/boring |
| MIT | toml-clj, rewrite-clj, checker-qual, babashka http-client, slf4j, cljs-cache |
| BSD | PostgreSQL JDBC (BSD-2-Clause), ASM 9.2 (BSD-3-Clause) |
| MPL 2.0 / EPL 1.0 (dual) | H2 2.3.232 (choose one; MPL 2.0 file-level copyleft only for H2's own files) |
| LGPL 2.1 / EPL 1.0 (dual) | c3p0, mchange-commons-java (choose EPL 1.0) |
| MPL 1.1 / LGPL 2.1 / Apache 2.0 (triple) | javassist 3.18.1-GA (choose Apache 2.0) |
| Public domain | clj-cbor, arrangement |
| Logback | EPL 1.0 / LGPL 2.1 dual (POM reports it on the parent) |

Items flagged for attention: the dual-licensed LGPL/MPL libraries (H2, c3p0, javassist). The EPL/Apache option
should be selected and recorded in the release's third-party notices.
Entries with "(none in pom)" in the scan (logback, slf4j, Clojure contrib, jackson-jsr310, jaxb-api, hamcrest,
closure-compiler) take their license from a parent POM or the project site; spot check them with a license plugin when the
release notices file is generated.

## 5. Follow-ups for later tasks

1. Strip `net/jpountz/util/*/*/*` in the uberjar build and fail on any `.so/.dll/.dylib/.jnilib` (R1.1; design "Packaging").
2. Re-run the native scan, the stripped-LZ4 smoke test and a vulnerability scanner against the final release JAR (R9.4).
3. Done: pgjdbc upgraded to 42.7.15 (section 6). Build the PostgreSQL TLS settings into `:jdbcUrl` (finding in section 6).
4. Consider excluding build-only transitives (`clojurescript`, `closure-compiler`, `junit`, `hamcrest`) from the uberjar.
5. Done: RoaringBitmap 1.6.29 pinned in the root `deps.edn`.

## 6. pgjdbc 42.7.15 feasibility pass and PostgreSQL spikes (phase 1 checkpoint)

Server: a disposable PostgreSQL database on the LAN whose `pg_hba.conf` rejects unencrypted connections
(`no pg_hba.conf entry ... no encryption`). Credentials were supplied only through `SWITCHFIELD_TEST_PG_*` environment
variables at run time; none are in any file or process argument. Each run used a fresh `sf_cas_<uuid>` or
`sf_fresh_<uuid>` table, deleted afterwards; no spike tables remain.

| Check | pgjdbc 42.7.4 | pgjdbc 42.7.15 |
|---|---|---|
| `cas/` spike, `postgresql` (7 checks) | VERIFIED | VERIFIED |
| `freshness/` spike, `postgresql` (held, reconnect) | both fresh | both fresh |
| `audit/smoke.clj` (H2, Java 21.0.11, no `--add-opens`) | pass | pass, query `#{[x]}` |
| H2 variants of both spikes | VERIFIED / both fresh | VERIFIED / both fresh |
| Native entries in the pgjdbc jar | 0 | 0 |
| License | BSD-2-Clause | BSD-2-Clause (`Bundle-License`); checker-qual 3.55.1 is MIT |

TLS: both spikes put `ssl=true&sslmode=require` (override `SWITCHFIELD_TEST_PG_SSLMODE`) in `:jdbcUrl`. With
`sslmode=disable` and `sslmode=bogus` in that URL the connection fails, so the URL settings reach the driver.

Finding: konserve-jdbc 0.2.101 does not pass `:ssl` or `:sslmode` given as store-spec keys to the driver. With those
keys the c3p0 `jdbcUrl` was `jdbc:postgresql://host:5432/datahike` with no parameters, and `:sslmode "bogus"` still
connected. TLS then came only from the driver default `prefer`. The earlier probe's `:sslmode` key (default
`verify-full`) was therefore never applied. `design.md` (Risks) records the consequence for tasks 3.6 and 3.8.

Spike fixes made at the same time: the freshness spike no longer passes the password to its child JVMs on the command
line (children read it from the inherited environment; checked with `pgrep -af` during a run), and the CAS spike
returns an exit code from a `try`/`finally` that always releases the connection and deletes the store, then exits.
The old code called `System/exit` inside `try`, which skipped `finally` and left one table per run.
