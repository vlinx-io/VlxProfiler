# vlx-profiler

English | [简体中文](README.zh-CN.md)

[![License](https://img.shields.io/badge/License-Apache%202.0-blue?style=flat-square)](LICENSE)

<p>
  <a href="https://github.com/vlinx-io/VelaTerm">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/vlinx-io/VelaTerm/main/docs/assets/badges/built-with-velaterm-dark.svg">
      <source media="(prefers-color-scheme: light)" srcset="https://raw.githubusercontent.com/vlinx-io/VelaTerm/main/docs/assets/badges/built-with-velaterm-light.svg">
      <img alt="Built with VelaTerm" src="https://raw.githubusercontent.com/vlinx-io/VelaTerm/main/docs/assets/badges/built-with-velaterm-dark.svg" width="196" height="44">
    </picture>
  </a>
</p>

An open-source JVM performance profiler with a browser-based UI, targeting JProfiler-class capabilities.

> This project is built with [VelaTerm](https://github.com/vlinx-io/VelaTerm).

**Documentation:** [User Manual](docs/user-manual.md) · [Getting Started Example](examples/guide/README.md) · [HTTP API](docs/http-api.md) · [Kubernetes Attach](docs/kubernetes.md) · [MCP Server](docs/mcp.md)

## Capabilities

- **CPU sampling**: Signal-driven stack sampling producing Call Tree, Hot Spots, and Flame Graph views.
- **Allocation sampling**: JVMTI sampled object allocation tracking attributed by call stack.
- **Heap snapshots**: Full heap object graph traversal with Dominator Tree and Retained Size computation to pinpoint memory consumers. Dominator Tree and class histogram calculations run in parallel across CPU cores with bit-identical results to single-threaded execution (see [docs/engine-parallelism.md](docs/engine-parallelism.md)).
- **Threads and locks**: Thread state timelines, lock contention profiling, and deadlock detection.
- **Telemetries**: Time-series charts for heap memory, GC activity, class loading, thread counts, and CPU load.
- **GC activity**: Per-pause timestamps, durations, collector names, and pre/post-collection heap occupancy.
- **Exceptions**: Aggregated by exception class and throw site to identify hot exception paths and uncaught exceptions. Disabled by default; see [docs/platform-notes.md](docs/platform-notes.md) for overhead details.
- **Middleware probes**: JDBC, HTTP server and client, JPA/Hibernate, Redis, MongoDB, Kafka, gRPC server and client, JMS, Cassandra, Web services (SOAP), and AI (LLM clients), grouped by normalized statement or command templates to show downstream calls beneath an endpoint or RPC method.
- **File, socket, process, JNDI, and RMI probes**: Instrument core JDK classes by appending a small runtime JAR to the bootstrap class path. Disabled by default and must be explicitly requested via `probes=`.
- **Custom probes**: Extend profiling to custom frameworks via configuration definitions or annotations without modifying the agent (see [docs/custom-probes.md](docs/custom-probes.md)).
- **Request tracing**: Correlate snapshots across processes using a shared trace ID, and link thread-pool tasks back to their originating request. Uses W3C Trace Context (`traceparent`) headers for native OpenTelemetry interoperability. Both switches are disabled by default (see [docs/request-tracing.md](docs/request-tracing.md)).
- **Inspections**: Built-in heap analyses surfacing oversized arrays, sparse arrays, objects retained by `ThreadLocal`, duplicate strings, empty collections, and uncollected class loaders.
- **Automated diagnostics**: `vlx diagnose` evaluates lock contention hotspots, GC pressure, N+1 queries, and thread-pool starvation in a single pass; add `--heap` to include Leak Suspects and heap Inspections. Every finding states its threshold and rationale, concrete evidence (SQL statement, endpoint, count, nanoseconds), and confidence level—explicitly reporting low confidence when sample volume is insufficient rather than fabricating a metric.
- **MCP server**: `java -jar vlx-server.jar --mcp` starts a Model Context Protocol server so AI agents can open snapshots, inspect findings, and drill down into root causes (see [docs/mcp.md](docs/mcp.md)).
- **Live sessions**: Agents connect to the analysis server for real-time profiling. All nine view categories share the same UI as offline snapshots, with live controls to toggle recording, capture heap dumps, add bookmarks, and save snapshots.
- **MBean browser**: Inspect MBean attributes and operations, update writable attributes, and invoke operations directly over the agent channel without opening a separate JMX port.
- **Snapshots**: On-demand capture, offline analysis, and two-snapshot comparison.
- **Call Tracer**: Records individual method entry/exit invocations with independent start/stop, clear, filtering, and bounded retention; live sessions, snapshots, and CLI share the exact same event model (see [docs/call-tracer.md](docs/call-tracer.md)).
- **Complexity analysis**: Versioned method configurations, argument size extraction, per-call wall-clock timing, server-side bucketing, and empirical curve fitting. Empirical fits do not prove asymptotic complexity (see [docs/complexity.md](docs/complexity.md)).
- **gRPC and class-loading details**: Full method names, direction, status, and bidirectional message counts; class loading first/cached/failed outcomes, loader delegation hierarchy, and actual load durations (see [docs/probe-details.md](docs/probe-details.md)).
- **Kubernetes attachment**: Bidirectional file transfer with or without `tar`, container selection, and live forwarding, supporting simultaneous native and Java agent attachment (see [docs/kubernetes.md](docs/kubernetes.md)).

## Architecture & Modules

| Module | Description |
|---|---|
| `vlx-agent-native` | C++ JVMTI agent running inside the target JVM; collects data without performing heavy analysis |
| `vlx-agent-boot` | Bootstrap class path layer enabling probe bytecode injected into JDK classes to remain visible to the bootstrap class loader |
| `vlx-agent-java` | Bytecode instrumentation and middleware probes |
| `vlx-probe-api` | Annotations for custom probes; compile-time dependency only, not required at runtime |
| `vlx-protocol` | Binary wire protocol between the agent and server |
| `vlx-snapshot` | Snapshot file format reader and writer |
| `vlx-engine` | Analysis engine: Call Tree aggregation, heap graph analysis, and snapshot comparison |
| `vlx-server` | Session management and HTTP/WebSocket server |
| `vlx-web` | Browser-based frontend UI |
| `vlx-cli` | Command-line interface |
| `vlx-gate` | CI performance regression gate engine: builds agent arguments, compares snapshots, and evaluates rules |
| `vlx-bench` | Profiling overhead benchmark harness; compiles with the main build and runs via `vlx-bench/run.sh` |
| `vlx-maven-plugin` | Maven plugin: captures a snapshot during tests and checks it against a baseline |
| `vlx-gradle-plugin` | Gradle plugin providing the same CI gate workflow |
| `vlx-idea-plugin` | IntelliJ IDEA plugin: one-click profiling on run configurations, Hot Spots view, and source navigation |
| `vlx-vscode-plugin` | VS Code extension providing the same IDE workflow |

The two IDE plugins are not built by Maven and are excluded from `<modules>`: the IntelliJ plugin uses Gradle and the VS Code extension uses npm. Keeping their toolchains outside `mvn test` avoids slowing down routine core builds.

## Ports

| Service | Port | Bind Address |
|---|---|---|
| `vlx-server` HTTP + WebSocket | 19870 | `127.0.0.1` |
| Agent data channel | 19871 | `127.0.0.1` |
| `vlx-web` dev server | 19872 | `127.0.0.1` |
| Custom probe example RPC service (`examples/acme`) | 18787+ | `127.0.0.1` |
| Middleware integration test containers (Redis / MongoDB / Kafka / Artemis) | 18781, 18782, 18793, 18794 | `127.0.0.1` |
| gRPC integration test target | 22180 | `127.0.0.1` |
| gRPC streaming example target (`examples/GrpcStreamDemo`) | 18810 | `127.0.0.1` |
| Bootstrap probe socket example (`examples/BootProbeDemo`) | 18797, 18798 | `127.0.0.1` |
| JNDI / RMI example registry (`examples/JndiRmiDemo`) | 18799 | `127.0.0.1` |
| Cassandra integration test container | 19875 | `127.0.0.1` |
| Web services SOAP example (`examples/webservice`) | 19876 | `127.0.0.1` |
| AI probe mock OpenAI service (`examples/AiDemo`) | 19877 | `127.0.0.1` |
| IDE-launched `vlx-server` (default shared by IntelliJ and VS Code) | 19882 | `127.0.0.1` |
| Getting-started demo order service (`examples/guide`) | 19890 | `127.0.0.1` |
| Getting-started temporary `vlx-server` (`examples/guide`) | 19891 | `127.0.0.1` |
| Getting-started web console (`examples/guide`) | 19893 | `127.0.0.1` |
| Getting-started console snapshot viewer `vlx-server` (`examples/guide`) | 19894 | `127.0.0.1` |

All local services bind to IPv4 only. Switch to `0.0.0.0` only when remote host access is explicitly required.

## Building

Requires JDK 21, CMake 3.20+, a C++17 compiler, Node 20+, and pnpm 10.16 or newer.
pnpm 10.16 is required because `vlx-web/pnpm-workspace.yaml` uses the `allowBuilds` field introduced in 10.16; older pnpm 9.x releases reject it during `pnpm install`.

```bash
./build.sh          # Build everything (core native, Java, and web)
./build.sh native   # Build native agent only
./build.sh java     # Build Java modules only
./build.sh web      # Build web frontend only
./build.sh ide      # Build both IDE plugins (IntelliJ and VS Code); excluded from default build
./build.sh idea     # Build IntelliJ plugin only
./build.sh vscode   # Build VS Code extension only
```

The three IDE targets are excluded from `./build.sh` by default because they pull dedicated toolchains (Gradle + IntelliJ Platform SDK for IntelliJ, TypeScript + extension types for VS Code) that are unrelated to most core changes.

On Windows, run the same commands inside Cygwin, MSYS2, or Git Bash. The native agent is compiled with MSVC: the script locates Visual Studio 2022 `vcvars64.bat` along with its bundled `cmake` and `ninja`, producing `dist\vlxagent.dll`. Installing the Visual Studio 2022 "Desktop development with C++" workload is sufficient; see [docs/windows-build.md](docs/windows-build.md) for details.

### Platform Verification Status

The table below records the most recent end-to-end verification runs rather than making broad support claims.

| Platform | Last Verified | Scope Verified | Environment |
|---|---|---|---|
| macOS ARM64 | 2026-10-18 | Full build + 1,425 unit tests + full integration suite (116 steps, 1,031 assertions passed; 0 skipped, 1 marked N/A for RMI) | macOS ARM64 (Apple Silicon, JDK 21) |
| Linux x86_64 | 2026-10-18 | Full build + 1,425 unit tests + full integration suite (116 steps, 1,021 assertions passed, including 10 real Kubernetes Pod scenarios; 3 marked N/A for RMI and headless browser) | Linux x86_64 (Ubuntu 22.04, OpenJDK 21, kind cluster) |
| Windows x64 | 2026-10-18 | Full build + 112 integration steps (944 assertions passed, including 10 real Kubernetes Pod scenarios; 18 marked N/A where Docker, `nm`, browser, or POSIX signal sampling do not apply) | Windows 10 x64 (MSVC 2022, Zulu JDK 21) |
| Linux aarch64 | 2026-10-18 | Full build + 1,425 unit tests + signal-path safety scan + high-churn new-thread signal sampling regression + `docker exec` attach (subset run) | Linux aarch64 (Ubuntu container, Temurin JDK 21) |

Additional end-to-end checks covered SSH remote attachment (offline and live), Docker/Podman attachment, and browser navigation across all 55 routes. Platform-specific details and historical notes are documented in [docs/platform-notes.md](docs/platform-notes.md), and Kubernetes verification details are in [docs/kubernetes.md](docs/kubernetes.md).

### Recent Capabilities and Known Limitations

| Capability | Entry Point | Verification |
|---|---|---|
| Call Tracer | `/s/:id/cpu/call-tracer`; `vlx call-tracer` | 43 assertions covering real JVM runs, reconnect, bounded capacity, GC, and overhead distribution across all 3 platforms |
| Complexity Analysis | `/s/:id/cpu/complexity`; `vlx complexity` | 159 assertions covering core behavior, extended real workloads, and independent numerical checks across all 3 platforms |
| gRPC & Class Loading Details | `/s/:id/probes/grpc`, `/s/:id/probes/class-loading`; `vlx probe-details` | Startup attach, dynamic attach, live controls, and save windows across all 3 platforms, plus real Kubernetes Pod probe verification |
| Coroutine Wait & SWT | `/s/:id/trace`; `vlx trace` | Coroutine lifecycle, parallel child coroutines, cancellation, dynamic attach, and real SWT Display scenarios across all 3 platforms |
| Kubernetes Attachment | `vlx attach --pod ...` | 10 real Pod scenarios (copy, offline capture, live recovery, server restart, target exit, auth, missing server, permission errors, production probes) across all 3 platforms |
| Web UI Routing | Dedicated URL per view | Deep-linking, reload, and browser history across 55 routes; responsive layout verified at 1440 / 1024 / 768 / 375 px widths with zero horizontal overflow |

Wait durations represent wall-clock intervals within the observation window, and residual wall-clock time is not actual CPU time; unmeasured and incomplete segments are surfaced separately.
Complexity results are empirical fits over finite observations and do not prove asymptotic complexity. Boundaries around complex MBean parameter types, runtime sampling interval adjustments, lock events on dynamic attach, and Windows JVMTI sampling bias are documented as-is without claiming 1:1 parity with JProfiler. No independent review was performed.

The native agent compresses snapshots with zlib. Linux and macOS link against the system library; when unavailable (as on Windows), CMake fetches and builds zlib from source automatically. For offline builds, place the zlib source tree locally and pass `-DFETCHCONTENT_SOURCE_DIR_VLXZLIB=<source-dir>` via `VLX_CMAKE_ARGS` when invoking `build.sh`.

## Quick Start

For complete step-by-step instructions covering installation, all native and Java agent flags, Web UI views, live sessions, remote and Kubernetes attach, triggers, CLI workflows, CI regression gates, IDE plugins, and troubleshooting, see the **[User Manual](docs/user-manual.md)**.

For a hands-on walkthrough, start with [examples/guide](examples/guide/README.md): a sample service containing eight known performance issues, step-by-step exercises, and a side-by-side comparison guide with JProfiler. Running `examples/guide/console.zsh` launches a web console to run scenarios, verify results, and compare overhead.

```bash
# Attach the agent at JVM startup
java -agentpath:./dist/libvlxagent.dylib=cpu=true,alloc=true,heap=true,output=/tmp/demo.vlxsnap -jar yourapp.jar

# Or dynamically attach to a running JVM
./dist/vlx attach <pid> --duration 30s --alloc --heap --output /tmp/demo.vlxsnap

# Inspect in the terminal
./dist/vlx info /tmp/demo.vlxsnap
./dist/vlx hotspots /tmp/demo.vlxsnap -n 20

# Start the web UI server and open http://127.0.0.1:19870
java -jar ./dist/vlx-server.jar
```

Agent options are comma-separated after `=` in `-agentpath:`. Common options include `cpu`, `alloc`, `locks`, `telemetry`, `heap`, `sampler`, `interval`, `duration`, `delay`, `output`, `host`, and `port`; see `vlx-agent-native/src/options.cpp` for the full list.

When capturing heap snapshots, adding `heap.primitives=true` records array lengths, string content hashes and lengths, and sizes of common collection classes. The duplicate-string and empty-collection Inspections rely on this metadata, and sparse-array detection becomes more accurate as well. It is disabled by default because it increases snapshot size (measured ~35% larger on string/collection-heavy benchmarks and ~2% on typical applications). Snapshots remain readable regardless of whether the flag is enabled.

### Middleware Probes

Probes use Java bytecode instrumentation and require `-javaagent`:

```bash
java -agentpath:./dist/libvlxagent.dylib=cpu=true,output=/tmp/demo.vlxsnap \
     -javaagent:./dist/vlx-agent.jar=probes=jdbc:http:redis \
     -jar yourapp.jar
```

Specify enabled probes as a colon-separated list after `probes=`: `jdbc`, `http` (HTTP server), `httpclient`, `jpa`, `redis`, `mongodb`, `kafka`, `grpc`, `grpcclient`, `jms`, `cassandra`, `webservices`, and `ai`. When omitted, all thirteen are enabled.

Five additional probes are **disabled by default** and must be named explicitly in `probes=`: `files` (file I/O), `sockets`, `processes`, `jndi`, and `rmi`.

```bash
java -agentpath:./dist/libvlxagent.dylib=cpu=true,probestack=0,output=/tmp/io.vlxsnap \
     -javaagent:./dist/vlx-agent.jar=probes=files:sockets:processes \
     -jar yourapp.jar
```

Unlike middleware probes, these five instrument core JDK classes (eight classes in total: `java.io.FileInputStream`, `sun.nio.ch.FileChannelImpl`, `sun.nio.ch.SocketChannelImpl`, `java.lang.ProcessBuilder`, `javax.naming.InitialContext`, `sun.rmi.server.UnicastRef`, and related I/O classes). Because JDK classes are loaded by the bootstrap class loader and cannot see regular agent classes, the agent appends a small runtime JAR to the bootstrap class path. This carries two trade-offs, so it is opt-in:

- Adds roughly 37 ms to JVM startup (measured on hello-world: 81 ms with `-javaagent` alone vs. 117 ms with the bootstrap layer), and disables AppCDS for application classes.
- **Cannot be unloaded** once appended: `appendToBootstrapClassLoaderSearch` is irreversible. Stopping collection flips an atomic guard so injected code collapses to a boolean check that the JIT can eliminate, but the transformed bytecode stays in place.

**Set `probestack=0` when using `files`, `sockets`, or `processes`.** The instrumented operations often take only a few hundred nanoseconds, whereas capturing a default 32-frame stack trace adds ~758 ns per event (vs. ~74 ns without stack capture). Omit stack capture when you only need to know which file or peer is slow; enable it when you need caller attribution.

The set of instrumentable JDK methods is strictly hardcoded in `BootstrapWhitelist` (20 methods at method-name + descriptor granularity) and cannot be widened via configuration or custom probes. This safeguard prevents re-entrant instrumentation of methods used by the guard itself (such as `ThreadLocal.get` or `AtomicLong.incrementAndGet`), which would otherwise spin a CPU core infinitely with no log output.

Descriptions are normalized by shape: random tokens and date segments in file paths become `{}` (`/tmp/upload8461930572841.tmp` -> `/tmp/upload{}.tmp`), remote endpoints retain their port while normalizing numeric host indices (`db-01.internal:5432` -> `db-{}.internal:5432`), and **subprocess probes record only the executable name—never command-line arguments**—to avoid leaking secrets or tokens. JNDI records the lookup name; RMI records `InterfaceName.methodName`.

#### Cassandra, Web Services, and AI

These three probes are enabled by default and do not require bootstrap injection because they instrument third-party libraries. If a library is absent from the class path, its classes never load and the probe incurs zero overhead.

**Cassandra** instruments `CqlRequestSyncProcessor.process` rather than `CqlSession.execute`. Internally, the driver delegates synchronously by obtaining a `CompletionStage` from the async processor and waiting via `getUninterruptibly` inside `process`, so instrumenting higher layers misses the actual wait. CQL normalization is handled separately from SQL because unquoted UUID primary keys in CQL would otherwise fracture into distinct templates. Statement preparation is tracked as its own event type since preparing a query in Cassandra is a full network round-trip. Async calls (`executeAsync`) and pagination fetches are not captured.

**Web services** targets JAX-WS SOAP via Metro (`jaxws-rt`) on both sides: the client instruments `SEIStub.invoke` (measuring serialization + round-trip + deserialization, described as `InterfaceName.methodName`), and the server instruments `SEIInvokerTube.processRequest` (measuring XML decoding + business method + XML encoding, described by the WSDL operation name). Server-side capture intentionally wraps XML processing because SOAP latency often lives in XML serialization rather than business logic. Async calls and `Dispatch` invocations without generated interfaces are not captured.

**AI** instruments the OpenAI clients in Spring AI and LangChain4j across sync, async, and streaming shapes, describing each call by action and model (for example `chat gpt-4o-mini` or `stream gpt-4o-mini`). **Prompt text is never recorded in snapshots**, following the same privacy boundary as subprocess arguments.

The AI probe also tracks token counts so slow model responses can be distinguished from long generations. Because token usage is only known once the response returns (outside standard exit-hook return values), an auxiliary hook on `ChatResponseMetadata.Builder.usage` accumulates totals and writes them to snapshot metadata at process exit:

```
probe.<probe-id>.tokens.calls        Number of calls reporting usage
probe.<probe-id>.tokens.prompt       Total prompt tokens
probe.<probe-id>.tokens.completion   Total completion tokens
probe.<probe-id>.tokens.total        Total tokens
```

Each streaming call is recorded as a single event covering the full duration from request dispatch to stream completion, with chunk, completion, and error counts written under `probe.<probe-id>.stream.*` in metadata.

Spring AI streaming is a special case: it returns a reactive `Flux` whose emissions and completion happen inside caller subscribers rather than a single library boundary. The probe wraps the returned `Flux` with reporting callbacks while preserving elements, ordering, errors, and backpressure, falling back to the original stream if wrapping fails. This is the second place in the agent that modifies an application object (the other being `traceparent` header injection).

Descriptions are normalized by default: SQL literals become `?`, path IDs become `{}`, and colon-delimited Redis keys replace numeric and UUID segments with `{}`. On a 10-second Redis benchmark, normalization reduces 12,203 raw keys to 10 templates. Pass `normalize=false` when debugging normalization itself.

### Live Session

Pass `server` and `token` when attaching the agent to stream profiling data to `vlx-server` in real time:

```bash
# Start the analysis server; startup logs print the token file path
java -jar dist/vlx-server.jar

# Attach the agent with server address and token file
java -agentpath:./dist/libvlxagent.dylib=cpu=true,alloc=true,\
server=127.0.0.1:19871,token=@<token-file-path> -jar yourapp.jar
```

Server logs default to stdout. Set `VLX_LOG_LEVEL` to `DEBUG`, `INFO`, `WARN`, `ERROR`, or `OFF` (default `INFO`), and optionally set `VLX_LOG_FILE` to append structured logs (including request IDs) to a file using the same format.

Live streaming of extended exception, Control Object, instrumentation, tracing, and heap field data requires matching agent and server versions; older servers ignore unrecognized extension frames. Offline snapshot compatibility is unchanged.

Connected JVMs appear in the session list labeled **Live Session**. Opening one lands on the **Live** view with recording toggles, real-time telemetry charts, and a button to save the current state as a snapshot. CPU Call Tree, Hot Spots, class histogram, and other views work identically on live data.

| Option | Description |
|---|---|
| `server` | Analysis server address in `host:port` form. Omit for purely offline capture |
| `token` | Handshake token. Use `token=@/path/to/file` to read from a file so the token does not appear in `ps` output |

**Connection failures never impact the target JVM.** If the server is down, misconfigured, or disconnected mid-run, the agent continues local recording and writes its snapshot on exit while reconnecting with backoff on a dedicated background thread; application threads are never involved in networking or serialization.

**Bounded queue, drop-on-full, never block.** The outbound queue has a fixed capacity and drops the oldest entries when full, reporting drop counts in heartbeats so the UI reflects gaps instead of stalling the application on a slow socket.

**Capabilities not enabled at startup cannot be turned on dynamically.** Only categories whose JVMTI hooks were installed at startup can be toggled live; without `alloc=true`, the **Allocation Sampling** toggle appears disabled with a tooltip naming the missing startup option.

**Sessions stay open after agent disconnect.** Collected data remains inspectable and savable as a snapshot; only live control commands become unavailable—preserving data right up to an application crash.

On Windows (which lacks `SIGTERM`), terminating a process forcefully skips shutdown hooks and leaves token files behind. Programmatic launchers (such as IDE plugins or scripts) can pass `--exit-on-stdin-eof` so the server shuts down cleanly when stdin closes.

See [docs/http-api.md](docs/http-api.md) Section 6 for the HTTP API and wire framing details.

### MBean Browser

Live sessions include an **MBeans** view showing a domain-grouped tree where you can inspect attributes and operations, modify writable attributes, and invoke zero-argument operations.

**Runs over the existing agent channel without opening a JMX port.** The agent queries the in-process `MBeanServer` directly, avoiding startup flag changes or exposing extra container ports.

Because MBean queries run on the Java side of the agent, attach `-javaagent` alongside `-agentpath`:

```bash
java -agentpath:./dist/libvlxagent.dylib=cpu=true,server=127.0.0.1:19871,token=@<token-file-path> \
     -javaagent:./dist/vlx-agent.jar -jar yourapp.jar
```

**Mutations affect the running JVM**, so three safeguards apply: a UI confirmation dialog, `POST`-only mutation endpoints, and a `mbeanreadonly=true` agent flag that rejects all writes and invocations while allowing reads (recommended for production observation).

The MBeans tab is hidden for offline snapshots because MBeans represent live runtime state.

### Attaching to Remote Hosts and Containers

`vlx attach` can target a JVM on a remote host, in a container, or inside a Kubernetes Pod:

```bash
# Remote host over SSH: profile for 2 minutes and pull the snapshot back
vlx attach --host deploy@box --pid 1234 --duration 2m --pull

# Docker container (use the in-container PID, e.g. via `docker exec web-1 jps`)
vlx attach --docker web-1 --pid 1 --pull ./web.vlxsnap

# Kubernetes Pod
vlx attach --pod orders-7f9 --namespace prod --pid 1 --pull

# Live session on a remote host (vlx sets up an SSH reverse tunnel automatically)
vlx attach --host deploy@box --pid 1234 --server 127.0.0.1:19871 --token-file <token-file-path>
```

When loading a Java agent simultaneously, pass native and Java options separately: repeat `--option KEY=value` for native options and `--java-option KEY=value` (together with `--java-agent <local-jar>`) for Java options. Java-side flags such as `trace`, `traceinject`, and gRPC probe settings must use `--java-option`, not native options. Server endpoints and credentials continue to use `--server` and `--token-file`.

**Nothing needs to be pre-installed on the target.** The native library, optional Java agent JAR, and attach helper are uploaded on demand. Helpers and credentials are cleaned up promptly; the native library and Java JAR remain in place while the target JVM is alive and are removed once the target PID is confirmed exited. Attachment invokes the target JVM's own `java` binary (resolved from `/proc/<pid>/exe`) so multi-JDK images always match the running VM.

Before attaching, `vlx` probes the target OS, architecture, JVM binary, a writable *and* executable temporary directory, and the target process user rather than guessing. This avoids opaque failures such as `Permission denied` when `/tmp` is mounted `noexec`.

| Target | File Transfer | Execution | Live Session |
|---|---|---|---|
| Local | None | Direct attach | Direct connection |
| `--host` (SSH) | `scp` | `ssh` | Automatic `ssh -R` reverse tunnel |
| `--docker` / `--podman` | `docker cp` | `docker exec` | Loopback JVM forwarder over `exec -i` |
| `--pod` (Kubernetes) | `kubectl cp` (binary stdin fallback when `tar` is absent) | `kubectl exec` | Loopback JVM forwarder over `exec -i` |

**Leave headroom in container memory limits.** Attachment spawns a lightweight helper JVM and uploads the sub-1 MB native library within the same container memory cgroup. If container memory usage already exceeds 85%, `vlx` detects and reports it explicitly so you can raise the limit before retrying.

**Container and Pod live sessions are forwarded automatically by the CLI.** Before attaching, `vlx` starts a loopback-only forwarder using the target JVM and tunnels traffic over `docker exec -i` or `kubectl exec -i` to the local analysis server—no published container ports or network changes needed. Forwarding stays active while the CLI runs; exiting the CLI closes the tunnel while the target JVM keeps running with offline capture intact. Port conflicts on target loopback fail cleanly before attach. Kubernetes targets require `exec` and file-transfer permissions.

### Triggers

In production, nobody sits in front of the UI clicking buttons. Triggers let the agent evaluate runtime conditions and capture evidence automatically when an incident happens.

```bash
# Capture a heap dump and save a snapshot once when heap usage exceeds 80%
java -agentpath:./dist/libvlxagent.dylib=cpu=true,trigger='name=heap-over-limit;on=heapUsage>80%;interval=1s;limit=1;do=heapDump|saveSnapshot(/tmp/leak.vlxsnap)' -jar yourapp.jar

# Store complex rule sets in a version-controlled YAML file
java -agentpath:./dist/libvlxagent.dylib=cpu=true,triggers=/etc/vlx/triggers.yaml -jar yourapp.jar
```

Seven conditions are supported: `jvmStart`, `jvmExit`, `timer`, `heapUsage`, `cpuLoad`, `oom`, and `methodCall`.
Twelve actions are supported: `saveSnapshot`, `heapDump`, `markHeap`, `unmarkHeap`, `threadDump`, `monitorDump`, `startRecording`, `stopRecording`, `bookmark`, `sleep`, `print`, and `printMethodCall`.

`markHeap` tags every live object currently on the heap so a subsequent heap dump can isolate objects allocated after the mark—something a class histogram alone cannot answer when instance counts stay flat despite complete object turnover. Pair two triggers to mark and capture:

```bash
java -agentpath:./dist/libvlxagent.dylib=\
'trigger=name=start;on=methodCall;method=com.example.Api.begin;do=markHeap',\
'trigger=name=check-new;on=methodCall;method=com.example.Api.end;do=heapDump|saveSnapshot(/tmp/new.vlxsnap)' \
     -javaagent:./dist/vlx-agent.jar -jar yourapp.jar
```

Opening the resulting snapshot adds an **Objects allocated since mark** starting point in the Heap Walker.

| Option | Description |
|---|---|
| `triggers` | Path to a YAML trigger configuration file |
| `trigger` | Inline trigger definition (repeatable). Separate fields with `;` and actions with `\|` (never commas) |

See [docs/triggers.md](docs/triggers.md) for syntax, condition/action details, and common recipes.

### Collection Limits

During long runs, events and virtual threads grow continuously. Three options bound memory and snapshot footprint by dropping oldest data or aggregating overflow rather than stopping collection; drop counts are recorded in snapshot metadata and displayed in the UI.

| Option | Default | Description |
|---|---|---|
| `maxevents` | `10000000` | Maximum retained events. Once full, oldest time windows are dropped while collection continues. `0` = unlimited |
| `maxeventbytes` | `256m` | Maximum in-memory event buffer size, with the same oldest-window eviction policy. `0` = unlimited |
| `maxvthreads` | `100000` | Maximum individually tracked virtual threads; excess virtual threads merge into an aggregated overflow bucket. `0` = unlimited |

Bounding virtual thread registration is critical for high-concurrency workloads. A 6-minute stress target creating 6.3 million virtual threads shows the difference:

| Setting | Thread Table Entries | Thread Table on Disk | Total Snapshot Size |
|---|---|---|---|
| Unlimited | 6,264,638 | 17,589,679 bytes (94.8% of file) | 18,544,413 bytes |
| Default (`100000`) | 100,039 | 275,520 bytes | 1,169,209 bytes |

The aggregated 6.22 million virtual threads are not lost: their count is stored in `threads.virtualOverflowCount` in snapshot metadata, and samples landing on them are attributed to the overflow bucket.

### Virtual Thread Mount Tracking

A virtual thread does not own an OS thread permanently: when runnable, it **mounts** onto a platform **carrier thread**; when it sleeps, parks, or blocks on a lock, it **unmounts** and freezes its stack on the Java heap.

Because CPU sampling signals arrive on the carrier thread, samples are attributed to the carrier thread by default. Enabling `vthreadmount` subscribes to HotSpot mount/unmount events so CPU samples taken while mounted are attributed to the virtual thread itself, along with mounted duration, parked duration, and mount counts.

| Option | Default | Description |
|---|---|---|
| `vthreadmount` | `false` | Track virtual thread mount/unmount transitions to attribute mounted CPU samples to virtual threads and record mount/park durations |

Inspect results via `vlx vthreads <snapshot>` or `GET /api/sessions/{id}/threads/virtual`.

**Disabled by default because overhead scales with mount frequency**, not virtual thread count: every park and unpark fires an event. On macOS ARM64 (Apple Silicon 10-core, JDK 21.0.10), a benchmark performing 202,000 mount/unmount transitions in 0.24 s (median of 9 runs) measured:

| Mode | Wall-Clock Time | Snapshot Size | Recorded Samples |
|---|---|---|---|
| Disabled | 236 ms (IQR 198–280 ms) | 21,425 bytes | 225 |
| Enabled | 240 ms (IQR 196–276 ms) | 30,188 bytes | 243 |

**The wall-clock delta (+1.7%) is smaller than run-to-run IQR jitter on this machine.** Measurable costs were 201 ns per callback (median of 9 runs; 7–23 ms across 202k transitions) and +8.8 KB of snapshot metadata for 1,000 virtual threads (~9 bytes per virtual thread).

**Do not interpret this as zero overhead**—it only indicates that at this transition rate, tracking cost stays below run-to-run noise. Higher mount rates have not been benchmarked.

**Without `vthreadmount`, parked duration is unavailable.** The snapshot metadata key `vthread.trackMounts` reports whether tracking actually activated (on older JDKs or non-HotSpot JVMs lacking the extension events, it stays `false` and the agent logs a notice), distinguishing "unmeasured" from "zero".

**Unmounted virtual thread stacks are intentionally not sampled.** Experimental validation showed that reading an unmounted virtual thread stack forces a global JVM safepoint (~4 us pause per thread), making wall-clock stack sampling of parked virtual threads impractical at scale. Mount tracking is the deliberate trade-off: track mounted execution only.

## Performance Regression Checks in CI

In short: **capture a snapshot during CI test execution, compare it against a committed baseline, and fail the build when regressions exceed your threshold.**

Performance regressions caught after deployment are hard to bisect across dozens of commits. Moving the check into CI binds every change to a pass/fail verdict naming the regressed method and exact delta.

The gate reuses the exact same snapshot comparison engine as `vlx compare` and the web UI comparison view. The build plugins simply assemble agent arguments, place snapshots in the build directory, and translate rule violations into build failures.

| Build Tool | Coordinates | Usage |
|---|---|---|
| Maven | `io.vlinx.profiler:vlx-maven-plugin:1.0.0` | Goals: `vlx:prepare-agent`, `vlx:check`, `vlx:save-baseline` |
| Gradle | `io.vlinx.profiler:vlx-gradle-plugin:1.0.0`, plugin id `io.vlinx.profiler` | Tasks: `vlxCheck`, `vlxSaveBaseline` |

Both plugins delegate evaluation to `io.vlinx.profiler:vlx-gate`, guaranteeing identical snapshots and verdicts across Maven and Gradle.

### Maven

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

`prepare-agent` binds to `initialize` by default and injects agent arguments into `argLine` for Surefire; `check` binds to `verify`. Save an initial baseline first:

```bash
mvn test vlx:save-baseline     # Save baseline and commit .vlx/baseline.vlxsnap alongside code
mvn verify                     # Compare every subsequent build against the baseline
```

Supports Maven 3.6.3+ (compiled against 3.6.3 APIs, verified on Maven 3.8.8).

### Gradle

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

```bash
gradle vlxSaveBaseline     # Save baseline
gradle vlxCheck            # Compare against baseline (automatically wired into `check` and `build`)
```

Because official Gradle API artifacts are not published to Maven Central, this plugin compiles against `dev.gradleplugins:gradle-api:8.10` so it can be built with Maven alongside the other modules. The Gradle runtime must run on JDK 21 or newer.

### Writing Gate Rules

Each rule monitors one metric. Set exactly one of `method`, `probe`, or `telemetry` to select the data category:

| Field | Description |
|---|---|
| `method` | Target method (`com.example.Foo.bar`). Append `*` for prefix matching across a class or package |
| `probe` | Target normalized probe description (such as an SQL template). Supports trailing `*` |
| `telemetry` | Target telemetry series (`heap-used`, `threads`, `gc-time`, etc.; display names such as `Heap Used`, `Threads`, `Cumulative GC Time` are also accepted) |
| `metric` | Metric within the category: `self` / `total` / `count` for methods; `total` / `count` / `avg` for probes; series value for telemetry |
| `measure` | Aggregation function reducing a telemetry curve to a scalar: `last` (default), `max`, `avg`, `min`, `first` |
| `driftPercent` | Allowed percentage increase over baseline (falls back to global `driftPercent`) |
| `max` | Absolute upper bound: durations like `500ms`, integer counts, or memory sizes like `512MB` |
| `note` | Explanation printed verbatim in the gate report |

Evaluation proceeds in three layers, matching `vlx-bench`: first data validity (a metric present on only one side is **inconclusive and fails the gate**), then absolute bounds (`max`), then relative regression (`driftPercent`). Only regressions (increases) fail the build; improvements pass.

Failure output prints all four numbers directly so you do not need to open the snapshot to diagnose:

```
Performance regression gate: FAILED
  ✗ com.example.PriceEngine.revalue total time: baseline 576.9 ms, current 1.73 s, delta +200.4%, exceeds allowed drift 50.0%
```

A machine-readable JSON report is also written (`target/vlx/gate-report.json` for Maven, `build/vlx/gate-report.json` for Gradle) for trend tracking in CI.

### Choosing Allowed Drift

There is no built-in default for `driftPercent`; omitting it is an error. Measure it empirically: **run several back-to-back builds with no code changes, observe the maximum natural drift, and set a comfortable margin above it.** Too tight causes flaky red builds that teams ignore; too loose misses real regressions.

Measure under realistic CI load, not just an idle machine. On `examples/ci-gate`, repeated unchanged builds drifted by single-digit percentages on an idle host, but reached 26.8% when another build ran concurrently on the same machine.

Collection mode also affects variance. In `instrument` mode, invocation counts are exact (so `count` rules can enforce `0` drift), whereas timings still fluctuate with host load and require headroom.

### Known Limitations

- Only Surefire `forkCount=1` is supported. Multiple forks write to the same snapshot path and overwrite each other, leaving only one fork's results. Multi-fork snapshot merging is not yet implemented.
- Gate checks compare a single run's point estimate against the baseline rather than computing bootstrap confidence intervals (unlike `vlx-bench`), so allow sufficient drift margin.
- The baseline snapshot is a binary file committed alongside code so code and baseline stay synchronized across commits and branches.

See `examples/ci-gate/` for a complete example project configured with both `pom.xml` and `build.gradle`. Toggling `ROUNDS = FAST_ROUNDS` to `SLOW_ROUNDS` trips the gate red, and reverting turns it green again; the automated verification suite exercises this round-trip.

## IDE Integration

Profiling a slow method manually usually means switching to a terminal, copying a launch command, prepending `-agentpath:`, passing the snapshot to `vlx hotspots`, and searching back in the editor—small steps that add up to enough friction that people skip profiling. The IDE plugins reduce that workflow to one click.

**The plugins are thin shells; all analysis lives in the CLI and server.** Hot Spots aggregation and percentages come directly from `vlx export --view hotspots`, and full Call Tree, Flame Graph, and Heap Walker views are served by `vlx-server`. Avoiding duplicate calculations ensures IDE numbers always match CLI and web output.

Both plugins resolve the agent library and JARs from `dist/` in the exact same order as the Maven and Gradle plugins: explicit plugin setting -> `VLX_AGENT_HOME` environment variable -> walking upward from the project directory for `dist/`. Setting `VLX_AGENT_HOME` is the simplest option when your project lives outside the profiler repository.

### IntelliJ IDEA

```bash
./build.sh java     # Builds vlx-gate JAR required by the plugin
./build.sh idea     # Produces dist/vlx-idea-plugin-<version>.zip
```

Install via **Settings -> Plugins -> Gear Icon -> Install Plugin from Disk...** and select the generated zip.

Features added after installation:

- **Run -> Profile Once with vlx** (`Ctrl+Alt+Shift+P`): Attaches the agent to the selected run configuration for a single run and populates the bottom **vlx Hot Spots** tool window. Normal runs remain unaffected unless you enable automatic attachment in settings.
- **vlx Hot Spots** tool window: Lists one method per row; double-click to jump to its declaration. Includes a toolbar action to open the snapshot in the browser via a local `vlx-server` bound to `127.0.0.1` (as well as **Open vlx Snapshot...** to load existing snapshots).
- **Settings -> vlx Profiler**: Configure the `dist` directory, sampling interval, allocation/lock toggles, and server port. A status footer reports immediately whether the agent library and `vlx-cli.jar` were resolved.

Agent arguments are injected at launch time and never persisted to `.idea/runConfigurations`, preventing machine-specific absolute paths from leaking into version control.

Source navigation jumps to the **method declaration line**. Because Hot Spots aggregates samples across an entire method body, line-level attribution belongs to Call Tree and Flame Graph views in the browser UI.

`-Djava.awt.headless=true` is appended by default to avoid spawning a macOS Dock icon that steals focus; disable it in settings when profiling Swing or JavaFX applications.

### VS Code

```bash
./build.sh vscode   # Produces vlx-vscode-plugin/out/
```

Copy `vlx-vscode-plugin` into `~/.vscode/extensions/` to install, or press `F5` inside the directory to launch an Extension Development Host.

Six commands are registered (searchable via `vlx` in the Command Palette):

| Command | Action |
|---|---|
| `vlx: Attach Agent on Next Launch` | Attaches the agent on the next Java launch and populates Hot Spots for that single run |
| `vlx: Copy Agent VM Arguments` | Builds the agent VM argument string and copies it to the clipboard for pasting into `vmArgs` |
| `vlx: Open Snapshot Hot Spots` | Opens a `.vlxsnap` file and displays Hot Spots in the Explorer's **vlx Hot Spots** view |
| `vlx: Refresh Hot Spots` | Reloads Hot Spots after a snapshot changes |
| `vlx: Open Snapshot in Browser` | Launches `vlx-server` and opens the full web UI for the snapshot |
| `vlx: Jump to Method Source` | Internal command triggered when clicking a Hot Spots row (hidden from Command Palette) |

Source navigation queries the language server for document symbols first (accurate when the Java extension is installed) and falls back to a heuristic declaration regex requiring modifiers or a return type before the method name so call sites such as `total += slowHash(i);` are not mistaken for declarations.

### Verification Scope

| Check | Method | Result |
|---|---|---|
| IntelliJ plugin loads in real IDE | `./gradlew runIde` against IntelliJ IDEA 2026.1.1 (`IU-261.23567.138`) sandbox | `Loaded custom plugins: vlx Profiler (0.1.0-SNAPSHOT)` |
| IntelliJ API compatibility | `./gradlew verifyPlugin` (JetBrains Plugin Verifier against `IU-261`) | `Compatible`, zero deprecated APIs |
| Attach, Hot Spots parsing, source jump | `./gradlew test` (6 integration tests on real IntelliJ PSI, editor, and `JavaParameters`) | 6/6 passed |
| VS Code extension loads in real VS Code | `code --extensionDevelopmentPath=... --extensionTestsPath=...` on VS Code 1.131.0 | Activated; all 6 commands registered |
| Attach args, top Hot Spot, declaration jump in VS Code | Same test run verifying `-agentpath`, top Hot Spot, and declaration-line navigation | All passed |

The IntelliJ attach test exercises `VlxRunExtension` directly against a real run configuration and `JavaParameters` rather than mocking `CaptureSpec`. Source-jump tests verify landing on the exact method declaration line rather than any occurrence of the method name.

**Not yet verified**:

- Both plugins have only been verified on macOS against the IDE versions listed above (`since-build` in `plugin.xml` is set to `261` accordingly).
- Automated checks cover code paths rather than manual visual UI inspection.

## License

Apache License 2.0

---

*This project is built with [VelaTerm](https://github.com/vlinx-io/VelaTerm).*
