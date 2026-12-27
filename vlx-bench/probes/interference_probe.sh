#!/usr/bin/env bash
# Verify whether the clean-subset filter rejects benchmark runs that actually suffered CPU contention.
#
# Approach: run a normal benchmark batch while periodically spawning busy-spin hog processes pinned
# to the **same CPU set**, alternating active and quiet intervals. Within the same cell, some forks
# collide with CPU contention and others do not; an effective filter should drop the contended runs
# and retain the quiet ones.
#
# Hog start/stop timestamps are recorded in hog-windows.txt (in /proc/uptime seconds, matching the
# uptime_seconds_before/after fields recorded per run in raw results) so runs can be labeled post hoc
# and compared against the filter's decisions.
#
# Usage (Linux):
#   ./interference_probe.sh --cpu-list=0-3 --hogs=4 --on=90 --off=90 --label=noise_test
#
# Environment variables: REPO (repository root), JAVA_HOME.

set -u

REPO=${REPO:-$HOME/bench-a4e5/repo}
CPU_LIST=0-3
HOGS=4
ON=90
OFF=90
LABEL=interference_$(date +%Y%m%d_%H%M)
FORKS=8
BENCH_ARGS=""

for arg in "$@"; do
  case "$arg" in
    --cpu-list=*) CPU_LIST=${arg#*=} ;;
    --hogs=*)     HOGS=${arg#*=} ;;
    --on=*)       ON=${arg#*=} ;;
    --off=*)      OFF=${arg#*=} ;;
    --label=*)    LABEL=${arg#*=} ;;
    --forks=*)    FORKS=${arg#*=} ;;
    --bench-args=*) BENCH_ARGS=${arg#*=} ;;
    *) echo "Unknown argument: $arg" >&2; exit 2 ;;
  esac
done

OUT="$REPO/vlx-bench/results/$LABEL"
mkdir -p "$OUT"
WINDOWS="$OUT/hog-windows.txt"
: >"$WINDOWS"

uptime_now() { awk '{print $1}' /proc/uptime; }

hog_pids=()
start_hogs() {
  for ((i = 0; i < HOGS; i++)); do
    taskset -c "$CPU_LIST" sh -c 'while :; do :; done' &
    hog_pids+=($!)
  done
  echo "on $(uptime_now)" >>"$WINDOWS"
}
stop_hogs() {
  for p in "${hog_pids[@]:-}"; do [ -n "$p" ] && kill -9 "$p" 2>/dev/null; done
  hog_pids=()
  echo "off $(uptime_now)" >>"$WINDOWS"
}

cycler() {
  while :; do
    sleep "$OFF"
    start_hogs
    sleep "$ON"
    stop_hogs
  done
}

cleanup() { stop_hogs 2>/dev/null; kill %1 2>/dev/null; }
trap cleanup EXIT

cycler &
cycler_pid=$!

echo "Hog cycle: quiet ${OFF}s, then $HOGS spin processes active for ${ON}s, repeating on CPUs $CPU_LIST"
echo "Result directory: $OUT"

# shellcheck disable=SC2086
python3 "$REPO/vlx-bench/driver/run_bench.py" \
  --workloads=cpu --configs=baseline,sample --forks="$FORKS" \
  --warmup=10 --measure=20 --target-ms=400 \
  --cpu-list="$CPU_LIST" --label="$LABEL" \
  --agent="$REPO/dist/libvlxagent.so" \
  --out-dir="$REPO/vlx-bench/results" $BENCH_ARGS
rc=$?

kill "$cycler_pid" 2>/dev/null
stop_hogs
echo "Hog on/off timestamps recorded in $WINDOWS"
exit $rc
