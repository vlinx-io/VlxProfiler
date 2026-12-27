#!/usr/bin/env zsh
# Capture the same scenario with JProfiler for side-by-side comparison with vlx.
#
# Usage: ./run-jprofiler.zsh <scenario> [seconds]
#
# Most scenarios use JProfiler config-free offline profiling and write a .jps snapshot on exit.
# The lock and deadlock scenarios require monitor recording, which is not available in JProfiler's
# inline offline options, so those scenarios launch the service for interactive GUI attach.
#
# Opening .jps snapshots requires a valid JProfiler license or evaluation license; the agent itself does not.

source ${0:A:h}/lib.zsh

scenario=${1:-}
seconds=${2:-30}
[[ -n $scenario ]] || { print "Usage: $0 <scenario> [seconds]\nScenarios: ${(j: :)SCENARIOS}"; exit 1 }
check_scenario $scenario

find_java
ensure_built
find_jprofiler || fail "JProfiler not found. Install it first or set JPROFILER_HOME to its installation directory."

# Corresponding views in the JProfiler GUI per scenario
typeset -A JP_VIEWS
JP_VIEWS=(
  cpu        "CPU views → Hot spots; then switch to Call tree and expand along PriceCalculator.total"
  leak       "Open jp-leak.hprof → Heap walker → Biggest objects; also check byte[] instance count in Classes"
  lock       "Monitors & locks → Locking history graph and Monitor usage statistics"
  deadlock   "Monitors & locks → Current locking graph; click the toolbar refresh button to take a monitor dump"
  nplusone   "Databases → JDBC → Hot spots; JEE & Probes → HTTP server grouped by endpoint"
  exceptions "JVM probes → Exceptions → Hot spots"
  gc         "JVM probes → Garbage collector → Garbage collections and GC summary"
  starvation "Threads → Thread history to inspect order-pool threads; then take a thread dump in Thread dumps"
  all        "Inspect the corresponding views listed for each individual scenario"
)

if [[ -z ${JP_RECORDING[$scenario]} ]]; then
  attach_seconds=${2:-600}
  info "Scenario $scenario requires JProfiler GUI attach. The issue will keep reproducing for $attach_seconds seconds."
  print
  print "  1. Open JProfiler and select Quick Attach on the start screen."
  print "  2. Select the process running guide-shop.jar (its PID is on the first line of the server log) and choose Sampling."
  print "  3. Enable Monitor recording in the Session Startup dialog."
  print "  4. Inspect: ${JP_VIEWS[$scenario]}"
  print
  run_scenario jp-$scenario $scenario $attach_seconds || { tail -20 $SERVER_LOG >&2; fail "$RUN_ERROR" }
  exit 0
fi

snap=$WORK/jp-$scenario.jps
rm -f $snap
[[ $scenario == leak ]] && HPROF=$WORK/jp-leak.hprof

agent="-agentpath:$JP_LIB=offline,snapshot=$snap,recording=${JP_RECORDING[$scenario]}"
info "Scenario $scenario, duration $seconds s, JDK: $JAVA_HOME"
info "Service agent flag: $agent"
run_scenario jp-$scenario $scenario $seconds $agent || { tail -20 $SERVER_LOG >&2; fail "$RUN_ERROR" }

[[ -s $snap ]] || fail "JProfiler snapshot was not generated; see server log at $SERVER_LOG"
[[ -n ${HPROF:-} ]] && info "Heap dump: $HPROF (open in JProfiler via File → Open Snapshot)"
info "Snapshot: $snap"

# jpexport requires a valid license. Print Hot Spots if export succeeds; otherwise prompt to open in the GUI.
csv=$WORK/jp-$scenario-hotspots.csv
if $JP_HOME/bin/jpexport $snap HotSpots $csv > $WORK/jpexport.log 2>&1 && [[ -s $csv ]]; then
  info "JProfiler CPU Hot Spots (top 12 rows)"
  head -13 $csv
else
  warn "jpexport did not produce output (commonly due to a missing or expired license); see $WORK/jpexport.log."
fi

print
info "Open in JProfiler: $snap"
info "Views: ${JP_VIEWS[$scenario]}"
