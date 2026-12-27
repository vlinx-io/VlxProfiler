#!/usr/bin/env bash
#
# Measure bootstrap-layer probe instrumentation overhead: nanoseconds per call and
# startup-time increase on the profiled application.
#
# Why a standalone script instead of run_bench.py: that suite measures sampler
# overhead across compute-oriented workloads that perform zero file reads in the
# bootstrap probes' target path, so bootstrap instrumentation overhead there is zero
# and tells us nothing.
#
# Methodology follows the three rules from probe_overhead.sh: fork multiple times
# and take the median rather than the mean; interleave configurations instead of
# running them in blocks; include an A/A null control (two identical bare runs) whose
# difference establishes the current noise floor -- anything smaller is ignored.
#
# Uses bash rather than zsh: all scripts under vlx-bench use bash so they run
# unmodified on Linux CI hosts where zsh may not be installed.
#
# Usage: ./vlx-bench/bootprobe_overhead.sh [rounds_per_mode] [forks] [startup_runs]

set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ROUNDS="${1:-200000}"
FORKS="${2:-7}"
STARTUP_RUNS="${3:-25}"

: "${JAVA_HOME:=/opt/homebrew/Cellar/openjdk@21/21.0.10/libexec/openjdk.jdk/Contents/Home}"
JAVA="$JAVA_HOME/bin/java"
JAVAC="$JAVA_HOME/bin/javac"

case "$(uname -s)" in
    Darwin) LIB="$ROOT/dist/libvlxagent.dylib" ;;
    *)      LIB="$ROOT/dist/libvlxagent.so" ;;
esac
[ -f "$LIB" ] || { echo "${LIB} not found; run ./build.sh native first" >&2; exit 2; }
[ -f "$ROOT/dist/vlx-agent.jar" ] || { echo "dist/vlx-agent.jar not found; run ./build.sh java first" >&2; exit 2; }

WORK="$HOME/Temp/vlx-bootprobe-bench"
mkdir -p "$WORK"
"$JAVAC" -d "$WORK" "$ROOT/examples/BootProbeCostBench.java" || exit 2

cat > "$WORK/Hello.java" <<'JAVA'
public class Hello {
    public static void main(String[] args) {
        System.out.println("hello");
    }
}
JAVA
"$JAVAC" -d "$WORK" "$WORK/Hello.java" || exit 2

SNAP="$WORK/bench.vlxsnap"
NATIVE_BASE="cpu=true,telemetry=true,sampler=signal,interval=10ms,output=$SNAP"
AGENT="$ROOT/dist/vlx-agent.jar"

# Six cells (five distinct setups plus an A/A control). The third cell ("agent_no_boot")
# attaches the agents without touching bootstrap classes so agent load cost is separated
# from bootstrap instrumentation cost.
# The fourth cell ("instr_inactive") attaches -javaagent without -agentpath: ProbeNative
# detects no native agent so recording stays inactive while bytecode instrumentation
# remains in place ("instrumented, not recording").
# Rate limiting is disabled (maxeventspersecond=0). Otherwise warmup exhausts the
# per-second quota and the measured phase only exercises the cheap dropped-event path --
# measuring rate-limiter fast-bailout rather than probe recording. An earlier revision
# hit that trap and reported +80 ns vs +560 ns on identical code (a 7x discrepancy).
run_cost() {   # $1=config_name $2=empty|real
    case "$1" in
        bare | aa_control)
            "$JAVA" -cp "$WORK" BootProbeCostBench "$2" "$ROUNDS" 2>/dev/null ;;
        agent_no_boot)
            "$JAVA" -agentpath:"$LIB=$NATIVE_BASE" \
                    -javaagent:"$AGENT=probes=jdbc" \
                    -cp "$WORK" BootProbeCostBench "$2" "$ROUNDS" 2>/dev/null ;;
        instr_inactive)
            "$JAVA" -javaagent:"$AGENT=probes=files" \
                    -cp "$WORK" BootProbeCostBench "$2" "$ROUNDS" 2>/dev/null ;;
        instr_nostack)
            "$JAVA" -agentpath:"$LIB=$NATIVE_BASE,probestack=0" \
                    -javaagent:"$AGENT=probes=files,maxeventspersecond=0" \
                    -cp "$WORK" BootProbeCostBench "$2" "$ROUNDS" 2>/dev/null ;;
        instr_stack32)
            "$JAVA" -agentpath:"$LIB=$NATIVE_BASE,probestack=32" \
                    -javaagent:"$AGENT=probes=files,maxeventspersecond=0" \
                    -cp "$WORK" BootProbeCostBench "$2" "$ROUNDS" 2>/dev/null ;;
    esac
}

parse_ns() {
    sed -En -e 's/.*[^0-9.]([0-9]+(\.[0-9]+)?)[[:space:]]*(ns|nanoseconds?).*/\1/p' \
            -e 't' \
            -e 's/^([0-9]+(\.[0-9]+)?)[[:space:]]*(ns|nanoseconds?).*/\1/p'
}

CONFIGS=(bare aa_control agent_no_boot instr_inactive instr_nostack instr_stack32)
declare -a EMPTY_RESULTS REAL_RESULTS
for c in "${CONFIGS[@]}"; do EMPTY_RESULTS+=("") ; REAL_RESULTS+=(""); done

echo "1. Per-call instrumentation cost in ns (BootProbeCostBench, $ROUNDS rounds/mode, $FORKS interleaved forks)"
echo "   empty = read(buf,0,0) with no syscall (pure probe overhead); real = 4 KB page-cache read."
for ((f = 1; f <= FORKS; f++)); do
    printf '  Fork %d:' "$f"
    for i in "${!CONFIGS[@]}"; do
        # Run empty and real in separate JVMs; sharing one process caused a 7x skew (see run_cost note above).
        e="$(run_cost "${CONFIGS[$i]}" empty | parse_ns)"
        r="$(run_cost "${CONFIGS[$i]}" real | parse_ns)"
        [ -z "$e" ] && e="NaN"
        [ -z "$r" ] && r="NaN"
        EMPTY_RESULTS[$i]="${EMPTY_RESULTS[$i]} $e"
        REAL_RESULTS[$i]="${REAL_RESULTS[$i]} $r"
        printf ' %s=%s/%s' "${CONFIGS[$i]}" "$e" "$r"
    done
    printf '\n'
done

median() {
    printf '%s\n' $1 | grep -v NaN | sort -g \
        | awk '{a[NR]=$1} END{if(NR==0){print "NaN"}else if(NR%2){printf "%.1f", a[(NR+1)/2]}else{printf "%.1f",(a[NR/2]+a[NR/2+1])/2}}'
}

echo
printf '%-20s %14s %14s %14s %14s\n' Config "Empty Median" "vs Bare" "Real Median" "vs Bare"
EMPTY_BASE=""; REAL_BASE=""; EMPTY_AA=""; REAL_AA=""
for i in "${!CONFIGS[@]}"; do
    em="$(median "${EMPTY_RESULTS[$i]}")"
    rm_="$(median "${REAL_RESULTS[$i]}")"
    [ "$i" = 0 ] && EMPTY_BASE="$em" && REAL_BASE="$rm_"
    [ "$i" = 1 ] && EMPTY_AA="$em" && REAL_AA="$rm_"
    d1="$(awk -v a="$em" -v b="$EMPTY_BASE" 'BEGIN{if(b>0)printf "%+.1f ns",a-b; else print "--"}')"
    d2="$(awk -v a="$rm_" -v b="$REAL_BASE" 'BEGIN{if(b>0)printf "%+.1f ns",a-b; else print "--"}')"
    printf '%-20s %11s ns %14s %11s ns %14s\n' "${CONFIGS[$i]}" "$em" "$d1" "$rm_" "$d2"
done

NOISE_E="$(awk -v a="$EMPTY_AA" -v b="$EMPTY_BASE" 'BEGIN{if(b>0)printf "%.1f",(a>b?a-b:b-a); else print "0"}')"
NOISE_R="$(awk -v a="$REAL_AA" -v b="$REAL_BASE" 'BEGIN{if(b>0)printf "%.1f",(a>b?a-b:b-a); else print "0"}')"
echo
echo "  Noise floor (aa_control vs bare): empty ${NOISE_E} ns, real ${NOISE_R} ns."
echo "  Smaller deltas reflect machine jitter rather than instrumentation cost."

# ---------------- Startup Time ----------------
#
# Instrumenting the bootstrap layer causes the JVM to disable AppCDS for application
# classes ("Sharing is only supported for boot loader classes"). That penalty does not
# show up on hello-world; real applications with large archives pay more. The numbers
# measured here are a lower bound, not an upper bound.

echo
echo "2. Application startup-time increase (hello-world, median of $STARTUP_RUNS runs each)"
echo "   Compare bootstrap instrumentation against 'javaagent_only', not against bare:"
echo "   the native agent spends ~1 s on its own init/shutdown, which would mask tens of ms."

time_startup() {   # $1=config_name
    local t0 t1
    t0="$(python3 -c 'import time;print(time.time_ns())')"
    case "$1" in
        bare)
            "$JAVA" -cp "$WORK" Hello > /dev/null 2>&1 ;;
        javaagent_only)
            "$JAVA" -javaagent:"$AGENT=probes=jdbc" -cp "$WORK" Hello > /dev/null 2>&1 ;;
        javaagent_boot)
            "$JAVA" -javaagent:"$AGENT=probes=files:sockets:processes" \
                    -cp "$WORK" Hello > /dev/null 2>&1 ;;
        both_agents)
            "$JAVA" -agentpath:"$LIB=$NATIVE_BASE" \
                    -javaagent:"$AGENT=probes=files:sockets:processes" \
                    -cp "$WORK" Hello > /dev/null 2>&1 ;;
    esac
    t1="$(python3 -c 'import time;print(time.time_ns())')"
    awk -v a="$t0" -v b="$t1" 'BEGIN{printf "%.1f",(b-a)/1e6}'
}

STARTUP_CONFIGS=(bare javaagent_only javaagent_boot both_agents)
declare -a STARTUP_RESULTS
for c in "${STARTUP_CONFIGS[@]}"; do STARTUP_RESULTS+=(""); done
for ((f = 1; f <= STARTUP_RUNS; f++)); do
    for i in "${!STARTUP_CONFIGS[@]}"; do
        STARTUP_RESULTS[$i]="${STARTUP_RESULTS[$i]} $(time_startup "${STARTUP_CONFIGS[$i]}")"
    done
done

echo
printf '%-22s %14s %14s\n' Config Median "vs Prev Cell"
PREV=""
for i in "${!STARTUP_CONFIGS[@]}"; do
    med="$(median "${STARTUP_RESULTS[$i]}")"
    d="$(awk -v a="$med" -v b="$PREV" 'BEGIN{if(b>0)printf "%+.1f ms",a-b; else print "--"}')"
    printf '%-22s %11s ms %14s\n' "${STARTUP_CONFIGS[$i]}" "$med" "$d"
    PREV="$med"
done

echo
echo "  Bootstrap instrumentation disables AppCDS for application classes. Hello-world"
echo "  does not reflect archive-miss overhead on large applications; treat this as a lower bound."
