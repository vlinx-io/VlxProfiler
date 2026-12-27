#!/usr/bin/env zsh
# Compare how much vlx and JProfiler reduce throughput on the same machine under identical load.
#
# Usage: ./compare-overhead.zsh [scenario ...] [--rounds N] [--seconds N]
# Examples:
#   ./compare-overhead.zsh                      Compare cpu and nplusone, 3 rounds each (default)
#   ./compare-overhead.zsh cpu gc --rounds 5
#
# Method: interleave three configurations (baseline, vlx, JProfiler) round by round,
# taking the median steady-state throughput (from second 10 to the end). Interleaving
# distributes fluctuations in host load evenly across all three configurations.
#
# Both tools enable only the matching recording features for each scenario so the work
# compared is equivalent:
#   cpu         CPU sampling
#   nplusone    CPU sampling + JDBC and HTTP probes
#   exceptions  CPU sampling + exception recording
#   gc          CPU sampling + allocation recording
#
# Background load on this machine directly affects throughput. Numbers are comparable
# only across the three columns of the same run; do not mix results across machines or times.

source ${0:A:h}/lib.zsh

rounds=3
seconds=40
scenarios=()
while (( $# )); do
  case $1 in
    --rounds) rounds=$2; shift 2 ;;
    --seconds) seconds=$2; shift 2 ;;
    *) scenarios+=$1; shift ;;
  esac
done
(( ${#scenarios} )) || scenarios=(cpu nplusone)

typeset -A CMP_VLX CMP_PROBES CMP_JP
CMP_VLX=(cpu "cpu=true" nplusone "cpu=true" exceptions "cpu=true,exceptions=true" gc "cpu=true,alloc=true")
CMP_PROBES=(nplusone "jdbc:http")
CMP_JP=(cpu "cpu" nplusone "cpu:jdbc:http_server" exceptions "cpu:exception" gc "cpu:allocation")

for s in $scenarios; do
  [[ -n ${CMP_VLX[$s]:-} ]] || fail "Scenarios supported by overhead comparison: ${(j:, :)${(k)CMP_VLX}}"
done
(( seconds > 15 )) || fail "Duration must be at least 16 seconds: the first 10 seconds are warmup and excluded from throughput"

find_java
ensure_built
have_jp=0
find_jprofiler && have_jp=1 || warn "JProfiler not found; comparing baseline and vlx only."

info "JDK: $JAVA_HOME"
info "Current load: $(uptime | sed 's/.*load averages*: //') (the closer load is to the CPU core count, the less reliable the results)"
info "Total: ${#scenarios} scenarios x $rounds rounds x $(( 2 + have_jp )) configs, $seconds s each (~$(( ${#scenarios} * rounds * (2 + have_jp) * (seconds + 8) / 60 )) min)"

run_once() {
  local scenario=$1 config=$2 round=$3
  local agent=()
  case $config in
    vlx)
      agent+=("-agentpath:$AGENT_LIB=${CMP_VLX[$scenario]},output=$WORK/cmp.vlxsnap")
      [[ -n ${CMP_PROBES[$scenario]:-} ]] && agent+=("-javaagent:$DIST/vlx-agent.jar=probes=${CMP_PROBES[$scenario]}")
      ;;
    jprofiler)
      agent+=("-agentpath:$JP_LIB=offline,snapshot=$WORK/cmp.jps,recording=${CMP_JP[$scenario]}")
      ;;
  esac
  QUIET=1 run_scenario cmp-$scenario-$config-$round $scenario $seconds $agent || return 1
  read_ops $CLIENT_LOG
}

median() { print -l "$@" | sort -n | awk '{a[NR]=$1} END{ if (NR%2) print a[(NR+1)/2]; else print (a[NR/2]+a[NR/2+1])/2 }' }

stamp=$(date +%Y%m%d_%H%M)
report=$WORK/overhead-comparison_$stamp.md
{
  print "# vlx vs JProfiler Overhead Comparison"
  print
  print "Created: $(date '+%Y-%m-%d %H:%M')"
  print
  print -r -- "- JDK: $JAVA_HOME"
  print -r -- "- $rounds rounds per configuration, $seconds seconds per round, median steady-state throughput after 10 s warmup"
  print -r -- "- Load at start: $(uptime | sed 's/.*load averages*: //')"
  print
  print -r -- "| Scenario | Baseline (req/s) | vlx (req/s) | JProfiler (req/s) | vlx Overhead | JProfiler Overhead |"
  print -r -- "|---|---:|---:|---:|---:|---:|"
} > $report

configs=(baseline vlx)
(( have_jp )) && configs+=jprofiler

for s in $scenarios; do
  typeset -a r_baseline r_vlx r_jprofiler
  r_baseline=() r_vlx=() r_jprofiler=()
  for (( i = 1; i <= rounds; i++ )); do
    for c in $configs; do
      info "$s round $i/$rounds: $c"
      v=$(run_once $s $c $i | tail -1)
      [[ -n $v ]] || fail "$s / $c did not report throughput; see $WORK/cmp-$s-$c-$i-client.log"
      print "    steady-state throughput: $v req/s"
      eval "r_$c+=$v"
    done
  done
  b=$(median $r_baseline)
  x=$(median $r_vlx)
  j=$( (( have_jp )) && median $r_jprofiler || print "-")
  ox=$(awk -v b=$b -v x=$x 'BEGIN{printf "%.1f%%", (b-x)/b*100}')
  oj=$( (( have_jp )) && awk -v b=$b -v x=$j 'BEGIN{printf "%.1f%%", (b-x)/b*100}' || print "-")
  print -r -- "| $s | $b | $x | $j | $ox | $oj |" >> $report
done

rm -f $WORK/cmp.vlxsnap $WORK/cmp.jps
print
cat $report
print
info "Results saved to $report"
info "Overhead = (baseline throughput - profiled throughput) / baseline throughput. Negative values indicate differences within noise."
