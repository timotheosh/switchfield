#!/usr/bin/env python3
"""Render results*.json from bench.py into results.md (tables only, no analysis).
   python3 experiments/bench/report.py > experiments/bench/results-tables.md"""
import json, sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
runs, stalls = {}, []
for f in sorted(HERE.glob("results*.json")):
    d = json.loads(f.read_text())
    for r in d["results"]:
        runs[(r["backend"], r["n"])] = r  # later files win
    if d["status"] != "complete":
        stalls.append((f.name, d["status"], d.get("stalled-progress", [])))

s = lambda x: f"{x['p50']:.0f} / {x['p95']:.0f}"
d = lambda x: f"{x['first-decile-mean']:.0f} → {x['last-decile-mean']:.0f}"
print("| backend | n | open-interval p50/p95 ms | complete-interval p50/p95 ms | record-stage p50/p95 ms | "
      "write mean first→last decile ms (open) | pending-findings read p50 ms | full-run read p50 ms | "
      "restart first read ms | storage MB | heap after GC MB (populate/restart) | peak heap MB |")
print("|" + "---|" * 12)
for (b, n), r in sorted(runs.items(), key=lambda kv: (kv[0][1], kv[0][0])):
    p, q = r["populate"], r["restart"]
    print(f"| {b} | {n} | {s(p['open-interval-ms'])} | {s(p['complete-interval-ms'])} | {s(p['record-stage-ms'])} | "
          f"{d(p['open-interval-ms'])} | {p['read-pending-findings-ms']['p50']:.0f} | {p['read-full-run-ms']['p50']:.0f} | "
          f"{q['restart-first-read-ms']:.0f} | {p['storage-bytes']/1e6:.1f} | "
          f"{p['heap-used-after-gc-mb']:.0f} / {q['heap-used-after-gc-mb']:.0f} | {p['heap-peak-mb']:.0f} |")
for name, status, prog in stalls:
    print(f"\n**{name}**: {status}\n")
    if prog:
        print("| intervals done | mean open ms (last window) | mean complete ms (last window) | storage MB |\n|---|---|---|---|")
        for x in prog:
            print(f"| {x['i']} | {x['window-mean-open-ms']:.0f} | {x['window-mean-complete-ms']:.0f} | {x['storage-bytes']/1e6:.0f} |")
