# Call Tracer

Call Tracer records every method entry and exit within the configured instrumentation scope, including recursive and overloaded calls. It operates independently of the aggregated Call Tree; per-invocation events cannot be reconstructed from an aggregated Call Tree. Constructors begin recording after `super()` completes; class initializers (`<clinit>`), `native`/`abstract` methods, and classes excluded by filters are not recorded.

Start the target JVM with matching builds of the native and Java agents, narrowing the instrumentation filter to application code:

```bash
java -agentpath:/path/libvlxagent.dylib=mode=instrument,instrfilter=profiled:com.example,output=/path/app.vlxsnap \
     -javaagent:/path/vlx-agent.jar -jar app.jar
```

Call Tracer is stopped by default. The backend controls it via independent `start`, `stop`, `clear`, and `config` commands without requiring CPU sampling to be enabled. Starting a new recording clears the previous generation's window and increments `generation`; calling `start` again while already recording does not clear the window. `clear` stops recording and clears the window. Configuration updates are accepted only while stopped; applying a new configuration clears the window and increments `generation`. The authoritative configuration lives in the target runtime—the UI must not synthesize default values and write them back.

Calling `stop` during recording emits synthetic exit events (`synthetic=true, exitReason=stopped`) for active frames from innermost to outermost; subsequent real returns do not double-settle those frames. If a thread terminates with active frames remaining, the next snapshot pull settles them with `exitReason=thread-ended`. Normal exception exits preserve `threw=true`; exceptions caught inside a method do not count as exceptional exits. A new recording generation does not retroactively reconstruct methods entered before it started—only newly entered methods produce events, and tokens from prior generations are never mixed into the new generation.

Each event's `sequence` is a stable monotonic sequence number acquired under the capture lock by the entry/exit hook. `callId` equals the `sequence` of that invocation's entry event, and `parentCallId` points to the nearest recorded enclosing call. `threadId` is the JVM Java thread ID, the method ID comes from native method registration, and `descriptor` distinguishes overloads. `timeNanos` is the relative nanosecond offset from the `System.nanoTime()` baseline established when the generation started. Cross-thread ordering follows the capture-lock `sequence`; identical clock readings are permitted and must not be interpreted as asserting absolute wall-clock precedence beyond clock resolution. Filtered `depth` reflects the retained call stack and excludes filtered-out methods.

Default limits: 100,000 events, 16 MiB raw record budget, depth 256, and 256 threads. Allowed ranges: 2–200,000 events; 2 MiB + 128 bytes to 32 MiB bytes budget; depth 1–1,024; and 1–4,096 threads. Raw records use fixed 64-byte slots with 2 MiB reserved for serialization metadata, giving an effective event capacity of `min(maxEvents, floor((maxBytes - 2 MiB) / 64))`. Thread names are truncated to the first 64 UTF-16 code units. Method metadata is capped at 8,192 entries and 1 MiB estimated UTF-8 total; the shadow stack has a separate bounded limit of `maxThreads * maxDepth`. Temporary memory during snapshot serialization is bounded, though it briefly copies the retained window; `maxBytes` is not an overall heap cap for the entire agent.

The retention policy is drop-newest rather than ring-buffer overwrite. Every attempted event still increments the sequence counter; `dropped` and `firstDroppedSequence` report the drop count and first dropped position, `unretainedSequences` reports total sequence span minus retained events, and `captureGaps` separately reports capture gaps not attributed to `dropped`. Calls exceeding the depth or thread cap do not create call records and are counted as dropped; `depthDropped` separately counts entries dropped due to depth. When capacity is reached, an entry may be retained without its matching exit—in that case `pairState` is honestly reported as `capacity-or-active` rather than fabricating a pairing or duration. Method registration or capture failures are recorded under `failures`; capture exceptions never propagate into application code.

API base path: `/api/sessions/{id}/cpu/call-tracer`.

- `GET /status`: capability flags, read-only state, connection state, recording state, generation, counts, drop statistics, configuration, and method/thread catalogs. `state` is one of `unavailable`, `disconnected`, `read-only`, `recording`, or `stopped`; `canControl` indicates whether control actions are currently allowed. `queryDefaults`/`queryOptions` provide query defaults and sort options, and `configurationOptions` provide capacity min/max/default bounds as well as filter length and matching semantics—all owned by the backend.
- `GET /events`: supports `after` (sequence of the last event on the previous page), `limit` (1–1,000, default 100), `generation`, `windowSequence`, `thread`, `method`, `class` (exact class name), `package`, `from`/`to` (relative nanoseconds, closed interval), `sort` (`sequence`/`time`/`duration`), and `direction` (`asc`/`desc`). Default sort is `sequence`/`asc`. Records with unknown duration always sort last, with ties broken by ascending `sequence`. For non-default sorts, `after` resumes within the same filtered result set; cursors must not be reused across changed filter or sort parameters. Returns `next`, `hasMore`, `matchedCount`, `windowSequence`, and truncation statistics. Subsequent pages pass `generation` and `windowSequence`; if the generation or window has changed, the server returns `409` and the client restarts from page 1.
- `GET /events/{sequence}`: returns the event, adjacent events, adjacent events on the same thread, call stack and completeness, and entry/exit pairing. Returns `404` if missing or not retained.
- `POST /start`, `/stop`, `/clear`: independent lifecycle commands. `POST /config` accepts JSON with `maxEvents`, `maxBytes`, `maxDepth`, `maxThreads`, `classFilter` (class-name prefix), and `methodFilter` (exact method name).

`generation`, `sequence`, `callId`, `parentCallId`, `threadId`, nanosecond timestamps/durations, and cumulative drop counters are serialized as decimal strings to avoid exceeding JavaScript's safe integer range. Invalid parameters return `400`; read-only sessions, disconnected targets, non-instrumented targets, unnegotiated capabilities, config edits during recording, or stale cursor generations return `409`. Legacy snapshots without this section explicitly report no Call Tracer data rather than fabricating empty records.

CLI queries and JSON export:

```bash
vprof call-tracer app.vlxsnap --status
vprof call-tracer app.vlxsnap --limit 100 --thread 42 --after 0
vprof call-tracer app.vlxsnap --event 17
vprof call-tracer app.vlxsnap --sort duration --direction desc --limit 100
vprof call-tracer app.vlxsnap --package com.example --from 0 --to 500000000 --output events.json
```

Outputs include `version`, `timeUnit`, `generation`, cursor state, and truncation status; single-event inspection includes the call stack and pairing details. Paginated exports can iterate with `next` while preserving per-page statistics. The Web UI serves `/s/:id/cpu/call-tracer`, encoding the selected event and active filters in the URL.

Section 27 / Frame 22 use an independent `layout1` format with a complete bounded window and self-contained catalogs. The native agent writes the snapshot section, and the Java side validates version, length, counts, and fields. Live pulls run roughly every two seconds; reconnects replay the retained window, rejecting stale state via generation/sequence and preventing duplicate accumulation. Saving offline snapshots does not consume or clear live data. Unknown optional frames and sections are skipped by older versions, and older agents simply do not advertise this capability. Mismatched JAR/native combinations are rejected during registration via an explicit bridge version and JNI signature check. The reader also validates clock monotonicity, call identity, per-thread stack consistency, and pairing fields, rejecting corrupted linkages while permitting active entries truncated before exit.

Real-world runtime performance depends on JIT compilation, thread scheduling, capture-lock contention, and serialization. Overhead verification should report repeated-sample distributions for both disabled and enabled conditions rather than drawing low-overhead conclusions from a single timing measurement.

Trace wait-time compatibility: `flags` bits `WAIT_MEASURED=0x100` and `WAIT_INCOMPLETE=0x200` distinguish unmeasured, complete, and incomplete wait accounting; legacy snapshots without these flags are treated as unmeasured. The trace API preserves numeric `busyNanos`/`waitNanos` aliases while adding per-span and trace-summary `waitMeasured`/`waitComplete`, unmeasured/incomplete span counts, `measuredWaitNanos`, and `uncoveredWallNanos`. `uncoveredWallNanos` is returned only when summary wait accounting is complete and does not represent actual CPU time. The trace CLI uses the same semantics and explicitly flags missing or incomplete measurements.

Standalone real-runtime verification tool (build matching native and Java artifacts first):

```bash
python3 tools/call-tracer-check.py --artifacts /absolute/task-owned/empty-directory \
  --http-port 40724 --agent-port 40725 --proxy-port 40726
```

Callers must verify local port availability and project port configuration ahead of time; the tool also rejects occupied, duplicate, or out-of-range ports. Always supply a fresh empty directory—artifacts, full server/target output, runtime hashes, event facts, capacity/overhead distributions, and process cleanup records are saved there. The tool launches only the task's server, the single product Java agent, and the deterministic target without launching a browser or triggering CI. Copied matching JAR/native artifacts are isolated so concurrent builds cannot overwrite them in place. When running from an archived source tree, pass `--source-sha` for the corresponding commit. The tool verifies post-GC native and server snapshot save/reopen, real socket disconnect/reconnect, 700,000 invocations under an 8-event capacity cap, and control-channel integration across three shared capture channels. Cross-platform pass claims require actual execution records from each target platform and cannot be inferred from a single host.

Token file permission checks strictly require `0600` on POSIX platforms. On Windows, native Windows Python is required; the tool inspects the current user SID, file owner, and DACL via Win32 APIs and opens a file handle requesting actual read/write data access. Any `ALLOW` ACE granting data access or permission control to another principal, a null DACL, an unverifiable active ACE, or a system error fails the check without reading the token contents. Windows' POSIX mode mapping (`0666`) neither proves a file is world-readable nor qualifies as a passing permission check.

Standalone permission verification uses JDK 21, the Python standard library, and the matching CLI JAR containing production `TokenFiles`:

```bash
python3 tools/call-tracer-permissions-check.py --artifacts /absolute/task-owned/empty-permission-directory \
  --producer-classpath /absolute/vlx-cli-1.0.0.jar --java /absolute/jdk/bin/java
```

On Windows, replace `python3` with native `python.exe` and point `--java` to `java.exe`. The command creates non-secret files strictly inside its own temporary directory: it first validates normal permissions created by production `TokenFiles.create`, then tests negative cases—extra POSIX read permissions, or on Windows extra `ALLOW` ACEs, denied data access, and a null DACL—and confirms that unverifiable paths fail. Negative ACL grants and temporary files are cleaned up on exit, with results and production invocation logs written to the specified directory; any failed assertion or leftover file exits non-zero.

### Cross-Platform Verification Entrypoints and Artifact Compatibility Contract

The verification tools support macOS ARM64, Linux x86_64, and native Windows x64 with Python 3.10+ and JDK 21 (`java`/`javac`). On Windows, do not substitute Cygwin Python's POSIX permission mapping for Win32 ACL verification; when invoking native tools from Cygwin, convert script, manifest, artifact directory, and Java executable paths with `cygpath -aw`. Classpath separators follow native Python's `os.pathsep`. Native libraries are named `libvlxagent.dylib`, `libvlxagent.so`, and `vlxagent.dll` and must not be mixed across platforms.

`tools/call-tracer-artifacts.py` indexes already-built artifacts only—it does not build, download, or install Maven artifacts. Each manifest must record the full `compiledSourceSha`, platform, architecture, and for all four artifacts (agent, server, CLI, native) their paths, SHA-256 digests, byte sizes, actual `buildSourceSha`, and source-tree equivalence proofs. The Java proof covers the root POM plus the protocol, snapshot, engine, `vlx-agent-boot`, Java agent, server, and CLI modules; the full boot JAR is embedded in the Java agent and its provenance must not be omitted. The native proof covers the entire `vlx-agent-native` tree. When reusing artifacts built from an identical tree, pass their real build source commit rather than claiming a fresh rebuild. Entrypoints validate platform, architecture, hashes, and proofs; baseline and current builds each use their own directory and manifest. Legacy manifests lacking boot-module proofs are rejected and must be regenerated from the artifacts' true build source rather than fabricated from the outer HEAD.

```bash
python3 tools/call-tracer-artifacts.py \
  --bundle-root /task/current-bundle --source-repository /task/source-repository \
  --source-sha <full-current-sha> --java-build-source <actual-java-build-sha> \
  --native-build-source <actual-native-build-sha> --output /task/current-manifest.json

python3 tools/call-tracer-check.py \
  --manifest /task/current-manifest.json --artifacts /task/real-check \
  --java /path/to/java --javac /path/to/javac \
  --http-port 40724 --agent-port 40725 --proxy-port 40726 --timeout 480

python3 tools/call-tracer-compat-check.py \
  --baseline-manifest /task/baseline-manifest.json \
  --current-manifest /task/current-manifest.json --artifacts /task/compat-check \
  --java /path/to/java --javac /path/to/javac \
  --http-port 40724 --agent-port 40725 --timeout 240
```

The compatibility baseline commit is pinned to `64ab4c3b04f31e7a97c1ed571c79015af22cd6af`. Export that revision separately and build all four artifacts using each platform's build workflow; Java artifacts can be built in an isolated reactor with `mvn -o -pl vlx-agent-java,vlx-server,vlx-cli -am -DskipTests package`. Do not run a shared `mvn install` and do not overwrite active current artifacts. Generate the baseline manifest in the same way as the current manifest. On Windows, explicitly pass paths to native Python, Zulu JDK 21, and the native build toolchain rather than assuming `python3` or `pnpm` are on `PATH`.

The full driver verifies a real 246-event / 123-call trace, 5 threads, recursion depth 3, overloaded methods, exceptions, pairing, stopping with active calls, save/reopen matching CLI output, real socket disconnect/reconnect without duplicates, capacity 8 with 19,992 drops, bounded heap sampling after 700,000 invocations, post-GC save, and 9 overhead samples each for enabled and disabled states. Overhead samples do not constitute a low-overhead guarantee. When `--manifest` is omitted, the tool still supports existing repository build directories and `--source-sha` for exported sources; deliverable verification should prefer manifests.

The cross-version compatibility entrypoint intentionally tests four mixed-version combinations rather than rejecting them as misconfigured bundles:

| Combination | Required Observed Behavior |
| --- | --- |
| Old Java agent + New native + New server | All 123 application calls complete normally; new capability is unavailable; new CLI Call Tracer query on the snapshot exits non-zero |
| New Java agent + Old native + New server | Application completes normally; new capability is unavailable; bridge version mismatch emits clear diagnostics; new CLI query exits non-zero |
| New Java agent + New native + Old server | Old server maintains the live session and safely skips unknown frames; application completes normally; new section in the exit snapshot is readable by the new CLI |
| Old CLI + Real new native snapshot from the row above | `info` exits cleanly and skips the unknown optional section |

Because the old server lacks the new start/stop endpoints, the third row does not claim 246 captured events—full capture counts are verified by the full driver. Passing all four rows proves only these explicit combinations and does not imply support for arbitrary legacy payload layouts.

Corruption and boundary validation continues to use `CallTracerDataTest` (every truncation offset, trailing bytes, unknown payload version, negative values, invalid call linkage/pairing/clock ordering) and `SnapshotCompatibilityTest` (unknown optional sections, magic/major-version rejection, section offset/length, declared counts, and codec bounds). Run them in an isolated reactor on the current source:

```bash
mvn -o -pl vlx-protocol,vlx-snapshot -am test \
  -Dtest=CallTracerDataTest,SnapshotCompatibilityTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

These unit tests and the real cross-version compatibility checks keep separate evidence and do not substitute for one another. Neither fabricates new data for legacy layouts.

The verification artifacts directory must be empty, and fixed ports must be within `10000–49151` and bindable before startup. Active listener conflicts fail immediately; if a recently closed connection briefly blocks binding, the tool waits up to 65 seconds and records the outcome without preempting services or switching ports. The tool records input manifests, tool hashes, full subcommand outputs and exit codes, API and snapshot facts, snapshot hashes, and cleanup results. Polling deadlines are governed by `--timeout` (60–600 seconds), subcommands time out after at most 30 seconds, and shutdown allows up to 10 seconds of graceful termination plus 5 seconds of forced termination per process. When a run is expected to take more than one minute, wait until the process actually exits rather than polling; any outer timeout must exceed the combined preflight, check execution, and cleanup bounds.

The server and target use a task-dedicated `java.io.tmpdir` and are terminated by specific PID at the end, deleting only captured token files and temporary files within that directory while logging PID, port, token, and directory residue checks item by item. Any unverifiable permission, failed assertion, timeout, or cleanup failure exits non-zero. Task outputs stay in the specified artifacts directory; large JAR/native/snapshot files are git-ignored per repository conventions and indexed by hash, and neither secrets nor raw server logs are committed. Cross-platform pass status must be backed by actual execution evidence from each target platform.

`tools/CallTracerBoundaryCheck.java` adds payload-tampering boundary checks derived from the full driver's real 246-event window. It does not synthesize events: the production reader decompresses the original body, the production writer verifies a clean round-trip, and then 10 tampered variants—`-1` and `Integer.MAX_VALUE` for method/thread/event counts and string lengths, event-count vs. byte-length mismatches, and an unknown payload layout—are tested against the codec, writer, and reader for 30 explicit rejections. Negative fixtures are written only inside the specified empty task directory, deleted afterward, and checked for residue. Using the production reader to decompress ensures the check is independent of section compression and never mistakes a container decompression error for count validation.

```bash
java --class-path /task/current-cli.jar tools/CallTracerBoundaryCheck.java \
  /task/real-check/native-full.vlxsnap /task/boundary-tmp
```

This check requires JDK 21, the matching current CLI JAR, and the actual 246-event snapshot produced by the full driver. Acceptance of any malformed input or failure to clean up temporary files causes a non-zero exit. The 13 unit checks, these 30 public boundary checks, and the 4 real mixed-version checks are recorded separately and never combined into unexecuted platform pass counts.
