#!/usr/bin/env bash
# Run baseline only to inspect cross-fork dispersion for the same config at different thread counts.
ROOT=/Users/vlinx/Projects/vlx-profiler/.claude/worktrees/agent-a16a5f6b02755c476
JAVA=/opt/homebrew/Cellar/openjdk@21/21.0.10/libexec/openjdk.jdk/Contents/Home/bin/java
CP="$ROOT/vlx-bench/build/classes"
for T in 2 4; do
  OPS=$("$JAVA" -cp "$CP" io.vlx.bench.Bench --workload=lock --calibrate --target-ms=250 --align=$T --lock-threads=$T)
  echo "=== Thread count ${T}, ops=$OPS ==="
  for f in 1 2 3 4 5; do
    "$JAVA" -cp "$CP" io.vlx.bench.Bench --workload=lock --ops=$OPS --warmup=4 --measure=6 \
      --lock-threads=$T --config=baseline \
      | python3 -c "import sys,json;d=json.load(sys.stdin);v=sorted(x/1e6 for x in d['measured_nanos']);print('  fork'+'$f'+': '+' '.join(f'{x:.0f}' for x in v))"
  done
done
