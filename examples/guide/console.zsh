#!/usr/bin/env zsh
# Launch the example web console: pick scenarios in the browser to profile with
# vlx or JProfiler, verify findings, and compare overhead.
#
# Usage: ./console.zsh          Start server and open http://127.0.0.1:19893 in a browser
#        ./console.zsh --open   Start server and automatically open the browser
#
# Ports: GUIDE_CONSOLE_PORT (default 19893); GUIDE_VIEWER_PORT (default 19894) is used
#        when opening snapshots in the vlx web UI.

emulate -L zsh
GUIDE_DIR=${0:A:h}
port=${GUIDE_CONSOLE_PORT:-19893}

if lsof -nP -iTCP:$port -sTCP:LISTEN >/dev/null 2>&1; then
  print "Port $port is already in use. The console may already be running: http://127.0.0.1:$port"
  exit 1
fi

if [[ ${1:-} == --open ]]; then
  ( for i in {1..40}; do
      curl -s -o /dev/null http://127.0.0.1:$port/api/env && { open http://127.0.0.1:$port/scenarios 2>/dev/null || xdg-open http://127.0.0.1:$port/scenarios; break }
      sleep 0.5
    done ) &!
fi

exec python3 $GUIDE_DIR/console/server.py
