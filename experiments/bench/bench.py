#!/usr/bin/env python3
"""Reproducible state benchmark (R9.1). Not part of the shipped runtime.

Every measurement runs in its own child JVM (-Xmx1g by default), sequentially,
with a timeout, in a temp dir that is always removed. If a child exceeds its
timeout the whole sweep stops and the running command is reported.

  python3 experiments/bench/bench.py                       # datalevin, mvstore, datahike-h2 at 100/1000/10000
  python3 experiments/bench/bench.py --sizes 100 --backends datahike-h2
  python3 experiments/bench/bench.py --backends datahike-postgresql   # needs SWITCHFIELD_TEST_PG_* (not run in CI)

PostgreSQL reads SWITCHFIELD_TEST_PG_{HOST,DATABASE,USER,PASSWORD} (PORT, SSLMODE
optional) from the environment, passed through to the child. Nothing is written to disk.
"""
import argparse, json, os, shutil, subprocess, sys, tempfile, time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
PG_VARS = ["SWITCHFIELD_TEST_PG_HOST", "SWITCHFIELD_TEST_PG_DATABASE",
           "SWITCHFIELD_TEST_PG_USER", "SWITCHFIELD_TEST_PG_PASSWORD"]
OPENS = ["--add-opens=java.base/java.nio=ALL-UNNAMED", "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"]


class Stalled(Exception):
    pass


def run_child(cp, mode, backend, d, n, args, label):
    cmd = ["java", f"-Xmx{args.xmx}", "-XX:MaxDirectMemorySize=256m", "-XX:+ExitOnOutOfMemoryError",
           *OPENS, "-cp", cp, "clojure.main", str(HERE / "child.clj"), mode, backend, d, str(n)]
    shown = " ".join(cmd[:4] + ["...", "child.clj", mode, backend, d, str(n)])
    print(f"  running: {shown}", flush=True)
    t0 = time.time()
    proc = subprocess.Popen(cmd, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            text=True, start_new_session=True)
    try:
        out, err = proc.communicate(timeout=args.timeout)
    except subprocess.TimeoutExpired:
        os.killpg(proc.pid, 9)
        out, _ = proc.communicate()
        progress = [json.loads(l[9:]) for l in (out or "").splitlines() if l.startswith("PROGRESS ")]
        raise Stalled(f"TIMEOUT after {args.timeout}s while running: {shown}", progress)
    wall = time.time() - t0
    line = next((l for l in out.splitlines() if l.startswith("RESULT ")), None)
    if proc.returncode or not line:
        raise RuntimeError(f"child failed (exit {proc.returncode}) running: {shown}\n{err[-1500:]}")
    res = json.loads(line[7:])
    res["wall-s"] = round(wall, 2)
    return res


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--backends", nargs="+", default=["datalevin", "mvstore", "datahike-h2"])
    ap.add_argument("--sizes", nargs="+", type=int, default=[100, 1000, 10000])
    ap.add_argument("--xmx", default="1g")
    ap.add_argument("--timeout", type=int, default=3000, help="seconds per child JVM")
    ap.add_argument("--out", default=str(HERE / "results.json"))
    args = ap.parse_args()
    if "datahike-postgresql" in args.backends and not all(os.environ.get(v) for v in PG_VARS):
        ap.error("datahike-postgresql needs " + ", ".join(PG_VARS))
    cp = subprocess.check_output(["clojure", "-Spath", "-A:test"], cwd=ROOT, text=True).strip()
    results, status, stalled_progress = [], "complete", []
    try:
        for n in sorted(args.sizes):  # small sizes first, so a stall stops the expensive ones
            for backend in args.backends:
                d = tempfile.mkdtemp(prefix=f"sf-bench-{backend}-{n}-")
                print(f"{backend} n={n} dir={d}", flush=True)
                try:
                    pop = run_child(cp, "populate", backend, d, n, args, "populate")
                    rst = run_child(cp, "restart", backend, d, n, args, "restart")
                    results.append({"backend": backend, "n": n, "populate": pop, "restart": rst})
                finally:
                    if backend == "datahike-postgresql":
                        try: run_child(cp, "cleanup", backend, d, n, args, "cleanup")
                        except Exception as e: print("  PG cleanup failed:", str(e)[:200])
                    shutil.rmtree(d, ignore_errors=True)
    except Stalled as e:
        status = f"STOPPED: {e.args[0]}"
        stalled_progress = e.args[1]
        print(status, file=sys.stderr)
    Path(args.out).write_text(json.dumps({"status": status, "xmx": args.xmx, "results": results, "stalled-progress": stalled_progress}, indent=1))
    print("wrote", args.out, status)
    return 0 if status == "complete" else 1


if __name__ == "__main__":
    sys.exit(main())
