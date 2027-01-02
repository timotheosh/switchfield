#!/usr/bin/env python3
"""Storage-growth experiment driver (task 5.2). Not part of the shipped runtime.

One child JVM per scenario (-Xmx1g), sequential, timeout, temp dir always removed,
free disk checked before and the dir size capped while it runs.

  python3 experiments/bench/growth.py --backend datahike-h2 --ops w200,m,w200,m
  GROWTH_BF=32 python3 experiments/bench/growth.py --ops w1000,m
  python3 experiments/bench/growth.py --ops w500,m,gc,m,compact,m,w500,m --label gc-then-compact

PostgreSQL (run by the user, never by CI; password only from the environment):
  SWITCHFIELD_TEST_PG_HOST=... SWITCHFIELD_TEST_PG_DATABASE=... SWITCHFIELD_TEST_PG_USER=... \\
  SWITCHFIELD_TEST_PG_PASSWORD=... python3 experiments/bench/growth.py \\
      --backend datahike-postgresql --ops w1000,m,gc,m,compact,m,w1000,m --label pg
The PostgreSQL scope table is dropped afterwards (child.clj cleanup mode).
"""
import argparse, json, os, shutil, signal, subprocess, sys, tempfile, threading, time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
OPENS = ["--add-opens=java.base/java.nio=ALL-UNNAMED", "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"]
PG_VARS = ["SWITCHFIELD_TEST_PG_HOST", "SWITCHFIELD_TEST_PG_DATABASE",
           "SWITCHFIELD_TEST_PG_USER", "SWITCHFIELD_TEST_PG_PASSWORD"]


def dir_bytes(d):
    return sum(f.stat().st_size for f in Path(d).rglob("*") if f.is_file())


def jvm(cp, script, args, timeout, xmx, env_extra=None, kill_after=None, kill_delay=0.0, tag=None, watch_dir=None, cap_gb=6):
    cmd = ["java", f"-Xmx{xmx}", "-XX:MaxDirectMemorySize=256m", "-XX:+ExitOnOutOfMemoryError",
           *OPENS, "-cp", cp, "clojure.main", str(HERE / script), *args]
    env = dict(os.environ, **(env_extra or {}))
    errf = tempfile.TemporaryFile(mode='w+')
    p = subprocess.Popen(cmd, cwd=ROOT, stdout=subprocess.PIPE, stderr=errf, text=True,
                         start_new_session=True, env=env)
    lines, stop = [], threading.Event()

    def pump():
        for l in p.stdout:
            lines.append(l.rstrip())
            if kill_after and l.startswith(kill_after) and not stop.is_set():
                stop.set()
                time.sleep(kill_delay)
                os.killpg(p.pid, signal.SIGKILL)  # real kill -9 of the whole JVM
    t = threading.Thread(target=pump, daemon=True); t.start()
    t0 = time.time()
    while p.poll() is None:
        if time.time() - t0 > timeout:
            os.killpg(p.pid, signal.SIGKILL); lines.append("TIMEOUT"); break
        if watch_dir and dir_bytes(watch_dir) > cap_gb * 2**30:
            os.killpg(p.pid, signal.SIGKILL); lines.append("DISK-CAP"); break
        time.sleep(0.5)
    p.wait(); t.join(5)
    errf.seek(0); err = errf.read()[-1500:]; errf.close()
    return lines, p.returncode, err


def parse(lines):
    res = []
    for l in lines:
        tag, _, rest = l.partition(" ")
        if tag in ("CONFIG", "LOST", "OPEN", "GCSTART", "WRITES", "MEASURE", "GC", "COMPACT", "FP", "VERIFY", "POLICY", "KILLPOINT", "RECONCILE", "FAIL", "DONE"):
            res.append({"tag": tag, **json.loads(rest)})
    return res


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--backend", default="datahike-h2")
    ap.add_argument("--ops", required=True)
    ap.add_argument("--label", default="run")
    ap.add_argument("--xmx", default="1g")
    ap.add_argument("--timeout", type=int, default=1500)
    ap.add_argument("--kill-after", help="SIGKILL the JVM when an output line starts with this tag (e.g. GC)")
    ap.add_argument("--kill-delay", type=float, default=0.0)
    ap.add_argument("--then", help="ops for a second JVM on the same dir (resume) after a kill")
    ap.add_argument("--out", default=str(HERE / "growth-results.jsonl"))
    a = ap.parse_args()
    if a.backend == "datahike-postgresql" and not all(os.environ.get(v) for v in PG_VARS):
        ap.error("datahike-postgresql needs " + ", ".join(PG_VARS))
    free = shutil.disk_usage(tempfile.gettempdir()).free / 2**30
    if free < 20:
        sys.exit(f"refusing: only {free:.1f} GiB free")
    cp = subprocess.check_output(["clojure", *(["-Sdeps", os.environ["GROWTH_DEPS"]] if os.environ.get("GROWTH_DEPS") else []), "-Spath", "-A:test"], cwd=ROOT, text=True).strip()
    d = tempfile.mkdtemp(prefix="sf-growth-")
    rec = {"label": a.label, "backend": a.backend, "ops": a.ops, "env": {k: os.environ[k] for k in ("GROWTH_BF", "GROWTH_DIFF", "GROWTH_GCEVERY", "GROWTH_FEEDBACK", "GROWTH_CHECK", "GROWTH_CHECK_EVERY", "GROWTH_POLICY") if k in os.environ}}
    try:
        print(f"{a.label}: {a.backend} dir={d} ops={a.ops}", flush=True)
        lines, rc, err = jvm(cp, "growth.clj", [a.backend, d, a.ops], a.timeout, a.xmx, kill_after=a.kill_after, kill_delay=a.kill_delay, watch_dir=d)
        rec.update(rc=rc, events=parse(lines), raw_tail=[l for l in lines if l in ("TIMEOUT", "DISK-CAP")], stderr=err if rc not in (0, -9) else "")
        if a.then:
            lines, rc, err = jvm(cp, "growth.clj", [a.backend, d, a.then], a.timeout, a.xmx,
                                 env_extra={"GROWTH_RESUME": "1"}, watch_dir=d)
            rec.update(then_rc=rc, then_events=parse(lines), then_stderr=err if rc else "")
        rec["final_dir_bytes"] = dir_bytes(d)
    finally:
        if a.backend == "datahike-postgresql":
            subprocess.run(["java", "-Xmx256m", *OPENS, "-cp", cp, "clojure.main", str(HERE / "child.clj"),
                            "cleanup", a.backend, d, "0"], cwd=ROOT, capture_output=True, text=True, timeout=120)
        shutil.rmtree(d, ignore_errors=True)
    with open(a.out, "a") as f:
        f.write(json.dumps(rec) + "\n")
    for e in rec["events"] + rec.get("then_events", []):
        print(json.dumps(e))
    if rec.get("stderr"): print("STDERR", rec["stderr"])
    return 0


if __name__ == "__main__":
    sys.exit(main())
