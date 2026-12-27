#!/usr/bin/env bash
# Reproduce the benchmark cells that timed out and were force-killed, capturing thread stacks
# on the spot while the target process is hung.
#
# Background: 4 out of 160 cells in the Linux benchmark batch timed out and were discarded.
# Both measured_nanos and warmup_nanos were empty in the raw data for those four cells -- meaning
# the target JVM did not even finish a single warmup iteration and never wrote its JSON output.
# The driver previously hardcoded an explanation of "self-deadlock while writing snapshot on exit",
# which does not match because exit deadlocks happen after the JSON result is flushed to disk.
# Capturing stacks while the hang is live is the only way to see where it actually stalls.
#
# This script repeatedly runs the same benchmark command and moves to the next round whenever it
# finishes normally; if the process has not exited after --timeout, it captures the following
# before killing it:
#   1. /proc/<pid>/task/*  kernel state and wchan for each thread (no ptrace needed; captured first)
#   2. jstack               Java thread stacks (uses attach mechanism; available once the VM is up)
#   3. gdb thread apply all bt  native stacks (requires sudo when Yama ptrace_scope=1 blocks non-ancestors)
#
# Usage (run on Linux; override paths via environment variables as needed):
#   ./hang_probe.sh --workload=alloc --config=sample --ops=7911116 --rounds=150
#
# Environment variables: REPO (repository root, default $HOME/vlx-profiler), JAVA, CPU_LIST (default 4-7).

set -u

REPO=${REPO:-$HOME/vlx-profiler}
JAVA=${JAVA:-/usr/lib/jvm/java-21-openjdk-amd64/bin/java}
CPU_LIST=${CPU_LIST:-4-7}

WORKLOAD=alloc
CONFIG=sample
OPS=7911116
ROUNDS=150
WARMUP=15
MEASURE=30
TIMEOUT=114
EXTRA=""
OUT=""

for arg in "$@"; do
  case "$arg" in
    --workload=*) WORKLOAD=${arg#*=} ;;
    --config=*)   CONFIG=${arg#*=} ;;
    --ops=*)      OPS=${arg#*=} ;;
    --rounds=*)   ROUNDS=${arg#*=} ;;
    --warmup=*)   WARMUP=${arg#*=} ;;
    --measure=*)  MEASURE=${arg#*=} ;;
    --timeout=*)  TIMEOUT=${arg#*=} ;;
    --extra=*)    EXTRA=${arg#*=} ;;
    --out=*)      OUT=${arg#*=} ;;
    *) echo "Unknown argument: $arg" >&2; exit 2 ;;
  esac
done

case "$CONFIG" in
  baseline)     OPTS="" ;;
  sample)       OPTS="cpu=true,alloc=false,locks=false,telemetry=false,heap=false" ;;
  sample_alloc) OPTS="cpu=true,alloc=true,locks=false,telemetry=false,heap=false" ;;
  full)         OPTS="cpu=true,alloc=true,locks=true,telemetry=true,heap=false" ;;
  *) echo "Unknown config: $CONFIG" >&2; exit 2 ;;
esac

[ -f "$REPO/vlx-bench/build/classes/io/vlx/bench/Bench.class" ] || {
  echo "Missing $REPO/vlx-bench/build/classes/io/vlx/bench/Bench.class; run vlx-bench/build.sh first" >&2
  exit 2
}
[ "$CONFIG" = baseline ] || [ -f "$REPO/dist/libvlxagent.so" ] || {
  echo "Missing $REPO/dist/libvlxagent.so; run ./build.sh native first" >&2; exit 2
}

OUT=${OUT:-$REPO/vlx-bench/results/hang_probe_${WORKLOAD}_${CONFIG}_$(date +%Y%m%d_%H%M)}
mkdir -p "$OUT"
SCRATCH="$OUT/scratch"
mkdir -p "$SCRATCH"

echo "Probe output directory: $OUT"
echo "Workload $WORKLOAD  config $CONFIG  ops $OPS  rounds $ROUNDS  timeout ${TIMEOUT}s"

dump_state() {
  local pid=$1 round=$2 log=$3
  {
    echo "===== Round $round hung, pid=${pid}, $(date '+%F %T') ====="
    echo "--- /proc/$pid/status ---"
    grep -E 'State|Threads|VmRSS|SigBlk|SigIgn|SigCgt' "/proc/$pid/status" 2>/dev/null
    echo "--- Per-thread: tid comm state utime stime wchan ---"
    for t in /proc/"$pid"/task/*; do
      local tid comm st stat
      tid=$(basename "$t")
      comm=$(cat "$t/comm" 2>/dev/null)
      stat=$(cat "$t/stat" 2>/dev/null)
      # Field 3 of stat is state; fields 14/15 are utime/stime (in clock ticks)
      st=$(echo "$stat" | awk '{print $3, $14, $15}')
      echo "$tid $comm $st wchan=$(cat "$t/wchan" 2>/dev/null)"
    done
    echo "--- Sampling 2s to check whether CPU ticks are still advancing ---"
    local a b
    a=$(awk '{print $14+$15}' "/proc/$pid/stat" 2>/dev/null)
    sleep 2
    b=$(awk '{print $14+$15}' "/proc/$pid/stat" 2>/dev/null)
    echo "CPU ticks over 2s moved from $a to $b"
    echo "--- jstack ---"
    timeout 45 jstack -l "$pid" 2>&1 || echo "(jstack failed or timed out)"
    echo "--- gdb thread apply all bt ---"
    timeout 120 sudo -n gdb -p "$pid" -batch \
      -ex "set pagination off" -ex "thread apply all bt" 2>&1 || echo "(gdb failed or timed out)"
    echo "===== Capture complete, killing process ====="
  } >>"$log" 2>&1
}

hangs=0
for ((r = 1; r <= ROUNDS; r++)); do
  snap="$SCRATCH/probe.vlxsnap"
  json="$SCRATCH/probe.json"
  rm -f "$snap" "$json"
  agent=()
  if [ -n "$OPTS" ]; then
    agent=(-agentpath:"$REPO/dist/libvlxagent.so=$OPTS,output=$snap,log=warn")
  fi
  extra=()
  [ -n "$EXTRA" ] && read -r -a extra <<<"$EXTRA"

  start=$(date +%s.%N)
  setsid taskset -c "$CPU_LIST" "$JAVA" "${agent[@]}" \
    -cp "$REPO/vlx-bench/build/classes" io.vlx.bench.Bench \
    "--workload=$WORKLOAD" "--ops=$OPS" "--warmup=$WARMUP" "--measure=$MEASURE" \
    "--config=$CONFIG" --fork=0 "--out=$json" "--scratch-dir=$SCRATCH" \
    "${extra[@]}" >"$OUT/last-stdout.txt" 2>"$OUT/last-stderr.txt" &
  pid=$!

  waited=0
  while kill -0 "$pid" 2>/dev/null && [ "$waited" -lt "$TIMEOUT" ]; do
    sleep 1
    waited=$((waited + 1))
  done

  if kill -0 "$pid" 2>/dev/null; then
    hangs=$((hangs + 1))
    log="$OUT/hang-$(printf '%03d' "$r").txt"
    echo "Round $r hung (occurrence #$hangs), dumping stacks to $log"
    echo "Command: taskset -c $CPU_LIST $JAVA ${agent[*]} ... --workload=$WORKLOAD" >"$log"
    echo "JSON written: $([ -f "$json" ] && echo yes || echo no)" >>"$log"
    dump_state "$pid" "$r" "$log"
    kill -9 -"$pid" 2>/dev/null
    cp "$OUT/last-stderr.txt" "$OUT/hang-$(printf '%03d' "$r")-stderr.txt" 2>/dev/null
  else
    wait "$pid"
    rc=$?
    end=$(date +%s.%N)
    printf 'Round %d finished normally, exit code %d, elapsed %.1fs\n' \
      "$r" "$rc" "$(echo "$end - $start" | bc)"
    # Consecutive fast failures indicate a broken environment (e.g. classes removed); abort.
    if [ "$rc" -ne 0 ] && [ "$waited" -lt 5 ]; then
      quickfail=$((${quickfail:-0} + 1))
      if [ "$quickfail" -ge 3 ]; then
        echo "$quickfail consecutive fast failures; environment looks broken, stopping. Last stderr:" >&2
        head -20 "$OUT/last-stderr.txt" >&2
        exit 3
      fi
    else
      quickfail=0
    fi
  fi
done

echo "Completed $ROUNDS rounds, hung $hangs times. Diagnostics saved in $OUT"
