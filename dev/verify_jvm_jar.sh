#!/usr/bin/env bash
# Run after `clojure -T:build uber-jvm`. Exercises the portable JAR alone.
set -euo pipefail
jar="${1:-target/switchfield-jvm.jar}"
unzip -l "$jar" | grep -qE 'javafx|DesktopStartup' && { echo "JavaFX/DesktopStartup found in $jar" >&2; exit 1; }
java -jar "$jar" --version
java -jar "$jar" --help >/dev/null
# Datahike on H2 from the JAR; lz4-java must use its pure-Java fallback (no JNI).
java -cp "$jar" clojure.main dev/release_smoke.clj --portable
dev/audit_jvm_jar_natives.sh "$jar"
dev/e2e_jvm_jar.sh "$jar"
# Only java processes: a bare jar-name match would hit this script's own command line.
name="$(basename "$jar" | sed 's/[][\.*^$+?(){}|/]/\\&/g')"
! pgrep -f "^([^ ]*/)?java .*$name" >/dev/null || { echo "processes left running" >&2; exit 1; }
echo "Portable JAR checks passed."
