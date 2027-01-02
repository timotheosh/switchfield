#!/usr/bin/env bash
# Task 7.6: end-to-end test of the exact portable JAR, driven over HTTP.
#  Starts `java -jar` with NO arguments (= --headless, port 7777) inside a temp git
#  repo; checks the served assets; starts a child run through the UI API; stops it
#  mid-run; resumes it; asserts the run id is reused, the completed stage is not
#  rerun (state survives in H2) and the child ran from the JAR.
set -euo pipefail
jar="$(cd "$(dirname "${1:-target/switchfield-jvm.jar}")" && pwd)/$(basename "${1:-target/switchfield-jvm.jar}")"
[ -f "$jar" ] || { echo "missing $jar" >&2; exit 1; }
port=7777
if (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
  echo "port $port is in use; the no-argument start cannot change it" >&2; exit 1
fi
work="$(mktemp -d)"; repo="$work/repo"; tmp="$work/tmp"
mkdir -p "$repo/.switchfield/main/prompts" "$tmp"
server=""
cleanup() {
  [ -n "$server" ] && kill "$server" 2>/dev/null || true
  pkill -f "$work" 2>/dev/null || true   # child runs and agents
  sleep 1; pkill -9 -f "$work" 2>/dev/null || true
  rm -rf "$work"
}
trap cleanup EXIT
fail() { echo "FAIL: $*" >&2; [ -f "$work/server.log" ] && tail -8 "$work/server.log" | cut -c1-200 >&2; \
  [ -f "$repo/.switchfield/main/logs/ui-run.log" ] && tail -8 "$repo/.switchfield/main/logs/ui-run.log" | cut -c1-200 >&2; exit 1; }

# Fixture: stage `fast` finishes at once; stage `slow` sleeps on its first start only.
cat > "$work/fast.sh" <<A
#!/bin/sh
cat >/dev/null; echo x >> "$work/fast.count"; mkdir -p src; echo a > src/a.txt
A
cat > "$work/slow.sh" <<A
#!/bin/sh
cat >/dev/null; mkdir -p src
if [ ! -f "$work/slow.started" ]; then touch "$work/slow.started"; sleep 120; fi
echo b > src/b.txt
A
chmod +x "$work"/*.sh
cd "$repo"
git init -q -b main
echo SPEC > spec.md; echo PROMPT > .switchfield/main/prompts/p.md
printf '{:harnesses {:fast {:command "%s" :model {:parameter "-m"}} :slow {:command "%s" :model {:parameter "-m"}}}}\n' \
  "$work/fast.sh" "$work/slow.sh" > .switchfield/main/harnesses.edn
echo '{:agents {:a {:harness :fast :prompt :p :model "m" :writes ["src/"] :must-change true}
          :b {:harness :slow :prompt :p :model "m" :writes ["src/"] :must-change true}}}' > .switchfield/main/agents.edn
echo '{:prompts {:p {:path "prompts/p.md"}}}' > .switchfield/main/prompts.edn
echo '{:pipelines {:dev {:steps [{:agent :a} {:agent :b}]}}}' > .switchfield/main/pipelines.edn
git add -A && git -c commit.gpgsign=false -c tag.gpgsign=false -c user.name=e2e -c user.email=e2e@example.invalid commit -qm init

export JAVA_TOOL_OPTIONS="-Xmx256m"   # the server and its child runs
java -Djava.io.tmpdir="$tmp" -jar "$jar" >"$work/server.log" 2>&1 &
server=$!
base="http://127.0.0.1:$port"
c() { curl -sS --max-time 20 "$@"; }
post() { c -X POST -H 'Content-Type: application/edn' --data "$2" "$base$1"; }
for _ in $(seq 60); do c -o /dev/null "$base/" 2>/dev/null && break; kill -0 "$server" 2>/dev/null || fail "server exited"; sleep 1; done

# Assets: status, content type, non-empty body.
for a in "/|text/html" "/js/main.js|text/javascript" "/style.css|text/css"; do
  path="${a%%|*}"; want="${a##*|}"
  got="$(c -o /dev/null -w '%{http_code} %{content_type} %{size_download}' "$base$path")"
  read -r code ctype size <<< "$got"
  [ "$code" = 200 ] && [ "${ctype%%;*}" = "$want" ] && [ "$size" -gt 0 ] || fail "asset $path: $got (want 200 $want >0)"
done
c "$base/" | grep -q '/js/main.js' || fail "index.html does not reference /js/main.js"

state() { c "$base/api/run"; }
wait_for() { # wait_for <description> <grep -E pattern on /api/run> [seconds]
  for _ in $(seq "${3:-90}"); do state | grep -Eq "$2" && return 0; sleep 1; done
  fail "timed out waiting for $1"
}
body='{:branch "main" :pipeline :dev :spec-text "# E2E spec\nbody"}'

# Start through the UI; the child must be a JVM on this JAR.
resp="$(post /api/run "$body")"
echo "$resp" | grep -q ':pid' || fail "start failed: $resp"
echo "$resp" | grep -qF "\"$jar\"" || fail "child argv does not use the JAR: $resp"
echo "$resp" | grep -q 'selfdidactic.switchfield' || fail "unexpected child argv: $resp"
pid="$(echo "$resp" | grep -o ':pid [0-9]*' | grep -o '[0-9]*')"
tr '\0' ' ' < "/proc/$pid/cmdline" | grep -qF "$jar" || fail "child process $pid is not running from the JAR"
wait_for "slow stage to start" ':state :running'
for _ in $(seq 60); do [ -f "$work/slow.started" ] && break; sleep 1; done
[ -f "$work/slow.started" ] || fail "slow agent never started"
runid1="$(state | grep -o ':run-id "[^"]*"' | head -1)"
[ -n "$runid1" ] || fail "no run id recorded"

# Stop mid-run.
post /api/run/stop '{:branch "main"}' | grep -q ':stopping true' || fail "stop refused"
wait_for "lock release after stop" ':state :none' 60
state | grep -q ':unfinished? true' || fail "stopped run is not resumable"

# Resume: same run id, stage `a` not rerun, completion.
resp="$(post /api/run '{:branch "main" :pipeline :dev}')"
echo "$resp" | grep -q ':pid' || fail "resume failed: $resp"
echo "$resp" | grep -qF "\"$jar\"" || fail "resumed child does not use the JAR"
wait_for "resumed run to finish" ':unfinished\? false' 120
wait_for "lock release" ':state :none' 30
[ "$(state | grep -o ':run-id "[^"]*"' | sort -u)" = "$runid1" ] || fail "run id changed on resume"
[ "$(wc -l < "$work/fast.count")" = 1 ] || fail "completed stage reran ($(wc -l < "$work/fast.count") times)"
state | grep -q ':child {' && fail "child reported failure"
grep -rq . "$repo/.switchfield/main/logs/ui-run.log" || fail "empty child log"

kill "$server"; wait "$server" 2>/dev/null || true; server=""
echo "UI end-to-end passed: assets ok; run $runid1 started, stopped and resumed from the JAR."
