# Live Channel Frame Protocol

- Created: 2026-09-16 17:50
- Updated: 2026-12-27 17:13
- Reference implementation: `WireProtocol` / `LiveFrames` in `vlx-protocol` (Java), `vlx-agent-native/src/live_channel.cpp` (C++)

This channel connects the native agent to the analysis server. **Because the two sides are written in different languages and cannot be single-stepped side by side**, this document must be updated in lockstep with both codebases—modifying one side without the other will rarely raise an error and will instead silently decode plausible-looking garbage in the UI.

## 1. Why the Agent Initiates the Connection

Target JVMs often run inside containers. Connecting inbound from the server requires discovering the container address, exposing a port, and opening network policies; a reverse connection avoids all of that—the agent only needs a single `host:port` destination.

The trade-off is that the analysis server must be running first. If the agent cannot connect, it retries with exponential backoff while continuing local recording as normal and still writes a snapshot on exit: **an unreachable server must be treated as an acceptable state, not a fatal error**.

## 2. Framing

```
+---------+------------+--------------------+
| type u8 | length u32 | payload (variable) |
+---------+------------+--------------------+
```

`length` is a big-endian unsigned 32-bit integer specifying the payload byte count, excluding the 5-byte frame header. The hard limit is 64 MB; exceeding it is a protocol error and immediately closes the connection. This is a defensive guard rather than a performance tuning knob—without a cap, a corrupted or malicious 4-billion length field would attempt a 4 GB allocation.

Payloads are **never compressed**. Individual live frames range from a few hundred bytes to a few tens of kilobytes, where the CPU cost of compression inside the target JVM outweighs the small bandwidth savings. Snapshots are compressed when flushed to disk because multi-hundred-megabyte files justify the cost.

The very first frame sent after establishing a TCP connection must be `HELLO` from the agent.

### Frame Types

| ID | Name | Direction | Description |
|---|---|---|---|
| 1 | `HELLO` | agent -> server | Handshake |
| 2 | `HEARTBEAT` | agent -> server | Heartbeat carrying recording statistics |
| 3 | `CPU_SAMPLES` | agent -> server | Batch of CPU samples |
| 4 | `ALLOC_SAMPLES` | agent -> server | Batch of allocation samples |
| 5 | `TELEMETRY` | agent -> server | Batch of telemetry points |
| 6 | `DICTIONARY` | agent -> server | Methods, classes, threads, stack nodes, and probes |
| 7 | `THREAD_STATES` | agent -> server | Thread state transitions |
| 8 | `MONITOR_EVENTS` | agent -> server | Monitor contention events |
| 9 | `GC_EVENTS` | agent -> server | GC pause events |
| 10 | `PROBE_EVENTS` | agent -> server | Probe events |
| 11 | `HEAP_CHUNK` | agent -> server | One chunk of a heap snapshot transfer |
| 12 | `COMMAND_REPLY` | agent -> server | Reply to a server command |
| 13 | `LOG` | agent -> server | Single agent log line |
| 14 | `THREAD_DUMP` | agent -> server | Complete thread dump |
| 15 | `GC_DETAILS` | agent -> server | GC collector name, cause, and heap before/after |
| 16 | `EXCEPTION_SITES` | agent -> server | Cumulative exception throw-site counts |
| 17 | `CONTROL_OBJECTS` | agent -> server | Current state of probe Control Objects |
| 18 | `INSTRUMENT_CALLS` | agent -> server | Cumulative aggregated instrumentation calls |
| 19 | `TRACE_SPANS` | agent -> server | Request tracing spans and wait completeness flags |
| 20 | `META` | agent -> server | Recording metadata |
| 21 | `BOOKMARKS` | agent -> server | Bookmarks |
| 22 | `CALL_TRACER` | agent -> server | Complete bounded window of per-call events (dedicated layout 1) |
| 23 | `COMPLEXITY` | agent -> server | Complete bounded window of input size and latency samples (dedicated codec) |
| 24 | `PROBE_DETAILS` | agent -> server | Complete bounded window of gRPC/class-loading details (dedicated layout 1) |
| 64 | `WELCOME` | server -> agent | Handshake response |
| 65 | `COMMAND` | server -> agent | Control command |
| 66 | `DETACH` | server -> agent | Instructs the agent to disconnect |

Frame numbers are authoritative in `WireProtocol`; adding frames 22-24 does not alter the IDs or semantics of frames 16-21.

## 3. Payloads

Existing base frames use `varint` encoding. Payloads of frames 22-24 carry self-contained, versioned full-window state decoded by their dedicated codecs and must not be parsed with the base `varint` layout; see Section 5.

**Strings (`text`)** are encoded as `varint byteLength + UTF-8 bytes`.

**Potentially negative values use two distinct conventions**—do not mix them up:

- Counts and timestamps are always non-negative and encoded directly as `varint`.
- **Fields where `-1` means "unknown" are encoded as `value + 1`, so `0` means "unknown".** Parent stack node IDs, sample stack IDs, OS thread IDs, and line numbers follow this convention. Encoding `-1` directly as unsigned `varint` would clamp or corrupt it into `0`, silently turning "unknown" into valid index `0`.

### HELLO

```
varint  protocolVersion
text    agentVersion
text    token
varint  pid
text    processName
text    jvmVersion
text    jvmVendor
text    osName
text    osArch
varint  cpuCount
varint  recordingStartWallMillis
varint  enabledCategoriesBitmap (see below)
```

Enabled categories bitmap: bit 0 = CPU, bit 1 = Allocation, bit 2 = Monitors, bit 3 = Probes, bit 4 = Telemetry.

This bitmap is critical: **the agent can only toggle recording categories whose hooks were installed at startup**; hooks not installed at startup cannot be activated dynamically later. The server uses this bitmap to disable unavailable UI toggles and tell the user which startup option is missing.

### WELCOME

```
varint  accepted (0 = rejected, 1 = accepted)
text    sessionId if accepted, or human-readable rejection reason if rejected
varint  desiredHeartbeatIntervalMillis
```

Accept and reject share a single text field. Rejection reasons should be directly displayable to users (e.g., `"Invalid token"` or `"Protocol version mismatch"`).

### HEARTBEAT

```
varint  currentNanos (relative to recording start)
varint  agentDroppedEvents
varint  agentBufferFillBasisPoints (0..10000)
varint  totalCpuSamples
varint  totalAllocSamples
```

Dropped event counts must be propagated all the way to the UI. Truncated profiling data looks visually identical to complete data—charts remain smooth and Hot Spots look populated—so this counter is the only way to detect loss.

### DICTIONARY

```
varint  kind (1 = methods, 2 = classes, 3 = threads, 4 = stack nodes, 5 = probes)
varint  startIndex
varint  count
per entry according to kind:
  method:     text className, text methodName, text signature, text sourceFile, varint lineNumber
  class:      text className, text classLoader, varint instanceSize, varint superClassId+1, varint flags
  thread:     text name, text group, varint osThreadId+1, varint startTimeNanos, varint flags
  stackNode:  varint parentId+1, varint methodId, varint lineNumber+1, varint bci
  probe:      text name, text displayName, varint isSplitProbe
```

**Probes differ from other dictionary kinds: they are sent as a full watermark snapshot rather than strictly incremental batches.** Probes are registered during Java-side agent initialization—after the initial handshake—and custom probes may be registered later. Because there are only a few dozen probes total, re-sending the list has negligible cost.

**`startIndex` enforces sequence alignment.** After reconnecting, the agent replays dictionaries from index 0: batches whose `startIndex` is below the server's current watermark are discarded as duplicates, whereas a `startIndex` greater than the current count indicates a missing gap and must be reported as an error rather than ignored—a gap would shift every subsequent method or stack index out of alignment.

**Dictionary entries must arrive before any events referencing them.** If the server receives an unregistered method index, it can only treat it as missing.

### CPU_SAMPLES

```
varint  count
per entry:
  varint  timeDelta (nanoseconds since previous sample)
  varint  threadId
  varint  stackId+1       0 if no stack trace was captured
  varint  threadState
  varint  weightNanos
```

### ALLOC_SAMPLES

```
varint  count
per entry:
  varint  timeDelta
  varint  threadId
  varint  stackId+1
  varint  classId
  varint  sizeBytes
  varint  scale           Estimated number of actual allocations represented
  varint  flags           Bit 0: allocated outside TLAB
```

### TELEMETRY

```
varint  pointCount
per point:
  varint   channelId
  varint   timeNanos
  svarint  value
```

Values use signed encoding to accommodate future delta-based channels (such as per-interval differences).

### MONITOR_EVENTS

```
varint  count
per entry:
  varint  timeDelta
  varint  eventType        0 = blocked on monitor, 1 = waiting on monitor
  varint  threadId
  varint  ownerThreadId+1  0 if unknown
  varint  monitorClassId
  varint  monitorObjectId  0 if unavailable; **NOT a heap snapshot object ID**
  varint  durationNanos
  varint  stackId+1        0 if no stack trace was captured
```

### THREAD_STATES

```
varint  count
per entry:
  varint  timeDelta
  varint  threadId
  varint  newState         See VlxFormat THREAD_STATE_* constants
```

Emitted only on state transitions, not by periodic polling.

### PROBE_EVENTS

```
varint  count
per entry:
  varint  timeDelta        **Start time** of the call, not end time
  varint  probeId
  varint  threadId
  varint  stackId+1
  varint  durationNanos
  text    payload          Description string (e.g. normalized SQL or endpoint path)
  text    splitContext     Empty string if not within any split
  varint  controlObjectId+1  0 if none
  varint  flags            Low 8 bits: event kind (see Snapshot Format Section 3.16)
```

**`payload` and `splitContext` are transmitted as inline text, not string pool indices.** The agent and server maintain separate string pools, so pool indices do not match across processes. The agent copies the string text at event capture time because looking up an index later when flushing could race with pool changes.

### GC_EVENTS

```
varint  count
per entry:
  varint  timeDelta
  varint  durationNanos
  text    collectorName
  text    cause
  varint  heapUsedBefore
  varint  heapUsedAfter
  varint  flags            Bit 0: Full GC
```

Collector name and cause originate from asynchronous Java-side GC notifications and are frequently unavailable at the instant the native pause fires; in that case empty strings are sent and displayed as `"Unknown"` until matched by `GC_DETAILS`.

### THREAD_DUMP

**One frame carries one complete thread dump**, unlike event frames that batch multiple records. A dump has nested structure (each thread may own multiple monitors), so keeping it self-contained in a single frame is cleaner, and dumps are relatively infrequent.

```
varint  timeNanos
text    label                 User-visible identifier for this dump
varint  flags                 Bit 0: includes monitor ownership details
varint  liveVirtualThreads    Live virtual thread count at capture time (not listed below)
varint  threadCount
per thread:
  varint  threadId+1          0 if not present in the thread dictionary
  varint  stackId+1           0 if no Java frames
  varint  threadState
  varint  entryFlags          Bit 0: daemon; Bit 1: virtual thread
  varint  waitObjectId        0 if not blocked on a monitor
  varint  waitClassId+1
  varint  waitOwnerThreadId+1 0 if unknown
  varint  ownedLockCount
  per owned lock:
    varint  objectId          Monitor identity hash
    varint  classId+1
```

`liveVirtualThreads` must be transmitted accurately. JVMTI's `GetAllStackTraces` cannot enumerate virtual threads, so none appear in the thread list; omitting this counter would make a dump missing hundreds of thousands of virtual threads look indistinguishable from an application with 30 threads.

### GC_DETAILS

```
varint  count
per entry:
  varint  startTimeNanos
  varint  collectorDurationNanos
  text    collectorName
  text    cause
  varint  heapUsedBefore
  varint  heapUsedAfter
  varint  isFullGc
```

**Why `GC_DETAILS` is separate from `GC_EVENTS`:** pause timestamps and durations come immediately from JVMTI callbacks, whereas collector names and causes arrive asynchronously from Java-side GC notifications—often after the corresponding `GC_EVENTS` frame has already been flushed. The server pairs them by timestamp using the same 50 ms window used during snapshot export (see `Profiler::MatchGcDetailsLocked`).

Unmatched detail records are not errors: JVMTI only fires for stop-the-world pauses, whereas Java GC notifications fire for every collection including concurrent cycles.

### HEAP_CHUNK

Heap snapshots are the only payload large enough to require chunking: a heap with tens of millions of objects produces hundreds of megabytes of object and reference tables. Other frame types stay within tens of kilobytes, whereas allocating a single multi-hundred-megabyte buffer inside the target JVM is unacceptable.

The first `varint` in the payload identifies the chunk type:

| Type | Name | Payload |
|---|---|---|
| 0 | `BEGIN` | `objectCount`, `refCount`, `rootCount`, `primitiveCount`, `heapMarked`, `newSinceMark`, `transferId` |
| 1 | `OBJECTS` | `startIndex`, `count`, per entry: `classId`, `shallowSize`, `refStart`, `refCount`, `flags` |
| 2 | `REFS` | `startIndex`, `count`, per entry: `targetObjectId`, `refKindAndStrengthAndName` |
| 3 | `ROOTS` | `startIndex`, `count`, per entry: `objectId`, `rootType`, `threadId+1`, `stackId+1` |
| 4 | `PRIMITIVES` | `startIndex`, `count`, per entry: `objectId`, `value`, `contentHash` |
| 5 | `END` | `transferId`, `objectCount` (repeated for verification) |
| 6 | `ABORT` | `transferId`, `reason` |

**A half-received heap snapshot is worse than none at all.** A truncated object graph still looks superficially valid—a Dominator Tree still computes and class histograms still populate—yet every number is wrong with no obvious visual clue.

Transfers therefore use two-phase commit: the server writes incoming chunks to a `.partial` file and atomically renames it into place only upon receiving `END` with an `objectCount` matching `BEGIN`. On disconnect, sequence mismatch, or `ABORT`, the partial file is deleted while **preserving the previously committed heap snapshot** so users currently inspecting the heap are not disrupted when a new capture starts.

The agent **streams directly as it reads**: object and reference tables may already be spilled to temporary files, so the agent scans them sequentially and sends one bounded batch at a time without holding more than a single batch in RAM. If transmission fails, it sends `ABORT`—otherwise the server would wait indefinitely and leave the UI stuck in a "transferring heap" state.

**Heap snapshots are never transferred automatically.** Walking the heap is a stop-the-world operation that can pause a multi-gigabyte JVM for several seconds to tens of seconds, so it is triggered only when a user explicitly requests a heap dump.

### LOG

```
varint  level (0 = debug, 1 = info, 2 = warn, 3 = error)
varint  timeNanos
text    message
```

### COMMAND and COMMAND_REPLY

```
COMMAND:        varint commandId, varint commandCode, text argument
COMMAND_REPLY:  varint commandId, varint success, text message
```

`commandId` correlates requests and responses when multiple commands are in flight (for example, rapid consecutive clicks in the UI).

Command codes are defined as `CMD_*` in `WireProtocol`, with short names in `LiveFrames.commandName`. The meaning of `argument` depends on the command (e.g., file path for saving a snapshot, label for adding a bookmark, or empty string when unused).

**Reply messages must be directly displayable to users.** When an action cannot be performed, explain why—for example, `"Sampling interval can only be set at attach time with interval= and cannot be changed at runtime"`—rather than returning a generic `"failed"`.

## 4. Protocol Evolution Rules

**New fields may only be appended to the end of a record—never inserted in the middle, and never changing the type of an existing field.** Readers decode strictly by field position; inserting a field mid-record silently shifts every subsequent field into valid-looking corrupted numbers rather than throwing an error.

Breaking layout changes require bumping `PROTOCOL_VERSION`. On version mismatch, the server rejects the handshake immediately and includes both versions in the rejection message.

Readers ignore unrecognized trailing fields within base records so that a newer agent connecting to an older server remains usable for all fields the older server understands.

## 5. Common Recording Extensions and Compatibility

Call Tracer, Complexity Analysis, and Probe Details extend protocol version 1 using new optional frames and independent layouts without modifying base frame layouts. For per-channel payload fields and semantics, see [Call Tracer](call-tracer.md), [Complexity Analysis](complexity.md), and [Probe Details](probe-details.md).

| Channel | Snapshot Section / Live Frame | `start` / `stop` / `clear` / `configure` Command Codes |
|---|---|---|
| Call Tracer | 27 / 22 | 24 / 25 / 26 / 27 |
| Complexity Analysis | 28 / 23 | 28 / 29 / 30 / 31 |
| gRPC / Class Loading Details | 29 / 24 | 32 / 33 / 34 / 35 |

Each incoming extension payload must pass its dedicated codec validation (layout version, byte length, field bounds, and cross-field consistency) before replacing the retained window. A malformed frame preserves the previous valid window, increments invalid-frame counters, and closes the bad connection; stale generations or lower sequence numbers within the same generation never overwrite newer data. Reconnects may replay the current window without the reader double-counting replayed records as new events. Collector-side drops, export-window evictions, and protocol-invalid frames are distinct facts and must never cancel out or mask one another.

Older servers ignore unknown optional frames. When a newer server connects to an older agent, it must explicitly report the extension capability as unavailable rather than interpreting an uncollected channel as an empty window. Bridge version mismatches between a newer Java agent and an older native library reject extension registration; an older Java agent paired with a newer native library emits no unregistered payloads. Control commands execute only when the capability is ready, the connection is active, and the current recording state permits the transition. gRPC details are additionally gated by startup gRPC probe configuration and the global probe recording toggle.

`TRACE_SPANS` (frame 19) keeps its original layout. Its `flags` field adds `WAIT_MEASURED = 0x100` and `WAIT_INCOMPLETE = 0x200` solely to express wait measurement completeness within the local JVM; outbound W3C `traceparent` headers propagate only the low 8 bits. Legacy spans lacking `WAIT_MEASURED` are treated as unmeasured. Observed wait intervals are merged by union; wall-clock duration minus measured wait time does not represent CPU time. See [Request Tracing](request-tracing.md) for completeness definitions.
