#!/usr/bin/env python3
"""Run isolated Datahike seed/reopen probes; never use a Switchfield database."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
NATIVE = (".so", ".dll", ".dylib", ".jnilib", ".a")


def native_entries(path):
    with zipfile.ZipFile(path) as jar:
        return [n for n in jar.namelist() if n.lower().endswith(NATIVE)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--backend", choices=["file", "h2", "postgresql"], default="file")
    parser.add_argument("--candidate", choices=["latest", "matched", "matched-patched"],
                        default="latest", help="Pinned dependency combination")
    parser.add_argument("--without-lz4-natives", action="store_true",
                        help="Prove optional LZ4 JNI resources are unnecessary, in scratch only")
    args = parser.parse_args()
    if args.backend == "postgresql" and os.environ.get("SWITCHFIELD_PROBE_PG_DISPOSABLE") != "yes":
        parser.error("PostgreSQL probe requires a disposable database and SWITCHFIELD_PROBE_PG_DISPOSABLE=yes")
    work = Path(tempfile.mkdtemp(prefix="switchfield-datahike-"))
    print("Evidence:", work, flush=True)
    command = ["clojure"]
    if args.candidate == "matched":
        command += ["-Sdeps", '{:deps {org.replikativ/datahike {:mvn/version "0.8.1804"}}}']
    elif args.candidate == "matched-patched":
        command += ["-Sdeps", ('{:deps {org.replikativ/datahike {:mvn/version "0.8.1804"'
                              ' :exclusions [org.lz4/lz4-java]}'
                              ' org.replikativ/konserve-jdbc {:mvn/version "0.2.101"'
                              ' :exclusions [org.lz4/lz4-java]}'
                              ' at.yawk.lz4/lz4-java {:mvn/version "1.15.0"}}}')]
    cp = subprocess.check_output(command + ["-Spath"], cwd=HERE, text=True).strip()
    tree = subprocess.check_output(command + ["-Stree"], cwd=HERE, text=True)
    (work / "dependency-tree.txt").write_text(tree)
    paths = cp.split(os.pathsep)
    audit = []
    for i, path in enumerate(paths):
        jar = Path(path)
        if jar.suffix != ".jar":
            continue
        entries = native_entries(jar)
        if not entries:
            continue
        audit.extend(f"{jar.name}: {n}" for n in entries)
        if args.without_lz4_natives:
            if jar.name != "lz4-java-1.15.0.jar":
                raise RuntimeError(f"Unexpected native resources: {jar.name}")
            out = work / "lz4-java-no-native.jar"
            with zipfile.ZipFile(jar) as source, zipfile.ZipFile(out, "w") as dest:
                for info in source.infolist():
                    if info.filename not in entries:
                        dest.writestr(info, source.read(info.filename))
            assert not native_entries(out)
            paths[i] = str(out)
    (work / "native-resources.txt").write_text("\n".join(audit) + "\n")
    java = Path(os.environ["JAVA_HOME"]) / "bin" / "java" if "JAVA_HOME" in os.environ else "java"
    props = subprocess.check_output([java, "-XshowSettings:properties", "-version"],
                                    stderr=subprocess.STDOUT, text=True)
    home = re.search(r"^\s*java.home = (.+)$", props, re.MULTILINE).group(1).strip()
    empty = work / "empty-lib"
    empty.mkdir()
    env = os.environ.copy()
    for key in ("LD_LIBRARY_PATH", "LD_PRELOAD", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        env.pop(key, None)
    for mode in ("seed", "verify"):
        log = work / f"{mode}-native.log"
        output = work / f"{mode}.log"
        cmd = [java, f"-Djava.library.path={empty}", f"-Xlog:library=debug:file={log}",
               "-cp", os.pathsep.join(paths), "clojure.main", "probe.clj",
               mode, str(work / "db"), args.backend]
        with output.open("w") as handle:
            result = subprocess.run(cmd, cwd=HERE, env=env, stdout=handle,
                                    stderr=subprocess.STDOUT, timeout=180)
        if result.returncode:
            raise RuntimeError(f"{mode} failed; see {output}")
        loaded = re.findall(r"Loaded library (.*?), handle", log.read_text())
        if not loaded:
            raise RuntimeError("Native library audit did not capture loads")
        foreign = [name for name in loaded if name != "libjsvml.so" and
                   not name.startswith(home + os.sep)]
        if foreign:
            raise RuntimeError(f"Non-JDK native loads: {foreign}")
        print(output.read_text().splitlines()[-1], flush=True)
    print("Both JVMs passed native-load audit.", flush=True)


if __name__ == "__main__":
    main()
