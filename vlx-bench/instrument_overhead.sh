#!/usr/bin/env bash
#
# Measure bytecode instrumentation overhead and how much Method Filters save.
#
# Why a dedicated script: the sampling benchmark targets measure sampler overhead,
# which depends on sampling frequency rather than method-invocation rate. Bytecode
# instrumentation is the exact opposite -- its cost scales directly with method calls,
# so sampling targets would under-represent or miss it.
#
# Three active tiers, where each pairwise delta answers a distinct question:
#
#   bare      No agent attached (baseline).
#   wide      Instrumentation without custom Method Filters: only built-in ignore lists
#             apply (JDK, common frameworks, and the profiler itself), so every class in
#             the target application is instrumented. Delta vs bare = worst-case cost.
#   narrow    Instrumentation narrowed to business classes, leaving millions of low-level
#             helper calls uninstrumented. Delta vs wide = savings from Method Filters.
#
# Methodology follows bootprobe_overhead.sh: fork multiple times and take the median
# rather than the mean; interleave configurations instead of running in blocks (block
# ordering turns late-run thermal throttling into fake config deltas); include an A/A
# null control (two identical bare runs) whose delta defines the noise floor.
#
# Uses bash rather than zsh so all vlx-bench scripts run unmodified on Linux CI hosts.
#
# Usage: ./vlx-bench/instrument_overhead.sh [iterations_per_run] [forks]

set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ROUNDS="${1:-2000000}"
FORKS="${2:-7}"

: "${JAVA_HOME:=/opt/homebrew/Cellar/openjdk@21/21.0.10/libexec/openjdk.jdk/Contents/Home}"
# Run headless: on macOS, touching AWT pops up a Dock icon and steals focus, and this
# script spawns over twenty JVMs per batch. The benchmark target needs no GUI.
JAVA_FLAGS="-Djava.awt.headless=true"
JAVA="$JAVA_HOME/bin/java"
JAVAC="$JAVA_HOME/bin/javac"

case "$(uname -s)" in
    Darwin) LIB="$ROOT/dist/libvlxagent.dylib" ;;
    *)      LIB="$ROOT/dist/libvlxagent.so" ;;
esac
[ -f "$LIB" ] || { echo "${LIB} not found; run ./build.sh native first" >&2; exit 2; }
[ -f "$ROOT/dist/vlx-agent.jar" ] || { echo "dist/vlx-agent.jar not found; run ./build.sh java first" >&2; exit 2; }

WORK="$HOME/Temp/vlx-instrument-bench"
mkdir -p "$WORK"
"$JAVAC" -d "$WORK" "$ROOT/examples/InstrumentCostBench.java" || exit 2

SNAP="$WORK/bench.vlxsnap"
AGENT="$ROOT/dist/vlx-agent.jar"
# Disable CPU sampling so sampler noise does not contaminate instrumentation timings.
BASE="cpu=false,alloc=false,telemetry=false,probes=false,output=$SNAP"

run_once() {   # $1=config_name
    case "$1" in
        bare|control)
            "$JAVA" $JAVA_FLAGS -cp "$WORK" InstrumentCostBench "$ROUNDS" 2>/dev/null
            ;;
        wide)
            "$JAVA" $JAVA_FLAGS -agentpath:"$LIB=$BASE,mode=instrument" \
                    -javaagent:"$AGENT=log=error" \
                    -cp "$WORK" InstrumentCostBench "$ROUNDS" 2>/dev/null
            ;;
        narrow)
            "$JAVA" $JAVA_FLAGS -agentpath:"$LIB=$BASE,mode=instrument,instrfilter=profiled:InstrumentCostBench\$Business" \
                    -javaagent:"$AGENT=log=error" \
                    -cp "$WORK" InstrumentCostBench "$ROUNDS" 2>/dev/null
            ;;
    esac
}

median() {   # Read numbers from stdin and print the median
    sort -g | awk '{ v[NR] = $1 } END {
        if (NR == 0) { print "NaN"; exit }
        if (NR % 2) { printf "%.3f\n", v[(NR + 1) / 2] }
        else { printf "%.3f\n", (v[NR / 2] + v[NR / 2 + 1]) / 2 }
    }'
}

declare -a CONFIGS=(bare wide narrow control)
for cfg in "${CONFIGS[@]}"; do
    : > "$WORK/$cfg.txt"
done

echo "Running $ROUNDS iterations per fork across 4 interleaved configs ($FORKS forks)..."
for ((fork = 1; fork <= FORKS; fork++)); do
    for cfg in "${CONFIGS[@]}"; do
        value="$(run_once "$cfg")"
        if [ -n "$value" ]; then
            echo "$value" >> "$WORK/$cfg.txt"
        else
            echo "  Fork $fork ($cfg) produced no output" >&2
        fi
    done
    printf '  Fork %d complete\n' "$fork"
done

BARE="$(median < "$WORK/bare.txt")"
WIDE="$(median < "$WORK/wide.txt")"
NARROW="$(median < "$WORK/narrow.txt")"
CONTROL="$(median < "$WORK/control.txt")"

# Method calls per loop iteration: 1 business call, 8 low-level helper calls
# (including the value fetch inside the loop).
CALLS_WIDE=9
CALLS_NARROW=1

awk -v bare="$BARE" -v wide="$WIDE" -v narrow="$NARROW" -v control="$CONTROL" \
    -v cw="$CALLS_WIDE" -v cn="$CALLS_NARROW" -v rounds="$ROUNDS" '
BEGIN {
    noise = control - bare; if (noise < 0) noise = -noise;
    printf "\nTime per iteration (ns, median)\n";
    printf "  bare (no agent)        %8.3f\n", bare;
    printf "  instrument (unfiltered)%8.3f   +%.3f ns/iter, %.2f ns/call across %d calls\n",
           wide, wide - bare, (wide - bare) / cw, cw;
    printf "  instrument (filtered)  %8.3f   +%.3f ns/iter, %.2f ns/call across %d call\n",
           narrow, narrow - bare, (narrow - bare) / cn, cn;
    printf "  aa_control (bare)      %8.3f\n", control;
    printf "\nNoise floor: %.3f ns (delta between two identical bare runs). Smaller deltas are noise.\n", noise;
    saved = 0;
    if (wide - bare > 0) { saved = (1 - (narrow - bare) / (wide - bare)) * 100 }
    printf "Method Filter savings: %.3f ns/iter (%.1f ms total per run, %.0f%% overhead reduction)\n",
           wide - narrow, (wide - narrow) * rounds / 1e6, saved;
}'
