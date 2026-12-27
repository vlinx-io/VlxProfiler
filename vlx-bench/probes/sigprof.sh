#!/usr/bin/env bash
#
# Reproduce the crash where the threads workload is killed by SIGPROF when running with the
# agent attached, and isolate which configuration triggers it.
#
# Background: during benchmark runs, the threads workload (256 platform threads) under the
# full configuration was killed by signal 27 during process shutdown. SIGPROF is the signal
# used by the agent's CPU signal sampler; dying from it means a thread received SIGPROF after
# its handler was uninstalled, falling back to SIGPROF's default action of terminating the process.
#
# Usage: ./vlx-bench/probes/sigprof.sh [tries_per_config] [thread_count] [warmup_rounds] [measure_rounds]
#
# Use enough rounds: the crash is probabilistic and scales with total sampling duration.
# Six tries with 1 warmup and 2 measurement rounds hit zero crashes, whereas 8 warmup and
# 20 measurement rounds (matching formal benchmark runs) reproduced it reliably.

set -uo pipefail

ROOT=/Users/vlinx/Projects/vlx-profiler/.claude/worktrees/agent-a16a5f6b02755c476
JAVA=/opt/homebrew/Cellar/openjdk@21/21.0.10/libexec/openjdk.jdk/Contents/Home/bin/java
CP="$ROOT/vlx-bench/build/classes"
LIB="$ROOT/dist/libvlxagent.dylib"
TRIES="${1:-6}"
THREADS="${2:-256}"
WARMUP="${3:-8}"
MEASURE="${4:-20}"
OPS=200000000

try_config() {
    local tag="$1"; shift
    local crashed=0
    for i in $(seq 1 "$TRIES"); do
        "$JAVA" "$@" -cp "$CP" io.vlx.bench.Bench --workload=threads \
            --ops=$OPS --warmup="$WARMUP" --measure="$MEASURE" --thread-count="$THREADS" \
            --config="$tag" --out=/tmp/vlxbench-sigprof.json >/dev/null 2>&1
        code=$?
        if [ "$code" -ne 0 ]; then
            crashed=$((crashed + 1))
            echo "    try $i: exit code $code"
        fi
    done
    echo "  ${tag}: crashed $crashed / $TRIES times"
}

echo "Threads: ${THREADS}, $TRIES tries per config"
try_config baseline
try_config sample       "-agentpath:$LIB=cpu=true,alloc=false,locks=false,telemetry=false,output=/tmp/vlxbench-sigprof.vlxsnap,log=warn"
try_config sample_alloc "-agentpath:$LIB=cpu=true,alloc=true,locks=false,telemetry=false,output=/tmp/vlxbench-sigprof.vlxsnap,log=warn"
try_config full         "-agentpath:$LIB=cpu=true,alloc=true,locks=true,telemetry=true,output=/tmp/vlxbench-sigprof.vlxsnap,log=warn"
