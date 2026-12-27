#!/usr/bin/env bash
#
# Measure Probes overhead: run the same JDBC target across several probe stack-depth
# configurations and compare medians.
#
# Why a standalone script alongside run_bench.py: the original five compute workloads
# execute zero SQL statements, so JDBC Probes incur zero overhead on them. Probes
# require middleware-heavy workloads; this script compares multiple probe stack depths
# directly on real SQL queries.
#
# Methodology matches driver/run_bench.py:
#   1. Fork multiple times and compare medians, not means. JIT warmup variance and OS
#      jitter skew individual forks; medians resist outliers while means get dragged.
#   2. Interleave configurations rather than running all baseline forks before probe
#      forks. Thermal state and background activity drift over several minutes; block
#      execution would attribute that drift to one configuration.
#   3. Include an A/A null control: two identical bare cells. Their difference is the
#      machine's current noise floor. Any delta smaller than this noise floor is machine
#      jitter, preventing false conclusions like "enabling Probes made SQL faster."
#
# Usage: ./vlx-bench/probe_overhead.sh [sql_rounds_per_fork] [forks]

set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ROUNDS="${1:-3000}"
FORKS="${2:-7}"

: "${JAVA_HOME:=/opt/homebrew/Cellar/openjdk@21/21.0.10/libexec/openjdk.jdk/Contents/Home}"
JAVA="$JAVA_HOME/bin/java"
JAVAC="$JAVA_HOME/bin/javac"

H2="$(ls "$HOME"/.m2/repository/com/h2database/h2/*/h2-*.jar 2>/dev/null | tail -1)"
[ -n "$H2" ] || { echo "H2 jar not found in local Maven repository" >&2; exit 2; }

case "$(uname -s)" in
    Darwin) LIB="$ROOT/dist/libvlxagent.dylib" ;;
    *)      LIB="$ROOT/dist/libvlxagent.so" ;;
esac
[ -f "$LIB" ] || { echo "${LIB} not found; run ./build.sh native first" >&2; exit 2; }

WORK="$HOME/Temp/vlx-probe-bench"
mkdir -p "$WORK"
"$JAVAC" -cp "$H2" -d "$WORK" "$ROOT/examples/JdbcDemo.java" || exit 2

# Write snapshots to the same scratch path; all agent-enabled cells pay the same write cost.
SNAP="$WORK/bench.vlxsnap"
NATIVE_BASE="cpu=true,telemetry=true,sampler=signal,interval=10ms,output=$SNAP"

run_one() {   # $1=config_name
    case "$1" in
        bare | aa_control)
            "$JAVA" -cp "$H2:$WORK" JdbcDemo "$ROUNDS" 2>/dev/null ;;
        native_only)
            "$JAVA" -agentpath:"$LIB=$NATIVE_BASE" -cp "$H2:$WORK" JdbcDemo "$ROUNDS" 2>/dev/null ;;
        probe_nostack)
            "$JAVA" -agentpath:"$LIB=$NATIVE_BASE,probestack=0" \
                    -javaagent:"$ROOT/dist/vlx-agent.jar=probes=jdbc" \
                    -cp "$H2:$WORK" JdbcDemo "$ROUNDS" 2>/dev/null ;;
        probe_stack8)
            "$JAVA" -agentpath:"$LIB=$NATIVE_BASE,probestack=8" \
                    -javaagent:"$ROOT/dist/vlx-agent.jar=probes=jdbc" \
                    -cp "$H2:$WORK" JdbcDemo "$ROUNDS" 2>/dev/null ;;
        probe_stack32)
            "$JAVA" -agentpath:"$LIB=$NATIVE_BASE,probestack=32" \
                    -javaagent:"$ROOT/dist/vlx-agent.jar=probes=jdbc" \
                    -cp "$H2:$WORK" JdbcDemo "$ROUNDS" 2>/dev/null ;;
    esac | sed -En -e 's/.*[^0-9.]([0-9]+(\.[0-9]+)?)[[:space:]]*(us|µs|microseconds?).*/\1/p' \
                   -e 't' \
                   -e 's/^([0-9]+(\.[0-9]+)?)[[:space:]]*(us|µs|microseconds?).*/\1/p'
}

CONFIGS=(bare aa_control native_only probe_nostack probe_stack8 probe_stack32)
declare -a RESULTS
for c in "${CONFIGS[@]}"; do RESULTS+=(""); done

echo "Target: JdbcDemo, $ROUNDS rounds/fork (4 SQL statements/round), $FORKS interleaved forks"
for ((f = 1; f <= FORKS; f++)); do
    printf 'Fork %d:' "$f"
    for i in "${!CONFIGS[@]}"; do
        v="$(run_one "${CONFIGS[$i]}")"
        [ -z "$v" ] && v="NaN"
        RESULTS[$i]="${RESULTS[$i]} $v"
        printf ' %s=%s' "${CONFIGS[$i]}" "$v"
    done
    printf '\n'
done

echo
printf '%-16s %12s %12s %14s\n' Config Median "vs Bare" "vs Native"
BASE=""; AA=""; NATIVE=""
declare -a SHOWN
for i in "${!CONFIGS[@]}"; do
    MED="$(printf '%s\n' ${RESULTS[$i]} | grep -v NaN | sort -g | awk '{a[NR]=$1} END{if(NR==0){print "NaN"}else if(NR%2){printf "%.1f", a[(NR+1)/2]}else{printf "%.1f",(a[NR/2]+a[NR/2+1])/2}}')"
    [ "$i" = 0 ] && BASE="$MED"
    [ "$i" = 1 ] && AA="$MED"
    [ "$i" = 2 ] && NATIVE="$MED"
    SHOWN+=("$MED")
    R1="$(awk -v a="$MED" -v b="$BASE" 'BEGIN{if(b>0)printf "%+.1f%%",(a/b-1)*100; else print "--"}')"
    R2="$(awk -v a="$MED" -v b="$NATIVE" 'BEGIN{if(b>0&&a!="NaN")printf "%+.1f%%",(a/b-1)*100; else print "--"}')"
    printf '%-16s %9s us %12s %14s\n' "${CONFIGS[$i]}" "$MED" "$R1" "$R2"
done

NOISE="$(awk -v a="$AA" -v b="$BASE" 'BEGIN{if(b>0)printf "%.1f",((a>b)?(a/b-1):(b/a-1))*100; else print "0"}')"
echo
echo "Noise floor (aa_control vs bare): ${NOISE}%"
echo "Smaller differences are indistinguishable from noise. For authoritative numbers, pin CPUs on Linux."
echo
echo "Each round executes 4 SQL statements, so per-statement Probe overhead is roughly delta / 4."
echo "For isolated per-event Probe cost without SQL execution noise, see examples/org/h2/ProbeCostBench.java --"
echo "a real SQL query takes tens of microseconds, burying sub-microsecond Probe overhead in noise."
