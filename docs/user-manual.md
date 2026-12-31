# vlx-profiler User Manual

English | [简体中文](user-manual.zh-CN.md)

- Created: 2026-12-27 18:10

- Updated: 2026-12-31 15:52

- Applies to: `vlx-profiler` 1.0.0

---

## Table of Contents

1. [Architecture Overview](#1-architecture-overview)
2. [Installation & Building from Source](#2-installation--building-from-source)
3. [Starting the Analysis Server & Web UI](#3-starting-the-analysis-server--web-ui)
4. [Profiling at JVM Startup (`-agentpath` and `-javaagent`)](#4-profiling-at-jvm-startup--agentpath-and--javaagent)
5. [Attaching to Running JVMs (Local, SSH, Docker, Podman, Kubernetes)](#5-attaching-to-running-jvms-local-ssh-docker-podman-kubernetes)
6. [Live Sessions & MBean Browser](#6-live-sessions--mbean-browser)
7. [CPU Profiling: Sampling, Instrumentation, Call Tracer & Complexity Analysis](#7-cpu-profiling-sampling-instrumentation-call-tracer--complexity-analysis)
8. [Memory & Heap Analysis (Heap Walker, Mark Heap, Inspections & External Imports)](#8-memory--heap-analysis-heap-walker-mark-heap-inspections--external-imports)
9. [Threads, Virtual Threads, Locks, GC & Exceptions](#9-threads-virtual-threads-locks-gc--exceptions)
10. [Middleware Probes, Custom Probes & Request Tracing](#10-middleware-probes-custom-probes--request-tracing)
11. [Automated Triggers](#11-automated-triggers)
12. [CLI Reference, Automated Diagnosis, Snapshot Comparison & Scriptable Export](#12-cli-reference-automated-diagnosis-snapshot-comparison--scriptable-export)
13. [CI Performance Regression Gates (Maven & Gradle)](#13-ci-performance-regression-gates-maven--gradle)
14. [IDE Plugins (IntelliJ IDEA & VS Code) & MCP Server](#14-ide-plugins-intellij-idea--vs-code--mcp-server)
15. [Security, Retention Limits & Troubleshooting](#15-security-retention-limits--troubleshooting)

---

## 1. Architecture Overview

`vlx-profiler` separates low-overhead in-process data collection from heavy analysis:

- **Native JVMTI Agent (`libvlxagent.dylib` / `libvlxagent.so` / `vlxagent.dll`)**: Runs inside the target JVM. Handles CPU sampling (POSIX signal or JVMTI), allocation sampling, monitor contention, thread state polling, GC pause recording, telemetries, streaming disk-spilled heap dumps, triggers, snapshot writing (`.vlxsnap`), and live channel streaming.
- **Java Agent (`vlx-agent.jar`)**: Optional companion `-javaagent` required for middleware probes, bytecode instrumentation mode (`mode=instrument`), Call Tracer, Complexity Analysis, Request Tracing (`trace=true` / `asynctrace=...`), method-call triggers, and live MBean queries.
- **Analysis Server & Web UI (`vlx-server.jar` + `vlx-web/dist`)**: Hosts live agent sessions and offline `.vlxsnap` snapshots over HTTP + WebSocket (default `http://127.0.0.1:19870`), runs parallel Dominator Tree and heap graph analyses, and optionally serves the Model Context Protocol (`--mcp`).
- **Command-Line Tool (`vprof` / `vlx-cli.jar`)**: Headless workflow for inspecting snapshots, running `vprof diagnose`, comparing before/after snapshots, exporting CSV/XML/HTML/SVG/OTLP, converting HPROF/PHD/JFR files, and attaching to local or remote/container/Kubernetes JVMs.
- **CI & IDE Integrations**: Maven (`vlx-maven-plugin`) and Gradle (`vlx-gradle-plugin`) performance regression gates, plus IntelliJ IDEA (`vlx-idea-plugin`) and VS Code (`vlx-vscode-plugin`) plugins.

---

## 2. Installation & Building from Source

### 2.1 Using a Prebuilt Release Archive

Download the archive for your platform from [GitHub Releases](https://github.com/vlinx-io/VlxProfiler/releases) and extract it:

```bash
tar -xzf vlx-profiler-1.0.0-macos-arm64.tar.gz
cd vlx-profiler-1.0.0-macos-arm64
```

Verify the archive contents:

```bash
./vprof --help
java -jar ./vlx-server.jar --help
```

`vlx-server.jar` automatically locates the bundled `web/` frontend directory next to the JAR.

### 2.2 Building from Source

Prerequisites:

- **JDK 21** (required to build and run the analysis server, engine, and CLI; target JVMs profiled by the agent can run JDK 11+)
- **CMake 3.20+** and a **C++17 compiler** (Clang on macOS, GCC/Clang on Linux, MSVC 2022 on Windows)
- **Node 20+** and **pnpm 10.16+** (required by `vlx-web/pnpm-workspace.yaml`)

Build commands:

```bash
./build.sh          # Build native agent, all Java modules, and Web UI into dist/ and vlx-web/dist/
./build.sh native   # Build only the native JVMTI agent library
./build.sh java     # Build only Java modules and copy JARs + vprof launcher into dist/
./build.sh web      # Build only the React + TypeScript Web UI into vlx-web/dist/
./build.sh ide      # Build both IntelliJ IDEA and VS Code plugins
./build.sh idea     # Build IntelliJ IDEA plugin ZIP into dist/vlx-idea-plugin-1.0.0.zip
./build.sh vscode   # Compile VS Code extension into vlx-vscode-plugin/out/
```

On Windows, run `./build.sh` inside Cygwin, MSYS2, or Git Bash with Visual Studio 2022 ("Desktop development with C++"). See [docs/windows-build.md](windows-build.md) for MSVC environment details.

To run the full Java unit test suite:

```bash
mvn test
```

---

## 3. Starting the Analysis Server & Web UI

### 3.1 Server Command-Line Options

Start the server:

```bash
java -jar ./dist/vlx-server.jar
```

By default, `vlx-server` listens exclusively on IPv4 loopback:

- **HTTP + WebSocket UI/API**: `http://127.0.0.1:19870`
- **Live agent data channel**: `127.0.0.1:19871`

Common server flags:

| Flag | Default | Description |
|---|---|---|
| `--host <ip>` | `127.0.0.1` | HTTP/WebSocket bind address (IPv4 only; use `0.0.0.0` only when remote access is explicitly needed) |
| `--port <num>` | `19870` | HTTP/WebSocket port |
| `--agent-host <ip>` | `127.0.0.1` | Live agent channel bind address (kept on loopback by default for security) |
| `--agent-port <num>` | `19871` | Live agent ingestion port |
| `--agent-token <token>` | Auto-generated | Custom handshake token; by default a random token is written to a `0600` (POSIX) or owner-only ACL (Windows) file printed at startup |
| `--no-agent-channel` | Disabled | Disable the live agent listener (offline snapshot viewing only) |
| `--open <path>` | None | Pre-open a `.vlxsnap` snapshot file at startup |
| `--no-browser` | False | Do not auto-open the system browser |
| `--exit-on-stdin-eof` | False | Shut down cleanly when standard input closes (used by scripts and IDE plugins, especially on Windows) |
| `--debug` | False | Enable debug logging |
| `--mcp` | False | Start as an MCP JSON-RPC server over stdio instead of HTTP (see [docs/mcp.md](mcp.md)) |

Environment variables for logging:

- `VLX_LOG_LEVEL`: `DEBUG`, `INFO` (default), `WARN`, `ERROR`, or `OFF`.
- `VLX_LOG_FILE`: Optional path to append server logs in the same timestamped request-ID format as stdout.

### 3.2 Web UI Navigation & URL Map

Every view has its own shareable, bookmarkable URL that survives page reloads and browser back/forward navigation:

| Area | Route | Purpose |
|---|---|---|
| Sessions | `/` | Manage offline snapshots, upload `.vlxsnap` files, and open live sessions |
| Session Overview | `/s/:id` | Summary KPIs, recording metadata, and quick links |
| Live Control | `/s/:id/live` | Start/stop recording categories, live telemetry, heap dump, bookmarks, save snapshot |
| MBeans | `/s/:id/mbeans` | Live MBean tree, attribute viewer/editor, operation invoker (live sessions only) |
| Telemetries | `/s/:id/telemetry` | Heap, Non-Heap, GC, Threads, Classes, and CPU load charts |
| CPU Views | `/s/:id/cpu/tree`, `/s/:id/cpu/hotspots`, `/s/:id/cpu/flame`, `/s/:id/cpu/graph`, `/s/:id/cpu/outliers`, `/s/:id/cpu/filters` | Sampling Call Tree, Hot Spots, Canvas Flame Graph, Call Graph, Outliers, Method Filters |
| Call Tracer | `/s/:id/cpu/call-tracer`, `/s/:id/cpu/call-tracer/settings` | Per-invocation ordered method entry/exit timeline and recording controls |
| Complexity Analysis | `/s/:id/cpu/complexity`, `/s/:id/cpu/complexity/configs/new` | Input-size vs wall-clock scatter plots and empirical curve fitting |
| Instrumentation | `/s/:id/instrument` | Exact invocation counts and timings from `mode=instrument` |
| Memory & Allocation | `/s/:id/memory/tree`, `/s/:id/memory/hotspots` | Allocation Call Tree and Hot Spots |
| Heap Analysis | `/s/:id/heap/classes`, `/s/:id/heap/dominators`, `/s/:id/heap/walker`, `/s/:id/heap/leaks`, `/s/:id/inspections`, `/s/:id/heap/objects/:oid` | Class Histogram, Dominator Tree, Heap Walker step chain, Leak Suspects, Inspections, Object Inspector |
| Threads & Locks | `/s/:id/threads`, `/s/:id/threads/dumps`, `/s/:id/monitors` | Thread state timeline, Thread Dumps & diff, Monitor contention & Deadlock graph |
| Probes & Tracing | `/s/:id/probes`, `/s/:id/probes/grpc`, `/s/:id/probes/class-loading`, `/s/:id/trace` | Middleware probes, gRPC & Class Loading details, distributed Request Tracing |
| GC & Exceptions | `/s/:id/gc`, `/s/:id/exceptions` | Individual GC pause table and aggregated exception throw sites |
| Snapshot Comparison | `/compare`, `/compare/objects`, `/compare/hotspots`, `/compare/alloc-hotspots`, `/compare/tree`, `/compare/alloc-tree`, `/compare/probe-hotspots`, `/compare/probe-tree`, `/compare/telemetry` | Compare two snapshots (or 3+ snapshots for telemetry trends) |

---

## 4. Profiling at JVM Startup (`-agentpath` and `-javaagent`)

Startup attachment provides the widest JVMTI capability set (including monitor owner tracking, full exception callbacks, and startup class instrumentation).

### 4.1 Minimal Recording Example

```bash
# macOS: libvlxagent.dylib | Linux: libvlxagent.so | Windows: vlxagent.dll
java -agentpath:/path/to/dist/libvlxagent.dylib=cpu=true,alloc=true,locks=true,telemetry=true,heap=true,output=./app.vlxsnap \
     -jar your-app.jar
```

Add the Java agent when you need middleware probes, instrumentation mode, Call Tracer, Complexity Analysis, Request Tracing, or live MBeans:

```bash
java -agentpath:/path/to/dist/libvlxagent.dylib=cpu=true,alloc=true,telemetry=true,output=./app.vlxsnap \
     -javaagent:/path/to/dist/vlx-agent.jar=probes=jdbc:http:redis \
     -jar your-app.jar
```

### 4.2 Complete Native Agent Option Reference (`-agentpath:...=<k=v,...>`)

Options are comma-separated (`key=value`). Boolean options accept `true`/`1`/`yes`/`on` or `false`/`0`/`no`/`off`. Durations accept `ns`, `us`, `ms`, `s`, `m`, `h`. Sizes accept `k`/`kb`, `m`/`mb`, `g`/`gb`.

| Option | Default | Description |
|---|---|---|
| `output` / `snapshot` | None | Destination `.vlxsnap` path (required unless `server=` or a `saveSnapshot` trigger is configured) |
| `server` / `host` | None | Live analysis server address (`host:port` or hostname with `port=`) |
| `port` | `19871` | Live analysis server port |
| `token` | None | Handshake token; use `token=@/path/to/token-file` to read from a protected file instead of exposing it in `ps` |
| `mode` | `sample` | CPU recording mode: `sample` (default) or `instrument` |
| `instrfilter` | None | Instrumentation filter expression (e.g. `profiled:com.example;compact:org.springframework`), valid only with `mode=instrument` |
| `sampler` | `signal` (Linux/macOS), `jvmti` (Windows) | CPU sampler engine: `signal` (`async`) or `jvmti` |
| `cpu` | `true` | Enable CPU sampling |
| `interval` | `10ms` | CPU sampling interval (minimum `0.1ms`) |
| `maxdepth` | `128` (signal) / `256` (jvmti) | Maximum stack depth (up to `2048`) |
| `alloc` | `false` | Enable JVMTI sampled object allocation tracking |
| `allocinterval` | `512k` | Allocation sampling interval in bytes |
| `locks` / `monitors` | `false` | Enable monitor contention (blocked/waited) recording |
| `monitorowner` | `false` | Resolve owning thread on monitor contention events |
| `threadstates` | `true` | Enable thread state timeline polling |
| `threadstateinterval` | `100ms` | Thread state polling period (minimum `1ms`; `0` disables) |
| `telemetry` | `true` | Enable JVM telemetry channel recording |
| `telemetryinterval` | `1s` | Telemetry sampling period |
| `heap` | `false` | Capture a full heap snapshot on exit or when `duration` elapses |
| `heap.primitives` | `false` | Also capture array lengths, string hashes/lengths/samples, and collection sizes for Inspections |
| `probes` | `true` | Enable native recording for probe events emitted by `vlx-agent.jar` |
| `probestack` | `32` | Stack depth captured per probe event (`0` or `off` disables stack capture for lower overhead) |
| `exceptions` | `false` | Enable exception throw-site aggregation |
| `maxexceptionspersecond` | `10000` | Rate limit on exception callbacks (`0` unlimited) |
| `maxexceptionsites` | `4096` | Maximum distinct exception throw sites retained (`0` unlimited) |
| `vthreadmount` | `false` | Track virtual thread mount/unmount durations and attribute CPU samples to mounted virtual threads |
| `maxevents` | `10000000` | Bounded event table entry cap (`0` unlimited); trims oldest window when full |
| `maxeventbytes` | `256m` | Bounded event memory cap (`0` unlimited) |
| `maxvthreads` | `100000` | Maximum individually tracked virtual threads (`0` unlimited); overflow merges into one aggregate bucket |
| `duration` | `0` (until exit) | Stop recording and write snapshot after the specified duration (e.g. `60s`, `5m`) |
| `delay` | `0` | Delay before starting recording after JVM init |
| `buffer` | `4m` | Internal event buffer size (minimum `1m`) |
| `mbeanreadonly` / `mbeanro` | `false` | Reject MBean attribute writes and operation invocations on live sessions |
| `triggers` | None | Path to a YAML trigger configuration file |
| `trigger` | None | Inline trigger specification (repeatable; uses `;` between fields and `|` between actions) |
| `log` | `info` | Native agent log level (`debug`, `info`, `warn`, `error`, `off`) |

### 4.3 Java Agent Option Reference (`-javaagent:vlx-agent.jar=<k=v,...>`)

| Option | Default | Description |
|---|---|---|
| `probes` | All 13 default probes | Colon-separated probe allowlist, e.g. `probes=jdbc:http:redis:files` |
| `normalize` | `true` | Normalize SQL literals (`?`), URL IDs (`{}`), Redis key segments (`{}`), and file paths |
| `probefile` | None | Path to a YAML custom probe definition file |
| `probe` | None | Inline custom probe specification |
| `annotations` | None | Package prefixes to scan for `@Probe`-annotated custom probe methods |
| `maxprobeclasses` | `4096` | Upper bound on classes transformed by probe patterns |
| `classloading` | `false` | Enable the Class Loading duration & delegation probe |
| `classloadingcapacity` | `10000` | Bounded event cap for class-loading details |
| `classloadingprefix` | Empty | Optional class name prefix filter for class-loading details |
| `trace` | `false` | Enable cross-JVM Request Tracing (`traceparent` header extraction/injection) |
| `traceinject` | `on` (when `trace=true`) | Set to `off` to disable call-site request wrapping for OkHttp / `java.net.http` |
| `asynctrace` | `off` | Cross-thread context propagation mode (`off`, `callsite`, `all`; see [docs/request-tracing.md](request-tracing.md)) |
| `log` | `info` | Java agent log level |

---

## 5. Attaching to Running JVMs (Local, SSH, Docker, Podman, Kubernetes)

`vprof attach` loads the native agent (and optionally `vlx-agent.jar`) into an already running JVM with **nothing pre-installed on the target host, container, or Pod**.

### 5.1 Local Attach

```bash
# Record CPU + allocations + heap for 30 seconds and write ./vlx-12345.vlxsnap
./dist/vprof attach 12345 --duration 30s --alloc --heap

# Stream a live session to a running vlx-server
./dist/vprof attach 12345 --server 127.0.0.1:19871 --token-file /path/to/agent-token.txt

# Attach both native and Java agents (note --option vs --java-option separation)
./dist/vprof attach 12345 \
  --duration 30s \
  --option probes=true \
  --java-agent ./dist/vlx-agent.jar \
  --java-option probes=jdbc:http:grpc:grpcclient \
  --java-option trace=true
```

### 5.2 Remote SSH Attach (`--host`)

```bash
# Record 2 minutes on a remote Linux host and pull the snapshot back locally
./dist/vprof attach 1234 --host deploy@app-box --duration 2m --pull ./app.vlxsnap

# Live session over an automatic reverse SSH tunnel (ssh -R)
./dist/vprof attach 1234 --host deploy@app-box \
  --server 127.0.0.1:19871 \
  --token-file /path/to/agent-token.txt
```

### 5.3 Docker & Podman Attach (`--docker` / `--podman`)

Always pass the **in-container PID** (for example, `docker exec web-1 jps`), not the host PID:

```bash
# Offline capture and pull from Docker
./dist/vprof attach 1 --docker web-1 --duration 30s --alloc --pull ./web.vlxsnap

# Live session via automatic loopback relay over docker exec -i (no exposed ports needed)
./dist/vprof attach 1 --docker web-1 \
  --server 127.0.0.1:19871 \
  --token-file /path/to/agent-token.txt

# Podman (offline works on Podman 3+; live relay verified on Podman 4+)
./dist/vprof attach 1 --podman web-1 --duration 30s --pull ./web.vlxsnap
```

### 5.4 Kubernetes Pod Attach (`--pod`)

Requires `kubectl` access with `pods/exec` permission. Works even in minimal containers without `tar` (automatically falls back to binary `stdin`/`stdout` transfer over `kubectl exec`):

```bash
# Offline capture from a specific namespace and container
./dist/vprof attach 1 --pod orders-7f9 --namespace prod --container app \
  --duration 30s --pull ./orders.vlxsnap

# Live session via automatic loopback relay over kubectl exec -i
./dist/vprof attach 1 --pod orders-7f9 --namespace prod --container app \
  --server 127.0.0.1:19871 \
  --token-file /path/to/agent-token.txt
```

Stopping `vprof attach` (Ctrl+C or stdin EOF) closes the relay and cleans up temporary helpers while the target JVM keeps running uninterrupted. Ensure container memory limits leave headroom (~15%+) for the small attach helper and native library. See [docs/kubernetes.md](kubernetes.md) for full details.

### 5.5 Continuous Recording, Trigger Control & Agent-Less Heap Dump

```bash
# Attach for continuous recording until JVM exit
./dist/vprof enable 12345 --alloc --output ./continuous.vlxsnap

# List, start, stop, or trigger snapshot save on an attached JVM
./dist/vprof control 12345 list
./dist/vprof control 12345 save ./now.vlxsnap

# Capture an HPROF heap dump without loading the profiler agent
./dist/vprof dump 12345 -o ./heap.hprof
```

---

## 6. Live Sessions & MBean Browser

1. Start the server:
   ```bash
   java -jar ./dist/vlx-server.jar
   ```
   Copy the `Agent token file` path printed in the startup log.
2. Connect a target JVM at startup or via `vprof attach`:
   ```bash
   java -agentpath:./dist/libvlxagent.dylib=cpu=true,alloc=true,locks=true,server=127.0.0.1:19871,token=@<token-file> \
        -javaagent:./dist/vlx-agent.jar \
        -jar your-app.jar
   ```
3. Open `http://127.0.0.1:19870`, click the active **Live Session**, and use `/s/:id/live` to:
   - Toggle recording categories (only categories enabled at launch can be toggled due to JVMTI capability rules),
   - Watch real-time telemetry curves and dropped-event counters (bounded non-blocking outbound queue guarantees profiling never stalls application threads),
   - Trigger on-demand heap dumps, thread dumps, bookmarks, and save the current live buffer to a permanent `.vlxsnap` file.
4. Open `/s/:id/mbeans` to browse MBeans grouped by domain, inspect attributes, update writable attributes, or invoke operations with primitive/string arguments—all routed over the existing agent channel without opening a JMX port. Pass `mbeanreadonly=true` in production to lock MBeans to read-only inspection.

If the agent disconnects or the target JVM crashes, the session remains open in `vlx-server` so you can still inspect and save the captured evidence.

---

## 7. CPU Profiling: Sampling, Instrumentation, Call Tracer & Complexity Analysis

### 7.1 Sampling Mode (Default)

- **Linux / macOS**: Uses `sampler=signal` (`SIGPROF` + `AsyncGetCallTrace`) wrapped in a crash guard (`setjmp`/`longjmp` + Mach exception guard on macOS) and statically audited for zero allocation on the signal path (see [docs/zero-allocation-audit.md](zero-allocation-audit.md)).
- **Windows**: Uses `sampler=jvmti` (safepoint-based; surfaced honestly in the Sampling Quality banner).
- **Sampling Quality Bar**: Every CPU view displays actual coverage percentage and unwind failure counts. Failed stack walks emit explicit `vlx.Unwind.<reason>` pseudo-frames (e.g. `vlx.Unwind.unknownJavaState`, `vlx.Unwind.gcActive`, `vlx.Unwind.safepoint`) so missing samples are never silently hidden.
- **Views**:
  - **Call Tree** (`/s/:id/cpu/tree`): Top-down tree with thread filter, aggregation level (method / class / package), and Method Filters.
  - **Hot Spots** (`/s/:id/cpu/hotspots`): Bottom-up self-time ranking with backtraces.
  - **Flame Graph** (`/s/:id/cpu/flame`): High-FPS Canvas flame graph with Web Worker tree building, search, and zoom.
  - **Call Graph** (`/s/:id/cpu/graph`) & **Outliers** (`/s/:id/cpu/outliers`): Cross-method call relationships and tail-latency outlier coefficients.
  - **Method Filters** (`/s/:id/cpu/filters`): Ordered `profiled` / `compact` / `ignored` rules matching JProfiler evaluation semantics, serialized in the URL.

### 7.2 Instrumentation Mode (`mode=instrument`)

Use instrumentation when you need exact invocation counts and sub-millisecond timing for specific packages (always narrow scope with `instrfilter=`):

```bash
java -agentpath:./dist/libvlxagent.dylib=mode=instrument,instrfilter='profiled:com.example;compact:org.springframework',output=./instr.vlxsnap \
     -javaagent:./dist/vlx-agent.jar \
     -jar your-app.jar
```

Detect high-overhead trivial methods to exclude:

```bash
./dist/vprof instrument ./instr.vlxsnap -n 20
./dist/vprof instrument ./instr.vlxsnap --tune
```

See [docs/instrument-mode.md](instrument-mode.md) for compact folding semantics and overhead guidelines.

### 7.3 Call Tracer

Records individual ordered method entry/exit/exception events (including recursion and overloaded methods) with independent start/stop, clear, filtering, and bounded retention.

- **Web UI**: `/s/:id/cpu/call-tracer` and `/s/:id/cpu/call-tracer/settings`
- **CLI**: `vprof call-tracer <snapshot>` (supports filtering and machine-readable JSON export)
- **Full guide**: [docs/call-tracer.md](call-tracer.md)

### 7.4 Complexity Analysis

Pairs per-call extracted argument sizes `n` (numeric arguments, array/string lengths, collection sizes, or expressions) with wall-clock execution durations, then buckets and fits candidate empirical models (`O(1)`, `O(log n)`, `O(n)`, `O(n log n)`, `O(n^2)`, `O(n^3)`) with R-squared and error metrics.

- **Web UI**: `/s/:id/cpu/complexity` and `/s/:id/cpu/complexity/configs/new`
- **CLI**: `vprof complexity <snapshot> --json`
- **Full guide**: [docs/complexity.md](complexity.md)

---

## 8. Memory & Heap Analysis (Heap Walker, Mark Heap, Inspections & External Imports)

### 8.1 Allocation Sampling & Heap Snapshots

```bash
java -agentpath:./dist/libvlxagent.dylib=alloc=true,allocinterval=512k,heap=true,heap.primitives=true,output=./mem.vlxsnap \
     -jar your-app.jar
```

- `heap=true` streams object reference edges to a disk-spilled external merge sort (default native memory budget `64 MB`, configurable via `VLX_HEAP_SPILL_BUDGET`) so dumping multi-GB heaps does not OOM the target JVM.
- `heap.primitives=true` records array lengths, string hashes/samples, and collection sizes required by the Duplicate Strings, Empty Collections, and Sparse Arrays inspections.
- **Parallel Dominator Tree**: Computed across CPU cores with bit-identical results to single-threaded execution (see [docs/engine-parallelism.md](engine-parallelism.md)). For very large heaps, precompute and cache the dominator index once via `vprof analyze ./mem.vlxsnap`.

### 8.2 Heap Walker & Selection Step Chains (`/s/:id/heap/walker`)

Start from the Class Histogram (`/s/:id/heap/classes`), Dominator Tree (`/s/:id/heap/dominators`), Inspections (`/s/:id/inspections`), or Leak Suspects (`/s/:id/heap/leaks`) and narrow object sets step-by-step:

- Select instances, classes, retained objects, collection elements, class loader instances, or **new objects allocated since `markHeap`**;
- Inspect **Merged Outgoing References**, **Merged Incoming References**, **Merged Dominated References**, and **GC Root Paths**;
- Every step is stored in the `?steps=` URL query parameter so investigations can be bookmarked, refreshed, or shared directly.

### 8.3 Mark Heap (Tracking Newly Allocated Objects)

Use `markHeap` and `unmarkHeap` trigger actions to tag all live objects at point A and isolate objects allocated between A and B:

```bash
java -agentpath:./dist/libvlxagent.dylib=\
'trigger=name=mark;on=methodCall;method=com.example.BatchJob.start;do=markHeap',\
'trigger=name=capture;on=methodCall;method=com.example.BatchJob.finish;do=heapDump|saveSnapshot(./batch-new.vlxsnap)' \
     -javaagent:./dist/vlx-agent.jar -jar your-app.jar
```

Open `./batch-new.vlxsnap` in Heap Walker and select **Objects Allocated After Mark**.

### 8.4 Heap Inspections (`/s/:id/inspections`)

Built-in checks include:

- Duplicate Strings (requires `heap.primitives=true`)
- Empty Collections (requires `heap.primitives=true`)
- Sparse Arrays & Oversized Arrays
- Objects Retained by `ThreadLocal`
- Weakly/Softly Reachable Objects
- Duplicate Immutable Objects
- Uncollected / Grouped Class Loaders

### 8.5 Importing Existing HPROF, OpenJ9 PHD, and JFR Files

Convert existing recordings into `.vlxsnap` to analyze them with the full `vlx-profiler` Web UI, CLI, comparison engine, and `vprof diagnose`:

```bash
./dist/vprof convert ./heap.hprof -o ./heap.vlxsnap
./dist/vprof convert ./heap.phd -o ./openj9-heap.vlxsnap
./dist/vprof convert ./recording.jfr -o ./jfr.vlxsnap
```

See [docs/hprof-import.md](hprof-import.md) for details and option flags (`--oop-size`, `--no-class-refs`, `--no-orphan-roots`, `--sample-period-ms`).

---

## 9. Threads, Virtual Threads, Locks, GC & Exceptions

- **Thread Timeline & Thread Dumps** (`/s/:id/threads`, `/s/:id/threads/dumps`): View per-thread states (`Runnable`, `Waiting`, `Blocked`, `Net I/O`, `File I/O`, `Inactive`), group identical stacks, and diff two thread dumps side-by-side.
- **Virtual Threads**:
  - Enable `vthreadmount=true` to subscribe to HotSpot mount/unmount events, attribute mounted CPU samples to virtual threads instead of carrier threads, and measure mounted vs unmounted durations.
  - Inspect via CLI: `vprof vthreads <snapshot> --sort mounted` (or `cpu`, `unmounted`, `mounts`).
  - `maxvthreads=100000` bounds memory for high-churn virtual-thread workloads by folding overflow into a single aggregate bucket (`Virtual threads over limit (aggregated)`).
- **Monitors & Deadlocks** (`/s/:id/monitors`): Enable `locks=true,monitorowner=true` to record blocked/waited monitor events, lock usage statistics grouped by monitor/class/thread, and visual deadlock cycle graphs.
- **GC Activity** (`/s/:id/gc`): Records per-pause timestamps, durations, collector names, and pre/post-GC heap sizes (with automatic JVM uptime offset alignment).
- **Exceptions** (`/s/:id/exceptions`): Enable `exceptions=true` to aggregate thrown and uncaught exceptions by class and throw site (rate-limited by `maxexceptionspersecond` and `maxexceptionsites`).

---

## 10. Middleware Probes, Custom Probes & Request Tracing

### 10.1 Built-in Probes (19 Total)

**Enabled by default (13 probes)** when `-javaagent:vlx-agent.jar` is attached (zero overhead if the library is not on the classpath):

| Probe Name | Covered Libraries / Scope |
|---|---|
| `jdbc` | JDBC connections, prepared statements, SQL template normalization, connection leak tracking |
| `http` | Servlet / HTTP server requests split by normalized URL path |
| `httpclient` | Outbound HTTP clients (`HttpURLConnection`, `java.net.http.HttpClient`, Apache HttpClient 4/5, OkHttp) |
| `jpa` | JPA / Hibernate entity manager and session operations linked to underlying JDBC calls |
| `redis` | Jedis 2.x / 3.x / 4.x and Lettuce commands with key segment normalization |
| `mongodb` | MongoDB driver operations |
| `kafka` | Kafka producer and consumer operations |
| `grpc` / `grpcclient` | gRPC server & client unary and streaming calls, status codes, bidirectional message counts (`/s/:id/probes/grpc`) |
| `jms` | JMS producer and consumer operations |
| `cassandra` | DataStax Cassandra sync and async CQL execution & prepare calls |
| `webservices` | JAX-WS (Metro) SOAP client and server sync/async calls |
| `ai` | Spring AI and LangChain4j OpenAI clients (sync, async, streaming) + token usage accounting (prompts are never recorded) |

**Opt-in bootstrap probes (5 probes)** — must be explicitly named in `probes=` because they instrument JDK bootstrap classes via `vlx-agent-boot` (recommend `probestack=0` for high-frequency file/socket calls):

- `files`, `sockets`, `processes` (records executable name only, never CLI arguments), `jndi`, `rmi`

```bash
java -agentpath:./dist/libvlxagent.dylib=cpu=true,probestack=0,output=./io.vlxsnap \
     -javaagent:./dist/vlx-agent.jar=probes=files:sockets:processes \
     -jar your-app.jar
```

**Class Loading Probe** — enable via `-javaagent:vlx-agent.jar=classloading=true` to record first-time/cached/failed class load durations and class loader delegation hierarchy (`/s/:id/probes/class-loading`, `vprof probe-details`). See [docs/probe-details.md](probe-details.md).

### 10.2 Custom Probes

Add probes for proprietary RPC frameworks or internal libraries without changing agent code using:

- YAML definitions (`-javaagent:vlx-agent.jar=probefile=/path/to/probes.yaml`),
- Inline CLI definitions (`probe=...`), or
- `@Probe` compile-time annotations from `vlx-probe-api.jar` (`annotations=com.acme`).

See [docs/custom-probes.md](custom-probes.md) and `examples/acme/README.md`.

### 10.3 Request Tracing (Cross-Thread & Cross-JVM)

- **Cross-JVM (`trace=true`)**: Propagates standard W3C Trace Context (`traceparent`) across HTTP, gRPC, Kafka, and JMS—natively interoperable with OpenTelemetry.
- **Cross-Thread (`asynctrace=callsite` or `asynctrace=all`)**: Links tasks across platform threads, virtual threads, Executors / `CompletableFuture`, `java.util.Timer`, AWT/Swing, SWT (`Display.asyncExec` / `syncExec`), and Kotlin Coroutines (including suspend/resume wait durations).
- Correlate traces across two service snapshots in the Web UI (`/s/:id/trace`) or CLI:
  ```bash
  ./dist/vprof trace service-a.vlxsnap service-b.vlxsnap
  ```

See [docs/request-tracing.md](request-tracing.md) for overhead and configuration details.

---

## 11. Automated Triggers

Triggers let the agent capture evidence automatically in production without human interaction.

- **7 Conditions**: `jvmStart`, `jvmExit`, `timer`, `heapUsage`, `cpuLoad`, `oom`, `methodCall`
- **12 Actions**: `saveSnapshot`, `heapDump`, `markHeap`, `unmarkHeap`, `threadDump`, `monitorDump`, `startRecording`, `stopRecording`, `bookmark`, `sleep`, `print`, `printMethodCall`

Inline example (capture a heap snapshot once when heap usage exceeds 80%):

```bash
java -agentpath:./dist/libvlxagent.dylib=cpu=true,\
'trigger=name=heap-high;on=heapUsage>80%;interval=1s;limit=1;do=heapDump|saveSnapshot(./leak.vlxsnap)' \
     -jar your-app.jar
```

YAML file example (`triggers=/etc/vlx/triggers.yaml`):

```yaml
triggers:
  - name: high-heap-capture
    on: heapUsage>80%
    interval: 1s
    limit: 1
    cooldown: 60s
    do:
      - heapDump
      - saveSnapshot(/var/log/vlx/leak.vlxsnap)
```

See [docs/triggers.md](triggers.md) for the complete trigger grammar and recipes.

---

## 12. CLI Reference, Automated Diagnosis, Snapshot Comparison & Scriptable Export

### 12.1 Automated Diagnosis (`vprof diagnose`)

Runs lock contention, GC pressure, N+1 query, and thread-pool starvation detectors in one pass (add `--heap` for Leak Suspects and Heap Inspections):

```bash
./dist/vprof diagnose ./app.vlxsnap
./dist/vprof diagnose ./app.vlxsnap --heap
./dist/vprof diagnose ./app.vlxsnap --thresholds
./dist/vprof diagnose ./app.vlxsnap --set lock.minBlockedShare=0.10,nplusone.minCount=50
```

Each finding prints its exact decision threshold, concrete evidence, confidence level, and verification command.

### 12.2 Snapshot Comparison (`vprof compare`)

Compare two snapshots across CPU, allocations, heap objects, probes, or compare 3+ snapshots for telemetry trends:

```bash
./dist/vprof compare before.vlxsnap after.vlxsnap --view hotspots
./dist/vprof compare before.vlxsnap after.vlxsnap --view alloc-hotspots
./dist/vprof compare before.vlxsnap after.vlxsnap --view objects
./dist/vprof compare before.vlxsnap after.vlxsnap --view calltree --min 5ms
./dist/vprof compare before.vlxsnap after.vlxsnap --view probe-hotspots --probe jdbc
./dist/vprof compare before.vlxsnap after.vlxsnap --view probe-tree
./dist/vprof compare v1.vlxsnap v2.vlxsnap v3.vlxsnap --view telemetry --measure max
```

### 12.3 Scriptable Export (`vprof export`) & OTLP Profiles

Export views directly for CI artifacts or observability platforms without starting a server:

```bash
./dist/vprof export ./app.vlxsnap --view hotspots --format csv -o hotspots.csv
./dist/vprof export ./app.vlxsnap --view hotspots --format html -o hotspots.html
./dist/vprof export ./app.vlxsnap --view biggest-objects --format xml -o objects.xml
./dist/vprof export ./app.vlxsnap --view flame --format svg -o flame.svg
./dist/vprof export ./app.vlxsnap --view flame --format collapsed -o flame.txt
./dist/vprof export ./app.vlxsnap --view otlp -o profile.otlp.pb
```

Exit codes: `0` success, `1` invalid usage, `2` unreadable snapshot, `3` view has no data, `4` output write error. See [docs/cli-export.md](cli-export.md).

---

## 13. CI Performance Regression Gates (Maven & Gradle)

Capture a snapshot during your test suite and fail the build automatically when methods, probes, or telemetries regress beyond an explicit threshold.

### 13.1 Maven (`io.vlinx.profiler:vlx-maven-plugin:1.0.0`)

```xml
<plugin>
  <groupId>io.vlinx.profiler</groupId>
  <artifactId>vlx-maven-plugin</artifactId>
  <version>1.0.0</version>
  <configuration>
    <mode>instrument</mode>
    <instrumentFilter>profiled:com.example</instrumentFilter>
    <driftPercent>50</driftPercent>
    <rules>
      <rule>
        <method>com.example.PriceEngine.revalue</method>
        <metric>total</metric>
      </rule>
    </rules>
  </configuration>
  <executions>
    <execution><goals><goal>prepare-agent</goal></goals></execution>
    <execution><goals><goal>check</goal></goals></execution>
  </executions>
</plugin>
```

Workflow:

```bash
mvn test vlx:save-baseline   # Record and commit .vlx/baseline.vlxsnap alongside source code
mvn verify                   # Compare every build against the baseline; writes target/vlx/gate-report.json
```

### 13.2 Gradle (`io.vlinx.profiler:vlx-gradle-plugin:1.0.0`)

```groovy
buildscript {
    repositories { mavenLocal(); mavenCentral() }
    dependencies { classpath 'io.vlinx.profiler:vlx-gradle-plugin:1.0.0' }
}
apply plugin: 'io.vlinx.profiler'

vlxProfiler {
    mode = 'instrument'
    instrumentFilter = 'profiled:com.example'
    driftPercent = 50.0
    rule {
        it.method = 'com.example.PriceEngine.revalue'
        it.metric = 'total'
    }
}
```

Workflow:

```bash
gradle vlxSaveBaseline
gradle vlxCheck              # Also wired into `check` / `build`; writes build/vlx/gate-report.json
```

Set `VLX_AGENT_HOME=/path/to/dist` so the plugins locate the native agent and JARs when run outside the profiler checkout. See `examples/ci-gate/` for a complete dual Maven/Gradle example.

---

## 14. IDE Plugins (IntelliJ IDEA & VS Code) & MCP Server

### 14.1 IntelliJ IDEA Plugin

1. Build or download `vlx-idea-plugin-1.0.0.zip`.
2. Install via **Settings -> Plugins -> Gear icon -> Install Plugin from Disk...**.
3. Configure **Settings -> vlx Profiler** (or set `VLX_AGENT_HOME`).
4. Run **Run -> Profile Once with vlx** (`Ctrl+Alt+Shift+P`), inspect the bottom **vlx Hot Spots** tool window, double-click any method to jump to its declaration, or click **Open in Browser** to launch the full Web UI on `127.0.0.1:19882`.

### 14.2 VS Code Extension

1. Build `./build.sh vscode` and copy `vlx-vscode-plugin` into `~/.vscode/extensions/`.
2. Open the Command Palette and search `vlx`:
   - `vlx: Attach Agent on Next Launch`
   - `vlx: Copy Agent VM Arguments`
   - `vlx: Open Snapshot Hot Spots`
   - `vlx: Open Snapshot in Browser`
   - `vlx: Refresh Hot Spots`
3. Browse hot methods in the Explorer **vlx Hot Spots** view and click to jump directly to source declarations.

### 14.3 MCP Server for AI Agents

Start `vlx-server` in Model Context Protocol mode over stdio:

```bash
java -jar ./dist/vlx-server.jar --mcp
```

AI coding agents can open `.vlxsnap` snapshots, call `diagnose`, query hot spots, call trees, heap dominators, inspections, probes, and traces programmatically. See [docs/mcp.md](mcp.md) for client configuration examples.

---

## 15. Security, Retention Limits & Troubleshooting

### 15.1 Security Best Practices

- Keep `vlx-server` and `--agent-host` bound to `127.0.0.1`. For remote profiling, use `vprof attach --host` (reverse SSH tunnel) or container/Pod `exec -i` relays rather than exposing port `19871` on external interfaces.
- Always pass live tokens via `token=@<file>` or `--token-file` with `0600` (POSIX) or owner-only ACL (Windows) permissions.
- Pass `mbeanreadonly=true` on production targets when you only want read-only MBean inspection.
- See [SECURITY.md](../SECURITY.md) for vulnerability reporting.

### 15.2 Common Troubleshooting

| Symptom | Cause & Resolution |
|---|---|
| `Neither output= nor host= was specified` | Add `output=./app.vlxsnap`, `server=127.0.0.1:19871`, or a `saveSnapshot(...)` trigger. |
| `instrfilter= was specified without mode=instrument` | Add `mode=instrument` when using `instrfilter=`. |
| Recording toggle disabled in Live UI | The corresponding capability (`alloc=true`, `locks=true`, `exceptions=true`) was not enabled when the agent attached; restart/re-attach with that option enabled. |
| `vprof attach` fails inside a container with `Permission denied` or `AgentLoadException` | Either `/tmp` is mounted `noexec` (check target executable temp dir) or the container is near its cgroup memory limit (>85% used); raise the container memory limit or free headroom before attaching. |
| Low sampling coverage in Signal mode | Check the Sampling Quality bar in CPU views; add `-XX:+DebugNonSafepoints` or compare against `sampler=jvmti`. |
| Non-ASCII file paths fail on Linux/SSH/containers | Export `LANG=en_US.UTF-8` or `LANG=C.UTF-8` before launching the JVM or `vprof`. |

### 15.3 Reference Documentation Index

- [docs/http-api.md](http-api.md) — Complete HTTP & WebSocket API specification
- [docs/snapshot-format.md](snapshot-format.md) — `.vlxsnap` binary file layout
- [docs/live-protocol.md](live-protocol.md) — Agent-to-server live binary frame protocol
- [docs/wire-format.md](wire-format.md) — `VLXW` binary Call Tree / Flame Graph transfer format
- [docs/call-tracer.md](call-tracer.md) — Call Tracer usage & capacity model
- [docs/complexity.md](complexity.md) — Complexity Analysis configuration & statistical caveats
- [docs/instrument-mode.md](instrument-mode.md) — Instrumentation mode & compact folding
- [docs/custom-probes.md](custom-probes.md) — Custom probe YAML / CLI / `@Probe` API guide
- [docs/probe-details.md](probe-details.md) — gRPC & Class Loading probe semantics
- [docs/request-tracing.md](request-tracing.md) — Cross-thread & cross-JVM W3C Trace Context tracing
- [docs/triggers.md](triggers.md) — Trigger conditions, actions & YAML examples
- [docs/kubernetes.md](kubernetes.md) — Kubernetes Pod attach & verification cluster guide
- [docs/cli-export.md](cli-export.md) — Scriptable CSV / XML / HTML / SVG / OTLP exports
- [docs/hprof-import.md](hprof-import.md) — HPROF / PHD / JFR conversion details
- [docs/engine-parallelism.md](engine-parallelism.md) — Parallel Dominator Tree & Class Histogram design
- [docs/zero-allocation-audit.md](zero-allocation-audit.md) — Signal-handler async-signal-safety audit
- [docs/platform-notes.md](platform-notes.md) — macOS / Linux / Windows platform notes
- [docs/windows-build.md](windows-build.md) — MSVC native build guide on Windows
- [docs/mcp.md](mcp.md) — Model Context Protocol (MCP) server setup
