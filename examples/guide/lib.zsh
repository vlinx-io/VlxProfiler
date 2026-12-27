#!/usr/bin/env zsh
# Shared configuration for guide scripts: locate JDK, vlx, and JProfiler, and define
# per-scenario profiling parameters. Sourced by other scripts; not run directly.

emulate -L zsh 2>/dev/null
setopt err_return pipe_fail

GUIDE_DIR=${${(%):-%x}:A:h}
REPO_ROOT=${GUIDE_DIR:h:h}
DIST=$REPO_ROOT/dist
GUIDE_JAR=$GUIDE_DIR/target/guide-shop.jar
WORK=${GUIDE_WORK:-$HOME/Temp/vlx-guide}
APP_PORT=${GUIDE_PORT:-19890}
API_PORT=${GUIDE_API_PORT:-19891}

mkdir -p $WORK

info() { print -P "%F{cyan}==>%f $*" }
warn() { print -P "%F{yellow}Warning: %f$*" }
fail() { print -P "%F{red}Error: %f$*" >&2; exit 1 }

SCENARIOS=(cpu leak lock deadlock nplusone exceptions gc starvation all)

# Native vlx agent options per scenario. Output path is appended by the caller.
typeset -A VLX_OPTS
VLX_OPTS=(
  cpu        "cpu=true"
  leak       "cpu=true,heap=true"
  lock       "cpu=true,locks=true"
  deadlock   "cpu=true,locks=true,trigger=name=dump;on=timer;interval=3s;limit=3;do=threadDump()"
  nplusone   "cpu=true"
  exceptions "cpu=true,exceptions=true"
  gc         "cpu=true,alloc=true"
  starvation "cpu=true,trigger=name=dump;on=timer;interval=2s;limit=6;do=threadDump()"
  all        "cpu=true,alloc=true,locks=true,exceptions=true,heap=true,trigger=name=dump;on=timer;interval=3s;limit=6;do=threadDump()"
)

# Middleware probes for scenarios that need them, passed via the Java agent probes= option (colon-separated).
typeset -A VLX_PROBES
VLX_PROBES=(
  nplusone   "jdbc:http"
  all        "jdbc:http"
)

# JProfiler offline recording= values per scenario.
# JProfiler inline offline options do not include monitor recording; lock and deadlock use GUI attach.
typeset -A JP_RECORDING
JP_RECORDING=(
  cpu        "cpu"
  leak       "cpu:allocation"
  lock       ""
  deadlock   ""
  nplusone   "cpu:jdbc:http_server"
  exceptions "cpu:exception"
  gc         "cpu:allocation:gc"
  starvation "cpu"
  all        "cpu:allocation:jdbc:http_server:exception:gc"
)

# Per-scenario JVM flags. gc uses a small heap to trigger frequent GC; leak gets ample heap to avoid OOM mid-run.
typeset -A JVM_OPTS
JVM_OPTS=(
  leak "-Xmx1g"
  gc   "-Xmx128m"
)

check_scenario() {
  (( ${SCENARIOS[(Ie)$1]} )) || fail "Unknown scenario: $1. Available scenarios: ${(j:, :)SCENARIOS}"
}

# vlx signal-based sampling requires HotSpot. Machines often have OpenJ9 (IBM Semeru)
# installed as well, which /usr/libexec/java_home -v 21 may select, so inspect java.vm.name.
#
# Standard OpenJDK builds are preferred over GraalVM. Oracle GraalVM 21.0.10 combined with
# JProfiler 16.2 allocation recording crashes on startup when max heap is <= 256 MB (NPE in
# StringConcatFactory), whereas OpenJDK 21.0.10 runs cleanly with the same options. Because
# the gc scenario uses a 128 MB heap, skip GraalVM unless GUIDE_JAVA_HOME is explicitly set.
find_java() {
  local candidates=()
  if [[ -n ${GUIDE_JAVA_HOME:-} ]]; then
    candidates=($GUIDE_JAVA_HOME)
  else
    [[ -n ${JAVA_HOME:-} ]] && candidates+=$JAVA_HOME
    if [[ -x /usr/libexec/java_home ]]; then
      candidates+=(${(f)"$(/usr/libexec/java_home -V 2>&1 | grep -oE '/[^ ]+/Contents/Home')"})
    fi
    candidates+=(/usr/lib/jvm/*(N/) /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home(N/))
  fi
  local pass home props vm ver
  for pass in plain any; do
    for home in $candidates; do
      [[ -x $home/bin/java ]] || continue
      props=$($home/bin/java -XshowSettings:properties -version 2>&1)
      vm=$(grep -m1 'java.vm.name' <<< $props | sed 's/.*= //')
      ver=$(grep -m1 'java.specification.version' <<< $props | sed 's/.*= //')
      [[ $vm == *HotSpot* || $vm == "OpenJDK 64-Bit Server VM" ]] || continue
      (( ${ver%%.*} >= 21 )) || continue
      if [[ $pass == plain && -z ${GUIDE_JAVA_HOME:-} ]] && grep -q GraalVM <<< $props; then
        continue
      fi
      JAVA_HOME=$home
      JAVA=$home/bin/java
      export JAVA_HOME
      return 0
    done
  done
  fail "No HotSpot JDK 21+ found. Set GUIDE_JAVA_HOME to specify one."
}

find_agent_lib() {
  local f
  for f in $DIST/libvlxagent.dylib $DIST/libvlxagent.so $DIST/vlxagent.dll; do
    [[ -f $f ]] && { AGENT_LIB=$f; return 0 }
  done
  return 1
}

# Build vlx and/or the example app if either is missing.
ensure_built() {
  if ! find_agent_lib || [[ ! -f $DIST/vlx-agent.jar || ! -f $DIST/vlx-cli.jar || ! -f $DIST/vlx-server.jar ]]; then
    info "Building vlx (first build takes a few minutes)"
    (cd $REPO_ROOT && ./build.sh native && ./build.sh java) || fail "vlx build failed"
    find_agent_lib || fail "Build finished but agent native library was not found"
  fi
  if [[ ! -f $GUIDE_JAR ]]; then
    info "Building example application"
    (cd $GUIDE_DIR && mvn -q package) || fail "Example application build failed"
  fi
}

vlx() { $JAVA -jar $DIST/vlx-cli.jar "$@" }

# Locate JProfiler installation directory and agent library. Returns non-zero if not found.
find_jprofiler() {
  local home
  for home in ${JPROFILER_HOME:-} /Applications/JProfiler.app/Contents/Resources/app /opt/jprofiler16 $HOME/jprofiler16; do
    [[ -n $home && -d $home/bin ]] || continue
    local lib
    for lib in $home/bin/macos/libjprofilerti.jnilib $home/bin/linux-x64/libjprofilerti.so $home/bin/linux-aarch64/libjprofilerti.so; do
      if [[ -f $lib ]]; then
        JP_HOME=$home
        JP_LIB=$lib
        return 0
      fi
    done
  done
  return 1
}

# The example service binds to a fixed port. Fail fast if a previous run is still holding it.
check_port_free() {
  if lsof -nP -iTCP:$1 -sTCP:LISTEN >/dev/null 2>&1; then
    fail "Port $1 is already in use. A previous run may still be running, or set GUIDE_PORT to use another port."
  fi
}

# Extract steady-state throughput (second 10 to end) from load client output.
read_ops() {
  grep -m1 '^RESULT' $1 | grep -oE 'steadyOpsPerSec=[0-9.]+' | cut -d= -f2
}

# Start the service process with the given agent flags, run the load client, then shut down
# the service and wait for the snapshot to finish writing.
#
# Usage: run_scenario <log-prefix> <scenario> <seconds> [service JVM args ...]
# Env:   QUIET=1 suppresses progress output; HPROF=<path> writes a heap dump before exit.
# Output: sets CLIENT_LOG and SERVER_LOG to the corresponding log file paths.
# Returns 1 if the service fails to start, storing the reason in RUN_ERROR.
run_scenario() {
  local prefix=$1 scenario=$2 seconds=$3
  shift 3
  SERVER_LOG=$WORK/$prefix-server.log
  CLIENT_LOG=$WORK/$prefix-client.log
  local app_extra=()
  [[ -n ${HPROF:-} ]] && app_extra+=(--hprof $HPROF)

  check_port_free $APP_PORT
  $JAVA ${=JVM_OPTS[$scenario]:-} "$@" -jar $GUIDE_JAR --port $APP_PORT $app_extra > $SERVER_LOG 2>&1 &
  local server_pid=$!

  # Wait for the service to start listening. Early exit usually means invalid agent flags.
  local i
  for i in {1..240}; do
    lsof -nP -iTCP:$APP_PORT -sTCP:LISTEN >/dev/null 2>&1 && break
    if ! kill -0 $server_pid 2>/dev/null; then
      RUN_ERROR="Service process exited immediately after startup; see full log at $SERVER_LOG"
      return 1
    fi
    sleep 0.5
  done

  if [[ ${QUIET:-0} == 1 ]]; then
    $JAVA -cp $GUIDE_JAR guide.LoadClient --scenario $scenario --seconds $seconds \
      --port $APP_PORT --shutdown > $CLIENT_LOG 2>&1 || true
  else
    $JAVA -cp $GUIDE_JAR guide.LoadClient --scenario $scenario --seconds $seconds \
      --port $APP_PORT --shutdown 2>&1 | tee $CLIENT_LOG | grep --line-buffered -E '^(Scenario|Load|\[|RESULT)' || true
  fi

  # Give the service plenty of time to write snapshots and optional heap dumps on shutdown.
  for i in {1..360}; do
    kill -0 $server_pid 2>/dev/null || break
    sleep 0.5
  done
  if kill -0 $server_pid 2>/dev/null; then
    warn "Service did not exit within 180 seconds; sending SIGTERM"
    kill $server_pid 2>/dev/null || true
    sleep 5
  fi
  wait $server_pid 2>/dev/null || true
  return 0
}

# Start a temporary vlx-server, open a snapshot, and fetch JSON from the given API paths.
# Used for exception and deadlock views that do not have dedicated CLI exports.
api_get() {
  local snap=$1; shift
  local log=$WORK/api-server.log
  check_port_free $API_PORT
  $JAVA -Djava.net.preferIPv4Stack=true -jar $DIST/vlx-server.jar --port $API_PORT --no-browser > $log 2>&1 &
  local pid=$!
  local i
  for i in {1..60}; do
    curl -s -o /dev/null http://127.0.0.1:$API_PORT/api/sessions && break
    sleep 0.5
  done
  local sid
  sid=$(curl -s -X POST http://127.0.0.1:$API_PORT/api/sessions/open \
        -d "{\"path\":\"$snap\"}" | python3 -c 'import sys,json;print(json.load(sys.stdin)["id"])')
  local p
  for p in "$@"; do
    curl -s "http://127.0.0.1:$API_PORT/api/sessions/$sid/$p"
    print
  done
  kill $pid 2>/dev/null || true
  wait $pid 2>/dev/null || true
  return 0
}
