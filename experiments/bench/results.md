# State benchmark results (task 5.1, R9.1, R9.2)

Script: `bench.py` (orchestrator), `child.clj` (one measurement per JVM), `report.py` (tables from `results*.json`). Not part of the shipped runtime.
Reproduce: `python3 experiments/bench/bench.py` (datalevin, mvstore, datahike-h2 at 100/1000/10000), then `python3 experiments/bench/report.py`.
PostgreSQL: `--backends datahike-postgresql` with `SWITCHFIELD_TEST_PG_{HOST,DATABASE,USER,PASSWORD}` (PORT, SSLMODE optional). **Not run**: measurement deferred.

Method. Each measurement is its own child JVM (`-Xmx1g`, `-XX:MaxDirectMemorySize=256m`), run sequentially with a timeout, in a temp dir that is removed afterwards. A timeout stops the sweep. Per size and backend there are two children: `populate` (one run, N intervals, alternating step 0 `:ok` and step 1 `:redirect` with a ~1.6 KB result payload and one finding each, a stage every 10 intervals, a `pending-findings` read every N/100 intervals) and a fresh `restart` JVM that calls `unfinished-run` first thing. Every call goes through `selfdidactic.state` as the runner does, so each call opens and releases its connection (per-call open, the decided design). "Write" is `open-interval!`, `complete-interval!` and `record-stage!`. "Read" is `pending-findings` (small) and `unfinished-run` (whole run including all intervals, O(N) by nature). Restart latency is the first `unfinished-run` in the new JVM. Heap is used heap after a forced GC, and peak heap over the populate JVM. Machine: Linux, Temurin 21, ZFS, 1 host, no other benchmark running. Single sample per cell, so small differences are noise.

Raw data: `results.json` (main sweep, stopped at mvstore 10,000), `results-mvstore-10000.json` (timeout with partial progress), `results-h2-10000.json` (datahike-h2 10,000, completed with a 4800 s timeout).

## Results

| backend | n | open-interval p50/p95 ms | complete-interval p50/p95 ms | record-stage p50/p95 ms | write mean first→last decile ms (open) | pending-findings read p50 ms | full-run read p50 ms | restart first read ms | storage MB | heap after GC MB (populate/restart) | peak heap MB |
|---|---|---|---|---|---|---|---|---|---|---|---|
| datahike-h2 | 100 | 82 / 169 | 82 / 210 | 107 / 246 | 81 → 138 | 57 | 167 | 1350 | 25.9 | 112 / 109 | 582 |
| datalevin | 100 | 11 / 20 | 11 / 38 | 11 / 19 | 37 → 10 | 6 | 39 | 240 | 0.5 | 107 / 105 | 568 |
| mvstore | 100 | 6 / 19 | 6 / 16 | 6 / 10 | 10 → 9 | 3 | 48 | 249 | 10.0 | 106 / 106 | 596 |
| datahike-h2 | 1000 | 97 / 191 | 104 / 194 | 87 / 151 | 74 → 108 | 62 | 162 | 1468 | 715.2 | 118 / 110 | 566 |
| datalevin | 1000 | 7 / 15 | 7 / 16 | 7 / 13 | 13 → 7 | 4 | 97 | 516 | 3.2 | 107 / 105 | 677 |
| mvstore | 1000 | 12 / 42 | 16 / 52 | 13 / 46 | 9 → 24 | 8 | 1460 | 2001 | 887.5 | 109 / 105 | 649 |
| datahike-h2 | 10000 | 149 / 227 | 155 / 234 | 145 / 219 | 110 → 188 | 119 | 1163 | 2986 | 10178.4 | 157 / 120 | 663 |
| datalevin | 10000 | 6 / 14 | 7 / 14 | 7 / 13 | 9 → 7 | 3 | 317 | 1021 | 28.3 | 121 / 105 | 593 |

**results-mvstore-10000.json**: STOPPED: TIMEOUT after 1500s while running: java -Xmx1g -XX:MaxDirectMemorySize=256m -XX:+ExitOnOutOfMemoryError ... child.clj populate mvstore /tmp/sf-bench-mvstore-10000-sm7kozg8 10000

| intervals done | mean open ms (last window) | mean complete ms (last window) | storage MB |
|---|---|---|---|
| 500 | 27 | 30 | 225 |
| 1000 | 46 | 54 | 615 |
| 1500 | 66 | 73 | 1175 |
| 2000 | 92 | 96 | 1204 |
| 2500 | 74 | 82 | 2237 |
| 3000 | 87 | 97 | 2244 |
| 3500 | 97 | 107 | 3138 |
| 4000 | 93 | 108 | 4072 |
| 4500 | 94 | 115 | 5104 |
| 5000 | 110 | 130 | 5116 |
| 5500 | 124 | 146 | 5116 |
| 6000 | 130 | 162 | 5494 |
| 6500 | 140 | 171 | 5558 |

**results.json**: STOPPED: TIMEOUT after 3000s while running: java -Xmx1g -XX:MaxDirectMemorySize=256m -XX:+ExitOnOutOfMemoryError ... child.clj populate mvstore /tmp/sf-bench-mvstore-10000-2rozp23s 10000


(Datalevin and MVStore rows: the legacy `selfdidactic.state` backends. "datahike-h2" is embedded H2.)

## Findings

1. **No whole-history serialization per write on Datahike H2, but write latency still grows.** Write p50 for `open-interval!` is 82 ms at 100 intervals and 149 ms at 10,000 (100x the history, 1.8x the latency). Window means rise gradually (85 ms at 1,000, 140 ms at 5,000, 188 ms for the last decile at 10,000). Latency that scaled with history would be ~100x. The growth is consistent with a deeper index plus the larger file, not with re-serializing the history. Not proven at the code level.
2. **Datahike H2 writes are 7 to 25 times slower than Datalevin** (p50 6 to 11 ms at every size) and 14 times slower than MVStore at 100 intervals (6 ms). The cost is the per-call connection open plus a commit through the writer. This is a regression against the legacy default. Restart first read is 1.4 s at 100 and 3.0 s at 10,000, against 0.24 s and 1.0 s for Datalevin.
3. **Datahike H2 storage grows about 1 MB per interval, 10.2 GB at 10,000 intervals** (Datalevin 28 MB, and 0.5 MB at 100). Growth is near linear in writes (about 0.5 MB per write). Cause, verified in task 5.2 (see "Storage growth investigation"): superseded Konserve index nodes that nothing collected. With the automatic gc policy the file stays under 65 MB over 8,000 intervals.
4. **Legacy MVStore fails the 10,000 size**: two runs (3000 s and 1500 s timeouts) did not finish populating. At 1,000 intervals it already used 888 MB and a full read took 1.5 s (Datalevin 97 ms). Write latency rose from 27 ms to 140 ms over 6,500 intervals and storage reached 5.5 GB. The legacy adapter is the worst backend here, so the comparison baseline at 10,000 is Datalevin.
5. **Heap is not a differentiator.** Used heap after GC is 105 to 157 MB for all backends at all sizes (Datahike H2 at 10,000: 157 MB populate, 120 MB restart). Peak heap is 570 to 680 MB under a 1 GB cap, with no OOM.
6. **Full-run read** (`unfinished-run`, the resume read) at 10,000 intervals: Datahike H2 1.2 s, Datalevin 0.3 s. It is O(N) on every backend.

## Storage growth investigation (task 5.2)

Script: `growth.py` (driver) and `growth.clj` (one scenario per child JVM, `-Xmx1g`, sequential, timeout, free-disk check, 6 GB dir cap, temp dir removed). Each scenario is a comma-separated op script, for example `w300,m,gc,m,compact,m,w300,m`: `wN` writes N intervals through `selfdidactic.state` (same workload as `child.clj`), `pN` writes N intervals and calls the adapter's `state/maintain!` after every 10 (as the runner does at stage boundaries), `m` measures the Konserve table over JDBC (row count, summed `header`+`meta`+`val` bytes) and the file size, `gc` runs `datahike.api/gc-storage` (remove-before now, `:min-age-ms 0`), `compact` runs H2 `SHUTDOWN COMPACT` (PostgreSQL `VACUUM FULL`), `fp` fingerprints the resumable state, `gcstart` starts a gc and lets `--kill-after GCSTART --kill-delay S` SIGKILL the JVM mid-collection, `--then` resumes in a new JVM. Raw data: `growth-results.jsonl` (one line per scenario). Datahike's default branching factor (512) unless `GROWTH_BF` is noted.

### What grows

| scenario | writes (intervals) | Konserve rows | logical MB | H2 file MB |
|---|---|---|---|---|
| no gc | 100 / 200 / 300 | 919 / 2,440 / 4,107 | 19.8 / 66.2 / 129.7 | 25.9 / 82.2 / 157.6 |
| no gc | 1,000 | 17,181 | 571 | 718 |
| after `gc-storage` (300 intervals) | 300 | 18 | 0.59 | 1.29 |
| then `SHUTDOWN COMPACT` | 300 | 18 | 0.59 | 0.09 |
| `SHUTDOWN COMPACT` alone, no gc (300 / 600) | 300 / 600 | 4,107 / 9,605 (unchanged) | 129.7 / 323.4 (unchanged) | 141.8 → 16.9 / 359.2 → 42.1 |

1. **The growth is logical: superseded Konserve index nodes.** Logical bytes in the table are 80 to 92% of the file size, and grow about 0.65 MB per interval (each interval is 2 to 2.2 publishes). Every publish rewrites the touched B-tree path, whose nodes at branching factor 512 are large (average row 21 to 34 KB, rows over 100 KB appear from 200 intervals on), and nothing deletes the old ones. H2's free space is only the remaining 8 to 24%.
2. **`gc-storage` removes them.** On 300 intervals it deleted 4,089 of 4,107 rows (99.6%) and the logical data fell from 130 MB to 0.6 MB, in 2.3 s. The live state is about 1 to 2 MB at 1,000 intervals.
3. **H2 compaction alone does not help durably.** `SHUTDOWN COMPACT` without gc shrank the file by packing the live chunks (142 → 17 MB), but the rows were all still there, and the next 300 intervals brought the file to 359 MB (1.14 MB per interval, faster than before because the compacted file had no free space to reuse). After gc there is nothing left to compact (1.3 → 0.09 MB), so compaction is not needed.
4. **Reclaimed space is reused.** Four cycles of 200 intervals then gc, in one file, never compacted: the file peaked at 82, 144, 151, 144 MB and stayed there, because H2 reuses the chunks freed by the deletes. With the automatic policy (below) the file oscillates instead of growing.

### Datahike `gc-storage` semantics (0.8.1804, read from `datahike/gc.cljc` and the API spec)

- Marks everything reachable from every branch head in `:branches` (and durable gc roots), then deletes unreachable Konserve keys. Branch heads are always kept. `remove-before` (a `Date`) says how much commit history stays reachable: snapshots older than it are dropped. The default, `Date 0`, keeps every commit and therefore collects almost nothing here; Switchfield passes "now".
- What is lost: older Datahike commit snapshots (as-of and commit-graph history). Not lost: anything in the current database value, which includes every run, interval, stage, cursor, feedback and the epoch. The store uses `:keep-history? false`, so there is no temporal index either way. The requirements' "history" (R5.4 "restore shall preserve history", R6.8 "inspect committed history", R7) is Switchfield's own run and interval records, which are current datoms, so no requirement needs Datahike snapshots.
- Safety: the sweep deletes an unreachable object only if it was written before the store's in-process safe point, so commits in flight in the same JVM are protected. Commits in flight in another process are invisible, which is what `:min-age-ms` is for (default 15 minutes under a shared writer). Under Switchfield only the run-lock owner writes, the embedded H2 file admits one process at a time, and gc runs in the writer's JVM under the same monitor as every other state call, so `:min-age-ms 0` is safe on H2. PostgreSQL uses 60 s as a margin.
- It returns a promise of the deleted key set, so the call must be awaited (the first attempt measured a no-op because the promise was not dereferenced).

### Other knobs tried

- `:keep-history? false` is already the configuration. It is not the cause and cannot be cut further.
- H2 `RETENTION_TIME=0` and `MAX_COMPACT_TIME`: no difference in growth (317 to 319 KB per interval either way at branching factor 64).
- **Branching factor 64 (`:index-config`)**: cuts uncollected growth to 0.23 to 0.36 MB per interval (smaller rewritten nodes), but **rejected**: twice, at the same point (between 7,200 and 7,250 intervals with gc every 100 intervals), the store silently lost committed intervals (10,000 written, 4,499 readable; a second run, 7,250 written, 2,348 readable), and without gc two runs failed with `:state-busy` (c3p0 checkout timeout) after about 550 intervals. The same policy at the default factor 512 lost nothing over 8,000 intervals, checked every 50. Root cause not established; it is a non-default Datahike setting, so the adapter keeps the default. The branching factor is also fixed at creation (a store created at 512 refuses to open with 64), which would have needed care for existing stores.

### Automatic policy (implemented, `state/maintain!`)

Measured with `p` at the default branching factor, gc every 200 publishes (about every 100 intervals) and after every run:

| scenario | intervals | file max MB | file at end MB | rows at end | mean write ms per interval | intervals lost |
|---|---|---|---|---|---|---|
| policy, checked every 50 intervals | 8,000 | 65.1 | 18.2 | 379 | 166 | 0 |
| policy, then kill -9 and resume | 1,000 + 50 + 20 | 40.2 | 17.8 | 436 | 151 | 0 |
| no gc (main sweep, `results-h2-10000.json`) | 10,000 | 10,178 | 10,178 | n/a | not comparable (open-interval p50 149) | 0 |

Collection cost: 0.4 to 2.3 s each (80 collections over 8,000 intervals, about 9% of write time). The file stays under about 65 MB between collections; the floor creeps up with the live data (18 MB at 8,000 intervals).

### Durability and resume after gc

- Fingerprints (unfinished-run status, interval and stage counts, cursor, pending findings, epoch held, hash of the whole run) are identical before and after gc and after compaction, in every scenario.
- `kill -9` during a collection (`killgc-0.5`: killed mid-sweep): a new JVM reads the same 150 intervals and 15 stages with the same hash, re-acquires the epoch, writes 20 more, and the next gc finishes the job (1,973 → 13 rows). `killgc-1.5` and `final-default-kill-resume` (killed right after gc) behave the same.
- A store created before this change opens and collects normally (nothing changed in the store config).

### PostgreSQL (not run here)

`growth.py` runs the same scenarios against `datahike-postgresql`, measuring `octet_length` sums and `pg_total_relation_size`, with `VACUUM FULL` as `compact`, and drops the scope table afterwards. With the `SWITCHFIELD_TEST_PG_*` variables already exported in your shell (the password only from the environment):

```
python3 experiments/bench/growth.py --backend datahike-postgresql --ops w250,m,w250,m,gc,m,compact,m,w250,m,p1000,m,fp --label pg-growth --timeout 3000
python3 experiments/bench/bench.py --backends datahike-postgresql --sizes 100 1000 --out experiments/bench/results-pg.json
```

## Limitations
- One sample per cell. No warm-up separation, though each phase is a fresh JVM by design.
- Windows durability is not measured (P02 needs a Windows run).
- PostgreSQL not measured.
- The 1,000 and 10,000 mvstore cells are incomplete (timeout), so restart, heap and storage at 10,000 are missing for that backend.
