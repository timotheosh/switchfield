#!/usr/bin/env python3
"""Durability soak (task 5.2). Not part of the shipped runtime.
One store, a sequence of child JVMs (growth.clj, -Xmx1g, one at a time, timeout, temp dir
removed). Realistic feedback (GROWTH_FEEDBACK=1: 0 to 18 findings pending, attached and
acknowledged through open-interval!/complete-interval!), the adapter's automatic
maintain! policy, and a full integrity check every 50 intervals (interval count, steps and
results of every interval, stages, cursor, pending findings and their sources, epoch).
Segments end with kill -9 during a write or during a policy collection; the next JVM resumes
(completes a left-open interval like the runner, records a missed stage), checks that no
acknowledged interval was lost, and continues.
  python3 experiments/bench/soak.py --total 10000 --label soak-default
  GROWTH_BF=64 python3 experiments/bench/soak.py --total 3000 --label soak-bf64
"""
import argparse, json, os, random, shutil, sys, tempfile, time, subprocess
from pathlib import Path
from growth import jvm, parse, ROOT, HERE, dir_bytes

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--total", type=int, default=10000)
    ap.add_argument("--segment", type=int, default=2000, help="intervals per JVM before its kill")
    ap.add_argument("--label", default="soak")
    ap.add_argument("--seed", type=int, default=5)
    ap.add_argument("--timeout", type=int, default=3000, help="per JVM, seconds")
    ap.add_argument("--out", default=str(HERE / "growth-results.jsonl"))
    a = ap.parse_args()
    if shutil.disk_usage(tempfile.gettempdir()).free < 20 * 2**30:
        sys.exit("refusing: under 20 GiB free")
    rnd = random.Random(a.seed)
    cp = subprocess.check_output(["clojure", *(["-Sdeps", os.environ["GROWTH_DEPS"]] if os.environ.get("GROWTH_DEPS") else []), "-Spath", "-A:test"], cwd=ROOT, text=True).strip()
    d = tempfile.mkdtemp(prefix="sf-soak-")
    base = {"GROWTH_FEEDBACK": "1", "GROWTH_CHECK": "1", "GROWTH_ACK": "1", "GROWTH_QUICK": "1"}
    rec = {"label": a.label, "backend": "datahike-h2", "kind": "soak", "total": a.total,
           "env": {k: os.environ[k] for k in ("GROWTH_BF", "GROWTH_GCEVERY", "GROWTH_DEPS") if k in os.environ}, "segments": []}
    t_start = time.time(); acked = 0; done = 0; n = 0; ok = True
    try:
        while done < a.total and ok:
            last = done + a.segment >= a.total
            env = dict(base)
            kill = None
            if not last:  # alternate: kill mid-write, then mid-collection
                if n % 2 == 0:
                    env["GROWTH_KILL_WRITE"] = str(done + a.segment - rnd.randint(0, 9))
                    kill = ("write", rnd.uniform(0.05, 0.3))
                else:
                    env["GROWTH_KILL_GC"] = str(max(1, a.segment // 110))  # a collection near the segment end
                    kill = ("gc", rnd.uniform(0.2, 1.2))
            if n: env["GROWTH_RESUME"] = "1"
            # p writes to stage boundaries: this many reach --total (a multiple of 10); a kill comes first otherwise
            todo = (a.total // 10 - done // 10) * 10 if last else a.segment + 50
            ops = f"p{todo},fp" + (",policy,verify" if last else "")
            t0 = time.time()
            lines, rc, err = jvm(cp, "growth.clj", ["datahike-h2", d, ops], a.timeout, "1g", env_extra=env,
                                 kill_after="KILLPOINT" if kill else None, kill_delay=kill[1] if kill else 0, watch_dir=d)
            ev = parse([l for l in lines if not l.startswith("ACK ")])
            acks = [json.loads(l[4:])["i"] for l in lines if l.startswith("ACK ")]
            rc_ev = [e for e in parse(lines) if e["tag"] == "RECONCILE"]
            seg = {"n": n, "ops": ops, "kill": kill, "rc": rc, "elapsed_s": round(time.time() - t0, 1),
                   "acked_before": acked, "first_ack": acks[0] if acks else None, "last_ack": acks[-1] if acks else None,
                   "events": [e for e in ev if e["tag"] in ("LOST", "FAIL", "FP", "VERIFY", "POLICY", "CONFIG", "KILLPOINT", "DONE")]
                             + [e for e in ev if e["tag"] == "WRITES"][-1:],
                   "measures": [{k: e[k] for k in ("writes", "rows", "physical-bytes")} for e in ev if e["tag"] == "MEASURE"],
                   "dir_bytes": dir_bytes(d)}
            # resumed count (from the reconcile line of this JVM) must cover every acknowledged interval
            seg["reconcile"] = next((json.loads(l.split(" ", 1)[1]) for l in lines if l.startswith("RECONCILE ")), None)
            if n and seg["reconcile"] and not (acked <= seg["reconcile"]["intervals"] <= acked + 1):
                seg["ack_violation"] = True; ok = False
            if any(e["tag"] in ("LOST", "FAIL") for e in ev) or (rc not in (0, -9)) or (kill is None and rc != 0):
                ok = False; seg["stderr"] = err
            if kill and rc != -9:
                seg["note"] = "kill point not reached"; ok = False; seg["stderr"] = err
            rec["segments"].append(seg)
            print(json.dumps({k: seg[k] for k in ("n", "kill", "rc", "elapsed_s", "acked_before", "first_ack", "last_ack", "reconcile")}), flush=True)
            for e in seg["events"]:
                if e["tag"] in ("LOST", "FAIL", "VERIFY", "FP", "KILLPOINT"): print("  ", json.dumps(e)[:2500], flush=True)
            if not ok and seg.get("stderr"): print("STDERR", seg["stderr"][-800:])
            acked = acks[-1] if acks else acked
            done = acked
            n += 1
        rec.update(ok=ok, elapsed_s=round(time.time() - t_start, 1), final_dir_bytes=dir_bytes(d))
    finally:
        if not rec.get("ok") and os.environ.get("SOAK_KEEP_FAILED"):  # forensics copy; removed by hand after analysis
            shutil.copytree(d, os.environ["SOAK_KEEP_FAILED"], dirs_exist_ok=True)
        shutil.rmtree(d, ignore_errors=True)
    with open(a.out, "a") as f:
        f.write(json.dumps(rec) + "\n")
    print("OK" if rec.get("ok") else "FAILED", rec.get("elapsed_s"), "s")
    return 0 if rec.get("ok") else 1

if __name__ == "__main__":
    sys.exit(main())
