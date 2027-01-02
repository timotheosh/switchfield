#!/usr/bin/env bash
# Task 7.5: native-free audit of the portable JAR.
#  (a) content scan (build.clj verify-native-free: extensions and ELF/Mach-O/PE magic);
#  (b) a real pipeline run (trivial shell agent, temp git repo, no network) under
#      -Xlog:library, asserting every native library loaded comes from the JDK or
#      the OS, none from the JAR or the temp dir, and no LZ4 JNI was extracted.
set -euo pipefail
jar="$(cd "$(dirname "${1:-target/switchfield-jvm.jar}")" && pwd)/$(basename "${1:-target/switchfield-jvm.jar}")"
[ -f "$jar" ] || { echo "missing $jar" >&2; exit 1; }
root="$(pwd)"

clojure -T:build verify-native-free :jar "\"$jar\"" >/dev/null || { echo "content scan failed" >&2; exit 1; }

work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
repo="$work/repo"; tmp="$work/tmp"; mkdir -p "$repo/.switchfield/main/prompts" "$tmp"
cat > "$work/agent.sh" <<'A'
#!/bin/sh
cat >/dev/null; mkdir -p src; echo hi > src/new.txt
A
chmod +x "$work/agent.sh"
cd "$repo"
git init -q -b main
echo SPEC > spec.md; echo PROMPT > .switchfield/main/prompts/p.md
printf '{:harnesses {:fake {:command "%s" :model {:parameter "-m"}}}}\n' "$work/agent.sh" > .switchfield/main/harnesses.edn
echo '{:agents {:impl {:harness :fake :prompt :p :model "m" :writes ["src/"] :must-change true}}}' > .switchfield/main/agents.edn
echo '{:prompts {:p {:path "prompts/p.md"}}}' > .switchfield/main/prompts.edn
echo '{:pipelines {:dev {:steps [{:agent :impl}]}}}' > .switchfield/main/pipelines.edn
printf 'plugin = "opencode"\nspec = "spec.md"\n' > switchfield.toml
git add -A && git -c commit.gpgsign=false -c tag.gpgsign=false -c user.name=audit -c user.email=audit@example.invalid commit -qm init

java_home="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.home = //p')"
log="$work/library.log"
timeout 180 java -Xmx384m -Djava.io.tmpdir="$tmp" -Xlog:library=debug:file="$log" \
  -jar "$jar" -c switchfield.toml --pipeline dev --no-worktree --no-progress >"$work/run.out" 2>&1 \
  || { cat "$work/run.out" >&2; echo "pipeline run failed" >&2; exit 1; }
[ "$(cat src/new.txt 2>/dev/null)" = hi ] || { cat "$work/run.out" >&2; echo "agent did not run" >&2; exit 1; }

loaded="$(sed -n 's/.*Loaded library \([^,]*\),.*/\1/p' "$log")"
[ -n "$loaded" ] || { echo "no library loads logged" >&2; exit 1; }
bad=0
while IFS= read -r lib; do
  case "$lib" in
    "$java_home"/*) ;;                     # JDK itself
    /lib/*|/lib64/*|/usr/lib/*|/usr/lib64/*) ;;  # system libc etc.
    /*) echo "unexpected native library: $lib" >&2; bad=1 ;;
    *) ;;                                  # JDK-internal, loaded by bare name
  esac
done <<< "$loaded"
[ "$bad" = 0 ] || exit 1
leftovers="$(find "$tmp" \( -name '*.so' -o -name '*.dll' -o -name '*.dylib' -o -name '*.jnilib' -o -name '*jpountz*' \))"
[ -z "$leftovers" ] || { echo "native files extracted to java.io.tmpdir: $leftovers" >&2; exit 1; }
echo "Native-free audit passed: $(echo "$loaded" | wc -l) libraries loaded, all from the JDK/OS; LZ4 pure Java."
