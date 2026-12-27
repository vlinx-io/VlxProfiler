#!/usr/bin/env bash
#
# Compile the Java portion of the benchmark suite. Zero third-party dependencies;
# a single javac invocation is enough.
#
# Why not JMH: JMH measures how fast an in-process method runs, whereas agent
# overhead is a **process-level** property -- switching configurations requires
# launching a fresh JVM with -agentpath. Although JMH forks can pass JVM flags,
# handling warmup, timing, and percentiles ourselves is straightforward and avoids
# pulling an external dependency tree over the network.

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="$HERE/build/classes"

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME}/bin/javac" ]; then
    if command -v /usr/libexec/java_home >/dev/null 2>&1; then
        JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null || /usr/libexec/java_home)"
        export JAVA_HOME
    fi
fi
[ -x "${JAVA_HOME:-}/bin/javac" ] || { echo "JDK not found; set JAVA_HOME and try again" >&2; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT"
find "$HERE/src" -name '*.java' -print0 | xargs -0 "$JAVA_HOME/bin/javac" -encoding UTF-8 -d "$OUT"

echo "Build complete: $OUT"
