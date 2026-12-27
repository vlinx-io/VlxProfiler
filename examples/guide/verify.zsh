#!/usr/bin/env zsh
# Automated verification: profile each scenario with vlx-profiler and assert that analysis points
# to the planted defect. If JProfiler is installed, also run matching scenarios and verify that
# snapshots are produced.
#
# Usage: ./verify.zsh [scenario ...] [--seconds N]
# Examples: ./verify.zsh                   Run all scenarios, 25 s each (~8 min)
#           ./verify.zsh cpu nplusone
#
# Per-scenario assertions are defined in the case block below; exits 0 when all pass.

source ${0:A:h}/lib.zsh

seconds=25
chosen=()
while (( $# )); do
  case $1 in
    --seconds) seconds=$2; shift 2 ;;
    *) check_scenario $1; chosen+=$1; shift ;;
  esac
done
(( ${#chosen} )) || chosen=($SCENARIOS)

find_java
ensure_built

typeset -a rows
pass=0
failed=0

# Record one assertion outcome. First argument is 0 (fail) or 1 (pass).
record() {
  local ok=$1 scenario=$2 tool=$3 desc=$4
  if (( ok )); then
    rows+=("PASS  $scenario  $tool  $desc")
    (( pass++ )) || true
  else
    rows+=("FAIL  $scenario  $tool  $desc")
    (( failed++ )) || true
  fi
}

# Check whether output contains a fixed substring
has() { grep -qF -- "$2" <<< "$1" }

for s in $chosen; do
  snap=$WORK/verify-$s.vlxsnap
  rm -f $snap
  agent_args=("-agentpath:$AGENT_LIB=${VLX_OPTS[$s]},output=$snap")
  [[ -n ${VLX_PROBES[$s]:-} ]] && agent_args+=("-javaagent:$DIST/vlx-agent.jar=probes=${VLX_PROBES[$s]}")

  info "vlx: scenario $s, running for $seconds seconds"
  if ! QUIET=1 run_scenario verify-$s $s $seconds $agent_args; then
    record 0 $s vlx "Server startup ($RUN_ERROR)"
    continue
  fi
  if [[ ! -s $snap ]]; then
    record 0 $s vlx "Snapshot generated (see $SERVER_LOG)"
    continue
  fi
  record 1 $s vlx "Snapshot generated"

  case $s in
    cpu)
      out=$(vlx export $snap --view hotspots -n 6)
      if has "$out" "java.util.regex.Pattern"; then record 1 $s vlx "java.util.regex.Pattern appears in top 6 CPU Hot Spots"; else record 0 $s vlx "java.util.regex.Pattern appears in top 6 CPU Hot Spots"; fi
      out=$(vlx export $snap --view call-tree -n 0)
      if has "$out" "guide.PriceCalculator.total()"; then record 1 $s vlx "PriceCalculator.total appears in Call Tree"; else record 0 $s vlx "PriceCalculator.total appears in Call Tree"; fi
      ;;
    leak)
      logins=$(grep -m1 '^RESULT' $CLIENT_LOG | grep -oE 'completed=[0-9]+' | cut -d= -f2)
      sessions=$(vlx export $snap --view class-histogram -n 0 | awk -F, '$2=="guide.SessionCache$Session"{print $3}')
      ok=$(( ${sessions:-0} * 10 >= ${logins:-1} * 9 ))
      record $ok $s vlx "Heap SessionCache\$Session count (${sessions:-0}) >= 90% of logins (${logins:-?})"
      ;;
    lock)
      out=$(vlx diagnose $snap)
      if has "$out" "lock-contention/0"; then record 1 $s vlx "diagnose reports lock contention"; else record 0 $s vlx "diagnose reports lock contention"; fi
      if has "$out" "guide.Inventory.reserve()"; then record 1 $s vlx "Contended call site is Inventory.reserve"; else record 0 $s vlx "Contended call site is Inventory.reserve"; fi
      ;;
    deadlock)
      out=$(api_get $snap monitors/stats | python3 -c '
import sys, json
d = json.load(sys.stdin)
c = d.get("deadlocks") or []
ok = len(c) == 1 and len(c[0]["links"]) == 2 and all(l["monitorClass"] == "guide.TransferService$Account" for l in c[0]["links"])
print("ok" if ok else "bad")')
      if has "$out" "ok"; then record 1 $s vlx "Detected 1 deadlock cycle: 2 threads, 2 TransferService\$Account monitors"; else record 0 $s vlx "Detected 1 deadlock cycle: 2 threads, 2 TransferService\$Account monitors"; fi
      ;;
    nplusone)
      out=$(vlx diagnose $snap)
      if has "$out" "n-plus-one/0"; then record 1 $s vlx "diagnose reports N+1 query"; else record 0 $s vlx "diagnose reports N+1 query"; fi
      if has "$out" "select name from customer where id = ?"; then record 1 $s vlx "N+1 SQL matches per-row customer lookup"; else record 0 $s vlx "N+1 SQL matches per-row customer lookup"; fi
      if has "$out" "/orders/report"; then record 1 $s vlx "N+1 attributed to /orders/report endpoint"; else record 0 $s vlx "N+1 attributed to /orders/report endpoint"; fi
      ;;
    exceptions)
      out=$(api_get $snap exceptions | python3 -c '
import sys, json
d = json.load(sys.stdin)
s = (d.get("sites") or [{}])[0]
print("ok" if s.get("exceptionClass") == "java.lang.NumberFormatException" and s.get("throwSite") == "java.lang.Integer.parseInt" else "bad")')
      if has "$out" "ok"; then record 1 $s vlx "Top throw site is NumberFormatException from Integer.parseInt"; else record 0 $s vlx "Top throw site is NumberFormatException from Integer.parseInt"; fi
      ;;
    gc)
      out=$(vlx diagnose $snap)
      if has "$out" "gc-pressure/0"; then record 1 $s vlx "diagnose reports GC pressure"; else record 0 $s vlx "diagnose reports GC pressure"; fi
      ;;
    starvation)
      out=$(vlx diagnose $snap)
      if has "$out" "pool-starvation/0"; then record 1 $s vlx "diagnose reports thread-pool starvation"; else record 0 $s vlx "diagnose reports thread-pool starvation"; fi
      if has "$out" "order-pool"; then record 1 $s vlx "Starved pool is order-pool"; else record 0 $s vlx "Starved pool is order-pool"; fi
      ;;
    all)
      out=$(vlx diagnose $snap --heap)
      for c in lock-contention/0 n-plus-one/0 pool-starvation/0 leak-suspects/0; do
        if has "$out" "$c"; then record 1 $s vlx "diagnose --heap reports ${c%/0}"; else record 0 $s vlx "diagnose --heap reports ${c%/0}"; fi
      done
      ;;
  esac
done

if find_jprofiler; then
  for s in $chosen; do
    [[ -n ${JP_RECORDING[$s]} ]] || continue
    jps=$WORK/verify-$s.jps
    rm -f $jps
    info "JProfiler: scenario $s, running for $seconds seconds"
    if ! QUIET=1 run_scenario verify-jp-$s $s $seconds \
        "-agentpath:$JP_LIB=offline,snapshot=$jps,recording=${JP_RECORDING[$s]}"; then
      record 0 $s JProfiler "Server startup ($RUN_ERROR)"
      continue
    fi
    if [[ -s $jps ]]; then record 1 $s JProfiler ".jps snapshot generated"; else record 0 $s JProfiler ".jps snapshot generated"; fi
  done
  csv=$WORK/verify-jp-hotspots.csv
  if [[ -s $WORK/verify-cpu.jps ]] && $JP_HOME/bin/jpexport $WORK/verify-cpu.jps HotSpots $csv > $WORK/jpexport.log 2>&1; then
    if has "$(head -8 $csv)" "java.util.regex.Pattern"; then record 1 cpu JProfiler "java.util.regex.Pattern appears in top CPU Hot Spots"; else record 0 cpu JProfiler "java.util.regex.Pattern appears in top CPU Hot Spots"; fi
  else
    rows+=("SKIP  cpu  JProfiler  Verify Hot Spots content (jpexport failed, typically due to an invalid license; see $WORK/jpexport.log)")
  fi
else
  rows+=("SKIP  -  JProfiler  JProfiler installation not found")
fi

print
info "Verification results"
print -l $rows
print
info "Passed: $pass, Failed: $failed"
(( failed == 0 ))
