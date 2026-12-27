#!/usr/bin/env bash
#
# Wait until the machine becomes idle before running benchmarks.
#
# Practical motivation: when concurrent jobs push the 1-minute load average into
# the thirties, benchmark numbers are unusable. Rather than watching manually,
# this script polls every minute until the 1-minute load average stays below a
# threshold for N consecutive checks (a single low reading could be a brief dip),
# then launches the benchmark run.
#
# Usage:
#   ./vlx-bench/wait-quiet-and-run.sh <load-threshold> <consecutive-checks> <max-wait-minutes> [driver-args...]
#
# Example: wait until 1-min load stays below 3 for 5 consecutive minutes (up to 120 min), then run full profile
#   ./vlx-bench/wait-quiet-and-run.sh 3 5 120 --profile=full

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
THRESHOLD="${1:?First argument must be the load average threshold}"
STREAK_NEEDED="${2:?Second argument must be the required consecutive check count}"
MAX_WAIT_MINUTES="${3:?Third argument must be the maximum wait time in minutes}"
shift 3

streak=0
waited=0
while [ "$streak" -lt "$STREAK_NEEDED" ]; do
    load="$(uptime | sed 's/.*load averages*: *//' | awk '{print $1}' | tr -d ',')"
    if awk -v a="$load" -v b="$THRESHOLD" 'BEGIN{exit !(a<b)}'; then
        streak=$((streak + 1))
        echo "$(date '+%H:%M:%S') load $load is below ${THRESHOLD} (consecutive check $streak/$STREAK_NEEDED)"
    else
        [ "$streak" -gt 0 ] && echo "$(date '+%H:%M:%S') load $load rose above ${THRESHOLD}; resetting streak"
        streak=0
    fi
    [ "$streak" -ge "$STREAK_NEEDED" ] && break
    sleep 60
    waited=$((waited + 1))
    if [ "$waited" -ge "$MAX_WAIT_MINUTES" ]; then
        echo "Machine did not become idle within $MAX_WAIT_MINUTES minutes; aborting without running benchmarks." >&2
        exit 2
    fi
done

echo "Machine is idle; starting benchmark run"
exec "$HERE/run.sh" "$@"
