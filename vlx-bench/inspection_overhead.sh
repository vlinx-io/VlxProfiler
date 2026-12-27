#!/usr/bin/env bash
#
# Measure the overhead of the Inspections collection path: enabling heap.primitives=true
# adds a primitive-value callback pass during heap iteration and writes two extra
# sections (21 and 22) into the snapshot.
#
# Reported as two separate numbers because they affect completely different phases:
#
#   1. **Extra milliseconds during snapshot capture**. The application is paused while
#      walking the heap, so users of the profiled process feel this pause directly --
#      this is the primary overhead of interest.
#   2. **Extra milliseconds on the analysis server**. Opening the snapshot, reading
#      sections 21 and 22, and running the five Inspections. This runs in the analysis
#      process long after the target application has finished.
#
# Methodology matches the three rules in driver/run_bench.py:
#   1. Take the median across multiple runs, not the mean;
#   2. Interleave configurations rather than running in blocks so multi-minute machine
#      drift does not land entirely on a single configuration;
#   3. Include an A/A null control: two identical cells with heap.primitives disabled.
#      Their delta defines the current noise floor; smaller differences are ignored.
#
# Usage: ./vlx-bench/inspection_overhead.sh [rounds] [target]
#   target: inspection (default, ~200 MB heap) or bigheap (~1.5 GB heap).

set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
ROUNDS="${1:-5}"
TARGET="${2:-inspection}"
PORT="${VLX_INSPECT_BENCH_PORT:-19963}"

: "${JAVA_HOME:=/opt/homebrew/Cellar/openjdk@21/21.0.10/libexec/openjdk.jdk/Contents/Home}"
JAVA="$JAVA_HOME/bin/java"
JAVAC="$JAVA_HOME/bin/javac"
[ -x "$JAVA" ] || { echo "java not found; set JAVA_HOME and try again" >&2; exit 2; }

case "$(uname -s)" in
    Darwin) LIB="$ROOT/dist/libvlxagent.dylib" ;;
    *)      LIB="$ROOT/dist/libvlxagent.so" ;;
esac
[ -f "$LIB" ] || { echo "${LIB} not found; run ./build.sh native first" >&2; exit 2; }
[ -f "$ROOT/dist/vlx-server.jar" ] || { echo "dist/vlx-server.jar not found; run ./build.sh java first" >&2; exit 2; }

WORK="$HOME/Temp/vlx-inspection-bench"
rm -rf "$WORK"; mkdir -p "$WORK"

case "$TARGET" in
    inspection)
        "$JAVAC" -d "$WORK" "$ROOT/examples/InspectionDemo.java" || exit 2
        APP_ARGS=(-Xmx3g -cp "$WORK" InspectionDemo 2) ;;
    bigheap)
        "$JAVAC" -d "$WORK" "$ROOT/examples/BigHeapApp.java" || exit 2
        # 1 GB ballast + 400 arrays of length 5000 (~2 million reference edges)
        APP_ARGS=(-Xmx3g -cp "$WORK" BigHeapApp 1024 400 5000 200000 2 0) ;;
    *) echo "Unknown target: ${TARGET} (expected: inspection or bigheap)" >&2; exit 2 ;;
esac

# Three cells. off and off_b are identical runs whose expected delta is 0 (the noise floor).
CONFIGS=(off off_b on)

run_one() {   # $1=config_name $2=snapshot_path
    local opts="heap=true,cpu=false,telemetry=false,log=info,output=$2"
    [ "$1" = "on" ] && opts="heap=true,heap.primitives=true,cpu=false,telemetry=false,log=info,output=$2"
    rm -f "$2"
    "$JAVA" -agentpath:"$LIB=$opts" "${APP_ARGS[@]}" 2>&1
}

echo "Target: ${TARGET}, $ROUNDS interleaved rounds"
echo

declare -a DUMP_MS SNAP_KB
for c in "${CONFIGS[@]}"; do DUMP_MS+=(""); SNAP_KB+=(""); done

for ((r = 1; r <= ROUNDS; r++)); do
    printf 'Round %d:' "$r"
    for i in "${!CONFIGS[@]}"; do
        c="${CONFIGS[$i]}"
        snap="$WORK/$c.vlxsnap"
        out="$(run_one "$c" "$snap")"
        # The native agent logs the heap-walk elapsed time while the application is paused.
        ms="$(printf '%s' "$out" | sed -En 's/.*[Hh]eap (snapshot|dump|walk).*[^0-9.]([0-9]+)[[:space:]]*(ms|milliseconds?).*/\2/p' | tail -1)"
        [ -z "$ms" ] && ms="NaN"
        kb="$( [ -f "$snap" ] && echo $(( $(wc -c < "$snap") / 1024 )) || echo NaN )"
        DUMP_MS[$i]="${DUMP_MS[$i]} $ms"
        SNAP_KB[$i]="${SNAP_KB[$i]} $kb"
        printf ' %s=%sms' "$c" "$ms"
        # Retain the final round's snapshots for the analysis-server benchmark below.
        [ "$r" = "$ROUNDS" ] && cp -f "$snap" "$WORK/keep-$c.vlxsnap" 2>/dev/null
    done
    printf '\n'
done

median() {   # Read one number per line from stdin and print the median
    grep -v NaN | sort -g | awk '{a[NR]=$1} END{if(NR==0){print "NaN"}
        else if(NR%2){printf "%.1f", a[(NR+1)/2]} else {printf "%.1f",(a[NR/2]+a[NR/2+1])/2}}'
}

echo
echo "== 1. Snapshot Capture (heap walk while application is paused) =="
printf '%-8s %14s %14s %12s\n' Config "Walk Median" "Snapshot Size" "vs off"
OFF_MS=""; OFF_KB=""
for i in "${!CONFIGS[@]}"; do
    m="$(printf '%s\n' ${DUMP_MS[$i]} | median)"
    k="$(printf '%s\n' ${SNAP_KB[$i]} | median)"
    [ "$i" = 0 ] && { OFF_MS="$m"; OFF_KB="$k"; }
    rel="$(awk -v a="$m" -v b="$OFF_MS" 'BEGIN{if(b>0)printf "%+.1f%%",(a/b-1)*100; else print "--"}')"
    printf '%-8s %11s ms %11s KB %12s\n' "${CONFIGS[$i]}" "$m" "$k" "$rel"
done

AA_MS="$(printf '%s\n' ${DUMP_MS[1]} | median)"
NOISE="$(awk -v a="$AA_MS" -v b="$OFF_MS" 'BEGIN{if(b>0)printf "%.1f",((a>b)?(a/b-1):(b/a-1))*100; else print "0"}')"
echo
echo "Noise floor (A/A control off_b vs off): ${NOISE}%. Smaller differences are indistinguishable from noise."

echo
echo "== 2. Analysis Server (open snapshot + run five Inspections) =="
nohup "$JAVA" -jar "$ROOT/dist/vlx-server.jar" --port "$PORT" > "$WORK/server.log" 2>&1 &
SERVER_PID=$!
trap 'kill "$SERVER_PID" 2>/dev/null' EXIT
WAITED=0
until curl -s -m 2 -o /dev/null "http://127.0.0.1:$PORT/api/sessions" 2>/dev/null; do
    sleep 1; WAITED=$((WAITED+1))
    [ "$WAITED" -gt 30 ] && { echo "Server failed to start" >&2; tail -10 "$WORK/server.log"; exit 2; }
done

python3 "$HERE/driver/inspection_analysis_cost.py" \
    "http://127.0.0.1:$PORT" "$WORK/keep-off.vlxsnap" "$WORK/keep-off_b.vlxsnap" \
    "$WORK/keep-on.vlxsnap" "$ROUNDS"
