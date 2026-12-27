#!/usr/bin/env python3
"""Run the isolated MVStore experiment; never modify installed Datalevin JARs."""

import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile


HERE = Path(__file__).resolve().parent
PROJECT = HERE.parent.parent
NATIVE = re.compile(r"\.(?:so(?:\.[\d.]+)?|dylib|dll|jnilib)$")


def prepare(scratch):
    deps = '{:deps {com.h2database/h2 {:mvn/version "2.3.232"}}}'
    resolved = subprocess.check_output(
        ["clojure", "-Spath", "-A:test", "-Sdeps", deps],
        cwd=PROJECT, text=True,
    ).strip()
    paths = [Path(p).resolve() for p in resolved.split(os.pathsep)]
    datalevin = [p for p in paths if p.name == "datalevin-1.2.11.jar"]
    if len(datalevin) != 1:
        raise RuntimeError("Experiment requires Switchfield's Datalevin 1.2.11")

    overlay = scratch / "src"
    shutil.copytree(HERE / "src", overlay)
    with zipfile.ZipFile(datalevin[0]) as jar:
        for name in ("datalevin/db.clj", "datalevin/query/optimizer/plan_build.clj"):
            out = overlay / name
            out.parent.mkdir(parents=True, exist_ok=True)
            out.write_bytes(jar.read(name))
    subprocess.run(
        ["patch", "--batch", "--fuzz=0", "-p1", "-i", str(HERE / "datalevin-1.2.11.patch")],
        cwd=overlay, check=True,
    )

    stripped = scratch / "jars"
    stripped.mkdir()
    removed = []
    classpath = [overlay]
    for index, path in enumerate(paths):
        if path.suffix == ".jar":
            with zipfile.ZipFile(path) as jar:
                natives = {name for name in jar.namelist() if NATIVE.search(name)}
                if natives:
                    target = stripped / f"{index}-{path.name}"
                    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as out:
                        for entry in jar.infolist():
                            if entry.filename not in natives:
                                out.writestr(entry, jar.read(entry))
                    removed.extend(f"{path}:{name}" for name in sorted(natives))
                    path = target
        classpath.append(path)

    # Verify the resulting classpath, including dependencies without native resources.
    for path in classpath:
        if path.suffix == ".jar":
            with zipfile.ZipFile(path) as jar:
                assert not any(NATIVE.search(n) for n in jar.namelist()), path
    (scratch / "removed-natives.txt").write_text("\n".join(removed) + "\n")
    cp = os.pathsep.join(map(str, classpath))
    (scratch / "classpath.txt").write_text(cp)
    print(f"Removed {len(removed)} native resources; artifacts: {scratch}", flush=True)
    return cp


def java_command(scratch, classpath, name):
    empty = scratch / "empty-libraries"
    empty.mkdir(exist_ok=True)
    return [
        "java",
        "--add-opens=java.base/java.nio=ALL-UNNAMED",
        "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
        f"-Djava.library.path={empty}",
        f"-Dorg.bytedeco.javacpp.cachedir={scratch / 'javacpp-cache'}",
        f"-Xlog:library=debug:file={scratch / (name + '-libraries.log')}",
        f"-Dmvstore.result={scratch / (name + '-result.edn')}",
        "-cp", classpath, "clojure.main",
    ]


def audit(scratch):
    java_home = subprocess.run(
        ["java", "-XshowSettings:properties", "-version"],
        capture_output=True, text=True, check=True,
    )
    home = re.search(r"java.home = (.+)", java_home.stderr).group(1).strip()
    loaded = []
    for log in sorted(scratch.glob("*-libraries.log")):
        for line in log.read_text().splitlines():
            match = re.search(r"Loaded library (.+?), handle", line)
            if match:
                library = match.group(1)
                loaded.append({"process": log.stem, "library": library})
                # HotSpot reports its bundled vector-math library by basename.
                if library != "libjsvml.so" and not library.startswith(home + os.sep):
                    raise RuntimeError(f"Unexpected native library loaded: {library}")
    (scratch / "loaded-libraries.json").write_text(json.dumps(loaded, indent=2) + "\n")
    if not loaded:
        raise RuntimeError("No library-load evidence recorded")
    print("Library audit: only JVM libraries loaded", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--artifacts", type=Path,
                        help="New directory for logs, patched sources and stripped JARs")
    args = parser.parse_args()
    if args.artifacts:
        scratch = args.artifacts.resolve()
        scratch.mkdir(parents=True, exist_ok=False)
    else:
        scratch = Path(tempfile.mkdtemp(prefix="switchfield-mvstore-"))
    cp = prepare(scratch)
    env = os.environ.copy()
    # Do not inherit a native-library path or an injected agent from the caller.
    for key in ("LD_LIBRARY_PATH", "LD_PRELOAD", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        env.pop(key, None)
    # Remove the entire source overlay: this child uses unmodified Datalevin.
    control_cp = cp.split(os.pathsep, 1)[1]
    control = subprocess.run(
        java_command(scratch, control_cp, "control") + [str(HERE / "native_control.clj")],
        cwd=PROJECT, env=env, capture_output=True, text=True, timeout=180,
    )
    (scratch / "control.log").write_text(control.stdout + control.stderr)
    print(control.stdout + control.stderr, end="", flush=True)
    if control.returncode:
        raise RuntimeError("Unmodified Datalevin did not fail for the expected native-library reason")
    with (scratch / "tests.log").open("w") as log:
        process = subprocess.Popen(
            java_command(scratch, cp, "tests") + [str(HERE / "run_tests.clj")],
            cwd=PROJECT, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True,
        )
        for line in process.stdout:
            log.write(line)
            log.flush()
            print(line, end="", flush=True)
        code = process.wait()
    audit(scratch)
    raise SystemExit(code)


if __name__ == "__main__":
    main()
