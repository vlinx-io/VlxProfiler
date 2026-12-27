#!/usr/bin/env zsh
# Profile a single scenario with vlx-profiler and print analysis results in the terminal.
#
# Usage: ./run-vlx.zsh <scenario> [seconds]
# Examples: ./run-vlx.zsh cpu
#           ./run-vlx.zsh nplusone 60

source ${0:A:h}/lib.zsh

scenario=${1:-}
seconds=${2:-30}
[[ -n $scenario ]] || { print "Usage: $0 <scenario> [seconds]\nScenarios: ${(j: :)SCENARIOS}"; exit 1 }
check_scenario $scenario

find_java
ensure_built

snap=$WORK/vlx-$scenario.vlxsnap
rm -f $snap

agent_args=("-agentpath:$AGENT_LIB=${VLX_OPTS[$scenario]},output=$snap")
if [[ -n ${VLX_PROBES[$scenario]:-} ]]; then
  agent_args+=("-javaagent:$DIST/vlx-agent.jar=probes=${VLX_PROBES[$scenario]}")
fi

info "Scenario $scenario, running for $seconds seconds, JDK: $JAVA_HOME"
info "Server agent arguments: ${agent_args[*]}"
run_scenario vlx-$scenario $scenario $seconds $agent_args || { tail -20 $SERVER_LOG >&2; fail "$RUN_ERROR" }

[[ -s $snap ]] || fail "No snapshot generated. See server log at $SERVER_LOG"
info "Snapshot: $snap"
print

case $scenario in
  cpu)
    info "CPU Hot Spots (sorted by self time)"
    vlx hotspots $snap -n 12
    ;;
  leak)
    info "Top memory consumers on the heap"
    vlx heap $snap -n 8
    ;;
  lock)
    info "Diagnostic findings"
    vlx diagnose $snap
    ;;
  deadlock)
    info "Deadlock detection"
    api_get $snap monitors/stats | python3 $GUIDE_DIR/tools/show.py deadlock
    info "Threads parked in TransferService in the last thread dump"
    vlx export $snap --view thread-dump --dump 2 -n 0 | grep -E '^rank|TransferService' || true
    ;;
  exceptions)
    info "Exception throw sites (sorted by count)"
    api_get $snap exceptions | python3 $GUIDE_DIR/tools/show.py exceptions
    ;;
  nplusone|gc|starvation)
    info "Diagnostic findings"
    vlx diagnose $snap
    ;;
  all)
    info "Diagnostic findings (including heap inspection)"
    vlx diagnose $snap --heap
    ;;
esac

print
info "Open in browser: java -jar $DIST/vlx-server.jar --open $snap"
