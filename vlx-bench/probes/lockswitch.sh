#!/usr/bin/env bash
# Isolate which agent toggle makes the lock workload faster: cpu-only, locks-only, or heavy monitors.
ROOT=/Users/vlinx/Projects/vlx-profiler/.claude/worktrees/agent-a16a5f6b02755c476
JAVA=/opt/homebrew/Cellar/openjdk@21/21.0.10/libexec/openjdk.jdk/Contents/Home/bin/java
CP="$ROOT/vlx-bench/build/classes"
LIB="$ROOT/dist/libvlxagent.dylib"
T=10
OPS=1475800
run() {
  local tag="$1"; shift
  local out
  out=$("$JAVA" "$@" -cp "$CP" io.vlx.bench.Bench --workload=lock \
    --ops=$OPS --warmup=4 --measure=6 --lock-threads=$T --config="$tag" \
    | python3 -c "import sys,json;d=json.load(sys.stdin);v=sorted(x/1e6 for x in d['measured_nanos']);print(' '.join(f'{x:.0f}' for x in v))")
  echo "  $tag: $out"
}
for f in 1 2; do
  echo "=== Round $f ==="
  run baseline
  run cpu-only    "-agentpath:$LIB=cpu=true,alloc=false,locks=false,telemetry=false,output=/tmp/vlxbench-probe/s.vlxsnap,log=warn"
  run locks-only  "-agentpath:$LIB=cpu=false,alloc=false,locks=true,telemetry=false,output=/tmp/vlxbench-probe/s.vlxsnap,log=warn"
  run heavy-mon   -XX:+UnlockExperimentalVMOptions -XX:LockingMode=0
done
