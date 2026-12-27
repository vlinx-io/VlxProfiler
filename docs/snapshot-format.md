# vlx Snapshot File Format v1

- Created: 2026-08-16 19:05
- Updated: 2026-12-27 17:13

This document specifies the base layout and extension index shared between the native agent (C++ writer) and the analysis engine (Java reader). Both sides must follow the exact same encoding conventions; full field definitions for sections 27-29 are specified by their dedicated codec contracts linked below.

## 0. General Conventions

Multi-byte fixed-width integers in the file header, section table, and base sections use **little-endian** byte order. Little-endian is chosen because all target platforms (x86_64, ARM64) are natively little-endian, allowing direct memory mapping on read/write without byte swapping.

Variable-length unsigned integers are denoted `varint` and follow the Protocol Buffers encoding: the low 7 bits of each byte carry payload bits, and the most significant bit is 1 if more bytes follow. Signed variable-length integers are denoted `svarint`, encoded by applying zigzag transformation (`(n << 1) ^ (n >> 63)`) before `varint` encoding.

Strings in base sections are referenced by **string pool index**. Sections 27-29 use self-contained dictionaries or length prefixes decoded by their dedicated codecs. Because the file header and `META` section appear before the string pool, their strings are stored inline (`varint length + UTF-8 bytes`).

Timestamps of base events are recorded as **nanoseconds since the snapshot start time** and are **delta-encoded** within each event stream: each event stores the difference from the previous event. Because events are already ordered chronologically, deltas are almost always small integers and typically take only 1 to 2 bytes as `varint`, compared to 8 bytes for absolute timestamps.

## 1. File Header (48 bytes, fixed)

| Offset | Length | Field | Description |
|---|---|---|---|
| 0 | 8 | magic | `56 4C 58 53 4E 41 50 0A`, i.e. `VLXSNAP\n` |
| 8 | 2 | versionMajor | Currently `1`. Different major versions are incompatible; the engine must refuse to open them |
| 10 | 2 | versionMinor | Currently `0`. Minor versions only add new sections; older engines simply skip unknown sections |
| 12 | 4 | flags | Bit 0: contains heap snapshot; Bit 1: data was dropped during recording; remaining bits reserved as 0 |
| 16 | 8 | createdAtMillis | Unix timestamp in milliseconds when the snapshot was created |
| 24 | 8 | baseNanos | Time baseline; all event timestamps are relative to this value |
| 32 | 8 | sectionTableOffset | Byte offset of the section table within the file |
| 40 | 4 | sectionCount | Number of entries in the section table |
| 44 | 4 | reserved | Set to 0 |

The section table is placed at the end of the file rather than the beginning because the agent writes sections in a streaming fashion and only knows a section's final length after writing it. Placing the section table at the front would require rewriting earlier bytes, which is impossible when streaming to a pipe or socket. Appending the section table after all sections requires backfilling only `sectionTableOffset` in the header: regular files can seek back and patch it, while non-seekable streams (such as pipes) can be patched by the receiver once transfer completes.

## 2. Section Table (40 bytes per entry)

| Offset | Length | Field | Description |
|---|---|---|---|
| 0 | 4 | type | Section type ID; see `VlxFormat` |
| 4 | 4 | compression | `0` = uncompressed, `1` = deflate |
| 8 | 8 | offset | Starting byte offset of the section payload in the file |
| 16 | 8 | storedLength | Actual byte length stored in the file (after compression) |
| 24 | 8 | rawLength | Uncompressed byte length; identical to `storedLength` when uncompressed |
| 32 | 8 | elementCount | Number of records in this section, useful for pre-allocation |

**Heap object and reference edge sections are always uncompressed** (types 12 and 13). The analysis engine memory-maps them directly: a heap snapshot spanning tens of gigabytes cannot be decompressed wholesale into memory and must be paged on demand via `mmap`. All other sections are much smaller and benefit significantly from compression, so they use deflate.

When `compression` is `1`, the section payload is a **zlib-wrapped deflate stream** (RFC 1950 `zlib` format, not raw RFC 1951 deflate). Both `java.util.zip.Inflater` on the reader side and zlib `deflateInit` on the writer side default to RFC 1950 without extra configuration. `storedLength` is the byte length of this stream in the file, and `rawLength` is the decompressed byte length.

The writer compresses in streaming chunks: as soon as a small block fills up, it compresses and flushes it without holding the entire section in memory. This is critical for the agent running inside the target JVM, where buffering a full section before compressing would scale memory usage linearly with data volume.

For very small sections, the compressed output may be a few bytes larger than the uncompressed input (the zlib header and trailer checksum add around a dozen bytes). This is normal; readers must honor the `compression` flag and never infer compression by comparing `storedLength` and `rawLength`.

**Compression level is not part of the contract.** Any valid deflate level produces a conformant stream that readers handle identically, so writers are free to choose their own level independently. Both sides currently use zlib's default level.

One empirical measurement worth recording here: **decompression time is essentially independent of compression level**. For the same 292 MB dataset, decompressing output produced at level 1 took 235 ms versus 238 ms for level 6. Tuning compression level will not speed up snapshot loading.

## 3. Section Payload Encodings

### 3.1 META (type=1)

Does not depend on the string pool; keys and values are stored inline.

```
varint  entryCount
per entry:
  varint + bytes   key (UTF-8)
  varint + bytes   value (UTF-8)
```

Keys required by convention: `jvm.version`, `jvm.vendor`, `jvm.args`, `process.pid`, `process.name`, `agent.version`, `os.name`, `os.arch`, `cpu.count`, `recording.startMillis`, `recording.durationNanos`, `sampling.intervalNanos`, `alloc.samplingBytes`.

#### Recording Limit Keys

Long-running recordings cannot accumulate data in memory indefinitely, so the agent enforces limits on event tables and virtual thread registration. Whenever a limit takes effect, the snapshot is missing data, and the exact drop count must be recorded: **data loss must always be visible to the user and never silently discarded**.

All values are decimal strings. Older snapshots lack these keys; readers treat missing keys as "no limit configured, nothing dropped".

| Key | Meaning |
|---|---|
| `limits.maxEvents` | Maximum number of records in the event tables (`0` means unlimited) |
| `limits.maxEventBytes` | Estimated memory cap in bytes for event tables inside the agent (`0` means unlimited) |
| `limits.maxVirtualThreads` | Maximum number of individually registered virtual threads (`0` means unlimited) |
| `events.droppedByLimit` | Total number of events rolled off due to hitting limits |
| `events.trimCount` | Total number of trim operations performed |
| `events.retainedFromNanos` | Earliest timestamp remaining in the event tables after trimming, relative to `baseNanos`; used by the UI to indicate the cutoff before which events were evicted |
| `threads.virtualOverflowCount` | Number of virtual threads merged into the aggregation bucket after exceeding the limit (see Section 3.5) |

#### Marked Heap Keys

Heap marking records which objects already existed at a given point in time so that a subsequent heap snapshot can distinguish newly allocated objects. Per-object membership is stored in bit 1 of `HEAP_OBJECTS.flags` (see Section 3.12), while `META` stores the summary counters.

Older snapshots lack these keys; readers treat their absence identically to `heap.marked=false`.

| Key | Meaning |
|---|---|
| `heap.marked` | Whether heap marking was performed before capturing this heap snapshot (`true` or `false`) |
| `heap.markedObjects` | Number of objects present in the heap at the moment of marking (present only when `heap.marked=true`) |
| `heap.markTimeNanos` | Timestamp of the mark operation on the recording timeline, relative to `baseNanos` (present only when marked) |
| `heap.newSinceMark` | Number of objects in this heap snapshot allocated after the mark (present only when marked) |

`heap.marked` is mandatory: bit 1 of `flags` is always 0 in an unmarked snapshot. If the reader did not know whether marking had occurred, it would report the entire heap as newly allocated—producing plausible-looking numbers with no indication that they are bogus.

`heap.newSinceMark` is redundant (it can be recomputed by scanning the object table) and is included as a cross-check: a mismatch indicates that writer and reader disagree on bit 1 of `flags`.

#### Reference Field Name Keys

| Key | Meaning |
|---|---|
| `heap.refFieldNames` | Whether the 24-bit field in `HEAP_REFS` holds a string pool index (`true` or `false`) |

**This key is mandatory.** Early agent builds wrote JVMTI **field indices** into those 24 bits instead of string pool indices—capturing the index during the walk without implementing the name resolution pass. Both formats look identical on disk; looking up a raw field index in the string pool returns unrelated strings (observed returning thread names like `main` and `Reference Handler`).

When the key is absent, readers distinguish two snapshot origins: snapshots containing `agent.version` in `META` are legacy agent snapshots and are treated as having unresolved field indices (`false`); snapshots without `agent.version` were imported from external formats (HPROF, PHD), where field names were written directly as string pool indices (`true`).

When event tables hit their limit, the agent **drops the oldest records and continues recording** rather than stopping. Users inspecting a profile are almost always investigating the most recent incident; stopping when full would leave the incident outside the captured window.

Trimming cuts by **time window**: all event tables (CPU samples, allocation samples, monitor events, thread state transitions) discard records from the same time span together so that all views remain aligned to the same time range. Trimming tables independently could leave CPU samples starting at minute 3 while allocation samples start at minute 5, producing contradictory cross-view results. GC events, bookmarks, and telemetry are excluded from trimming because their volume is bounded by time and cannot grow out of control.

Trimming does not rewrite timestamps: surviving events keep their original timestamps, so the timeline shows an empty prefix corresponding to the evicted range. Likewise, the sampling quality keys (`sampling.*`) reflect capture-time success rates and do not change when trimming occurs; the number of events actually stored in the snapshot is given by each section's `elementCount` in the section table.

Whenever `events.droppedByLimit` or `threads.virtualOverflowCount` is non-zero, bit 1 of the file header `flags` (data dropped during recording) is also set. Bit 1 signals that the snapshot is incomplete; these `META` keys explain whether drops came from buffer overflow or configured limits.

#### Virtual Thread Mount Tracking Keys

| Key | Meaning |
|---|---|
| `vthread.trackMounts` | `true` / `false`, indicating whether mount tracking **actually took effect**. This reflects runtime status rather than user intent: if the JVM does not support the two extension events, setting `vthreadmount=true` has no effect. Section 3.26 exists only when this is `true`, and CPU sample attribution changes accordingly |
| `vthread.mountEvents` | Number of mount events received (written only when enabled) |
| `vthread.unmountEvents` | Number of unmount events received |
| `vthread.mountEventNanos` | Total nanoseconds spent inside mount and unmount callbacks |
| `vthread.mountOrphans` | Number of mount/unmount events whose virtual thread had no matching record; should be 0 or very small—large values indicate accounting gaps |
| `vthread.noCarrier` | Number of unmount events where the carrier thread's state could not be resolved; non-zero values mean some samples were briefly attributed to an already-unmounted virtual thread |

#### Sampling Quality Keys

This group answers one question: **how much data did this profile miss?** Sampling inherently drops some events, and without explicit metrics the user only sees an incomplete flame graph with no idea how reliable it is. Recording these counters in the snapshot lets the UI report actual sampling coverage honestly.

All values are decimal strings. Counter keys may be absent when the corresponding sampler is disabled; the UI must handle missing keys gracefully.

| Key | Meaning |
|---|---|
| `sampling.signalsReceived` | Total number of sampling signals received (for the JVMTI sampler, the number of timer rounds triggered) |
| `sampling.samplesRecorded` | Number of samples successfully recorded |
| `sampling.samplesDroppedBuffer` | Number of samples dropped because the handoff buffer was full |
| `sampling.noThreadIdentity` | Number of signals discarded because the thread identity could not be resolved |
| `sampling.traceFailed` | Total number of failed stack walks |
| `sampling.traceFailedByCode` | Failure counts grouped by error code, formatted as `code:count` separated by commas (e.g. `-3:281,-5:12`). Codes may be `0` (see below), so do not assume all codes are negative |
| `sampling.backtraceGuarded` | Number of stack walks rescued by the signal-safe jump guard (which would otherwise have crashed the JVM) |
| `sampling.backtraceGuardedByReason` | Guarded backtrace counts grouped by reason, formatted as `reason:count` separated by commas |
| `sampling.coverageRaw` | `samplesRecorded / signalsReceived`, decimal in `[0, 1]` formatted to 4 decimal places |
| `sampling.coverage` | Effective coverage excluding non-Java threads (formula below) |
| `sampling.safepointBias` | `none` or `possible`. Signal-based sampling writes `none`; JVMTI sampling writes `possible` |

`backtraceGuarded` is always written under signal sampling, even when `0`—"the guard was active and never triggered" is itself meaningful diagnostic information. JVMTI sampling has no such guard and omits the key entirely: absence means "not applicable", whereas `0` means "active, zero triggers". `backtraceGuardedByReason` is omitted when there are no reasons to report.

The reason labels in `backtraceGuardedByReason` match the five guarded-unwind pseudo-frame names shown in the Flame Graph: `stack bounds exceeded`, `unreadable compiled frame`, `suspected continuation boundary`, `misaligned frame address`, and `unknown invalid memory access`. Using identical names is deliberate—when the UI displays a reason count, the user can immediately locate the corresponding pseudo-frame in the Flame Graph. None of the names contain commas or colons, so parsers can split directly on those delimiters.

**Difference between the two counts.** `backtraceGuarded` counts how many times the signal handler caught a fault on the spot, whereas the Flame Graph pseudo-frames reflect how many of those records actually made it into the snapshot after passing through the handoff ring buffer (which can drop when full). Therefore `backtraceGuarded` is always greater than or equal to the pseudo-frame count. Use `backtraceGuarded` to measure how many near-crashes occurred, and the pseudo-frames to explain what appears in the Flame Graph.

**Why two coverage metrics exist.** Profiling signals are delivered to the process and dispatched by the OS kernel to an arbitrary thread. A JVM contains many non-Java threads (GC, JIT compiler, VM threads) that have no Java stack to walk—empirically roughly half of all signals hit them. Consequently, `coverageRaw` hovers around `0.5` even during a completely healthy recording; surfacing it directly as the primary coverage metric would trigger constant false alarms.

`sampling.coverage` excludes those non-Java signals from the denominator:

```
denominator = signalsReceived - noThreadIdentity - (counts for error codes 0, -3, -4)
sampling.coverage = samplesRecorded / denominator
```

**Why exactly those three codes are excluded.** Their meanings follow `AsgctErrorText` in `sampler_signal.cpp`, which mirrors HotSpot's `ticks_*` enum:

| Code | Meaning | Excluded? |
|---|---|---|
| `0` | Thread currently has no Java stack | Yes |
| `-3` | Thread is not in Java code; state unknown | Yes |
| `-4` | Thread is not in Java code; stack not walkable | Yes |
| `-5` | Thread **is** in Java code; state unknown | No |
| `-6` | Thread **is** in Java code; stack not walkable | No |

The boundary is simple: was the thread executing Java code at the moment of the signal? The first three codes indicate it was not (e.g., GC or JIT compiler threads), which is outside the sampler's control and should not penalize coverage. The last two codes indicate the thread was in Java code yet the stack could not be walked—a genuine lost sample that must stay in the denominator so the metric exposes it.

In a healthy recording, `sampling.coverage` should be close to `1.0`. A noticeably lower value points to a real issue—most commonly stub-heavy workloads or very short methods where `AsyncGetCallTrace` drops heavily. **The UI should evaluate health using `coverage` and expose `coverageRaw` in diagnostic details.** Recommended threshold: warn in the CPU view header when `coverage < 0.8`, suggesting `-XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints` or cross-checking with the JVMTI sampler. When `safepointBias` is `possible`, explain it separately: the JVMTI sampler does not suffer from unwind drops, but it has safepoint bias—a fundamentally different distortion.

**The JVMTI sampler omits both coverage keys.** Because each timer round captures all threads at once, `samplesRecorded / signalsReceived` represents the average number of threads sampled per round (often greater than `1`), not a coverage ratio. Writing a misleading value is worse than omitting it, so both keys are absent; the UI recognizes absence as "not applicable" and relies on `safepointBias` instead. `signalsReceived`, `samplesRecorded`, and `traceFailed` are still written for diagnostics.

**Pseudo-frames are not stored here.** Pseudo-frames generated on unwind failures (such as `vlx.Unwind.unknownJavaState`) are registered in the method table and appear in call stacks just like real methods, making them directly visible in the Flame Graph. These `META` keys provide aggregate totals so the UI can summarize sampling trustworthiness without expanding the Flame Graph.

### 3.2 STRINGS (type=2)

```
varint  stringCount
per entry:
  varint + bytes   UTF-8 content
```

Zero-based indexing. All `strIdx` fields in other sections refer to this table. Index `0` is always the empty string by convention, allowing "absent" to be uniformly represented by `0` without an extra presence flag.

### 3.3 METHODS (type=3)

```
varint  methodCount
per entry:
  varint  classNameStrIdx
  varint  methodNameStrIdx
  varint  signatureStrIdx     JVM internal descriptor, e.g. (Ljava/lang/String;)V
  varint  sourceFileStrIdx    0 if unavailable
  varint  flags               Bit 0: native; Bit 1: synthetic; Bit 2: inlined after compilation
```

Method ID equals the zero-based record index.

### 3.4 CLASSES (type=4)

```
varint  classCount
per entry:
  varint  nameStrIdx          JVM internal name, e.g. java/lang/String
  varint  classLoaderStrIdx   Class loader description string; 0 for bootstrap class loader
  varint  instanceSize        Shallow size of an instance; 0 for array classes
  varint  superClassId + 1    0 if no superclass
  varint  flags               Bit 0: array class; Bit 1: interface; Bit 2: primitive array
```

Class ID equals the zero-based record index.

### 3.5 THREADS (type=5)

```
varint  threadCount
per entry:
  varint   nameStrIdx
  varint   groupStrIdx
  svarint  osThreadId          -1 for virtual threads
  varint   startTimeNanos      Relative to baseNanos
  varint   flags               Bit 0: daemon; Bit 1: virtual thread; Bit 2: existed before recording started;
                               Bit 3: virtual thread aggregation bucket
```

Thread ID equals the zero-based record index. Note that this is not the JVM thread ID: because applications can create millions of virtual threads, using JVM thread IDs as array indices would waste enormous space, so the agent maintains an internal remapping table.

#### Bit 3: Virtual Thread Aggregation Bucket

Virtual thread registration is capped (`limits.maxVirtualThreads`, default 100,000). Once the cap is reached, the agent stops creating individual thread entries and attributes all subsequent virtual threads to a **single** synthetic entry—the aggregation bucket. Its `flags` have both bit 1 and bit 3 set, `osThreadId` is `-1`, and its name is `Virtual threads over limit (aggregated)`.

At most one aggregation bucket exists per snapshot. The number of virtual threads folded into it is recorded in `META` under `threads.virtualOverflowCount`. CPU and allocation samples attributed to overflowed virtual threads carry the bucket's `threadId`.

**This entry is not a real thread.** The UI must detect bit 3 and render it separately rather than mixing it into the real thread list as a long-running thread—its `startTimeNanos` is merely when the bucket was created, and a thread state timeline for it is meaningless.

Rationale: in a 15-minute stress benchmark, a target workload created 15.2 million virtual threads, bloating the thread table alone to 171 MB—most of the snapshot. Capping registration bounds memory while the aggregation bucket ensures **the overflow remains visible** rather than silently disappearing.

### 3.6 STACKS (type=6) — Call Stacks Stored as a Tree

This is the most space-critical section in the format. Call stacks heavily share common prefixes (for example, all HTTP requests share the same web container frames at the bottom), so storing each stack flat would be prohibitively wasteful. Storing them as a prefix tree where each node records only `(parentId, methodId, ...)` compresses every call stack down to a single leaf node ID.

```
varint  nodeCount
per entry:
  varint   parentId       0 for a root node; otherwise actual parent node ID = parentId - 1
  varint   methodId
  svarint  lineNumber     -1 if unknown
  varint   bci            Bytecode index; 0 if unknown
```

Node ID equals the zero-based record index. **Parent nodes must appear before their children**, allowing the reader to reconstruct the tree in a single sequential pass with no backpatching. The agent naturally satisfies this invariant because nodes are allocated from the bottom of the stack upward.

To reconstruct a call stack, start at the leaf node ID and walk the `parentId` chain to the root; the resulting method sequence runs **from top of stack (callee) to bottom of stack (caller)**.

### 3.7 CPU_SAMPLES (type=7)

```
varint  sampleCount
per entry:
  varint  timeDelta       Nanoseconds since the previous sample
  varint  threadId
  varint  stackId         Leaf node ID in STACKS
  varint  threadState     See thread state constants in VlxFormat
  varint  weight          Nanoseconds of CPU time represented by this sample
```

`weight` is needed because sampling intervals are not perfectly uniform: under heavy load, timers may fire late, and attributing a fixed nominal interval to each sample would distort total time. The agent records the actual elapsed duration so summing `weight` yields accurate totals.

### 3.8 ALLOC_SAMPLES (type=8)

```
varint  sampleCount
per entry:
  varint  timeDelta
  varint  threadId
  varint  stackId
  varint  classId
  varint  size            Bytes allocated by this sample
  varint  scale           Estimated number of actual allocations represented by this sample
  varint  flags           Bit 0: allocated outside TLAB
```

`scale` supports statistical reconstruction. Allocation rates are far too high to record every allocation without crippling the application, so sampling triggers at byte-interval thresholds (default every 512 KB allocated). Summing `size * scale` estimates total allocated bytes.

### 3.9 TELEMETRY (type=9)

```
varint  channelCount
per channel:
  varint  channelId
  varint  pointCount
  per point:
    varint   timeDelta
    svarint  valueDelta    Delta relative to the previous point in this channel
```

Telemetry series change gradually (for instance, heap usage changes by only a few megabytes between 2-second ticks), so delta encoding compresses most points to 2 or 3 bytes.

### 3.10 THREAD_STATES (type=10)

```
varint  recordCount
per entry:
  varint  timeDelta
  varint  threadId
  varint  newState
```

Recorded only on state transitions, not by periodic polling.

### 3.11 MONITOR_EVENTS (type=11)

```
varint  eventCount
per entry:
  varint  timeDelta
  varint  eventType        0 = blocked on monitor, 1 = waiting on monitor
  varint  threadId         Thread that blocked or waited
  varint  ownerThreadId+1  0 if lock owner is unknown
  varint  monitorClassId
  varint  monitorObjectId  Lock identity hash used to correlate events on the same monitor;
                           **NOT an object ID in HEAP_OBJECTS—the two ID spaces do not match**
  varint  durationNanos
  varint  stackId
```

**Why this field is not a heap object ID.** Heap object IDs are assigned on the fly during a heap walk, whereas monitor events happen before any walk—and most snapshots never perform a heap walk at all. Correlating the two would require holding a JNI global reference to every contended monitor until shutdown, which would intentionally leak objects in the target JVM. Storing the identity hash correlates events on the same lock without causing retention, though it cannot be looked up in the Heap Walker. The field name `monitorObjectId` is retained for compatibility across both reader and writer implementations.

### 3.12 HEAP_OBJECTS (type=12, uncompressed, fixed-length records)

```
u64  objectCount
u32  recordSize (currently 24)
u32  reserved
24 bytes per record:
  u32  classId
  u32  shallowSize
  u64  refStart      Starting index in HEAP_REFS
  u32  refCount      Number of outgoing references from this object
  u32  flags         Bit 0: GC root; Bit 1: pre-existing ("old") object present at heap mark time; Bit 2: Class object
```

**Bit 1 is meaningful only in snapshots captured after heap marking.** In unmarked snapshots bit 1 is `0` for every object, so `bit 1 == 0` does not mean "newly allocated". Readers must check `heap.marked` in `META` (Section 3.1) to distinguish the two cases.

Object ID equals the zero-based record index. **The agent tags every object with a monotonically increasing ID during the heap walk**, enabling direct array-index lookup in the analysis engine without hash tables—a decisive performance advantage on heaps with tens of millions of objects.

Fixed-length uncompressed records allow the engine to `mmap` the section and access arbitrary objects in `O(1)` without loading the entire section into RAM.

The maximum object count is `2^32 - 1`. At a minimum of 16 bytes per JVM object, this covers heaps up to roughly 68 GB; larger heaps will require a v2 format with 64-bit object IDs.

### 3.13 HEAP_REFS (type=13, uncompressed, fixed-length records)

```
u64  refCount
u32  recordSize (currently 8)
u32  reserved
8 bytes per record:
  u32  targetObjectId
  u8   refKindAndStrength   Low 5 bits: reference kind (VlxFormat REF_* constants);
                            High 3 bits: reference strength (REF_STRENGTH_*)
  u24  nameStrIdx           Field name index in the string pool; 0 for array elements
```

**Pay close attention to the bit layout of the second 32-bit word—it is LSB-first.** After reading the 32-bit value in little-endian order: `& 0x1F` is the reference kind, `(val >>> 5) & 0x7` is the reference strength, and `val >>> 8` is `nameStrIdx`. An earlier writer bug placed the kind in the high 8 bits instead, causing every edge in real snapshots to decode with the wrong kind (for example, array element edges showing up as fields). Both sides must strictly follow this layout.

**Why reference strength shares this byte:** `HEAP_REFS` is the largest section in the format—a 100M-object heap has ~300M edges, so adding 4 bytes per record would add 1.2 GB. With 10 reference kinds and 5 strength levels, 8 bits easily hold both without changing record size.

Strength values: `0` = strong, `1` = soft, `2` = weak, `3` = phantom, `4` = finalizer. **Legacy snapshots are automatically compatible**: those 3 bits were `0` (strong), and all existing kind values are `< 32`, requiring no version check.

Retained Size calculations must respect strength: a large cache held only via `SoftReference` can be reclaimed by the JVM under memory pressure, so counting it toward a strong dominator's Retained Size would produce false leak suspects.

Outgoing edges are grouped contiguously by source object, located via `refStart` and `refCount` in `HEAP_OBJECTS`. Traversing an object's outgoing references requires no secondary index—just a sequential scan over a contiguous slice.

24 bits for `nameStrIdx` support up to ~16.7 million distinct strings, far more than the number of distinct field names in any JVM.

**Interpret `nameStrIdx` together with `heap.refFieldNames` in `META`** (Section 3.1): when `false` or absent on legacy agent snapshots, those 24 bits contain a raw JVMTI field index rather than a string pool index. Moreover, only instance field and static field edges carry field names; all other reference kinds store `0`.

The agent resolves field names after the heap walk finishes: JVMTI lookup functions cannot be invoked inside `FollowReferences` callbacks, so the agent records field indices during the walk and resolves `(class, fieldIndex) -> name` after the JVM resumes while merging the reference table. Thus name resolution adds zero stop-the-world pause time.

### 3.14 HEAP_ROOTS (type=14)

```
varint  rootCount
per entry:
  varint  objectId
  varint  rootType
  varint  threadId + 1     0 if not associated with a thread
  varint  stackId + 1      0 if no stack trace
```

### 3.21 HEAP_PRIMITIVES (type=21, uncompressed, fixed-length records)

```
u64  recordCount
u32  recordSize (currently 16)
u32  reserved
16 bytes per record (sorted in ascending order of objectId):
  u32  objectId
  u32  value        Meaning depends on the object's class (see table below)
  u64  hash         64-bit FNV-1a hash of String content; always 0 for other types
```

The semantics of `value` are determined by the object's class, avoiding an extra type tag field:

| Object Type | `value` | `hash` |
|---|---|---|
| Arrays (including primitive arrays) | Array length | `0` |
| `java/lang/String` | Character length | 64-bit FNV-1a hash of content |
| Known collection classes (table below) | Element count | `0` |

**This section is sparse**: only objects with extractable metadata have an entry, at most one per object. Absence of an entry does **not** mean `value == 0`—a zero-length array has an entry with `value = 0`, whereas an unrecorded object has no entry at all. Readers must binary-search by `objectId` and treat misses as "not recorded", never defaulting to `0`.

Like `HEAP_OBJECTS` and `HEAP_REFS`, fixed-length uncompressed records allow the engine to `mmap` and binary-search directly without loading the entire section into memory.

**Disabled by default**; enable with `heap.primitives=true`. A 100M-object heap contains tens of millions of arrays and strings, where 16 bytes per record adds hundreds of megabytes, and this section is only needed for Heap Walker Inspections. `heap.primitives` in `META` records whether it was enabled so readers can distinguish "disabled by config" from "older agent without support".

Array lengths are captured directly from the `FollowReferences` callback's `length` parameter with no extra heap walk; String lengths and hashes come from `string_primitive_value_callback`; collection element counts come from `primitive_field_callback` using a precomputed `(class -> fieldIndex)` lookup table built before the walk.

**Supported collection classes and field names** must stay in sync between `kSizeFields` in `heap_dumper.cpp` (writer) and `EmptyCollectionInspection.KNOWN` (reader):

| Class | Field |
|---|---|
| `java/util/ArrayList` | `size` |
| `java/util/LinkedList` | `size` |
| `java/util/HashMap` | `size` |
| `java/util/LinkedHashMap` | `size` |
| `java/util/TreeMap` | `size` |
| `java/util/IdentityHashMap` | `size` |
| `java/util/WeakHashMap` | `size` |
| `java/util/PriorityQueue` | `size` |
| `java/util/Vector` | `elementCount` |
| `java/util/Hashtable` | `count` |

Classes omitted from this table are excluded deliberately: `ArrayDeque` computes size from `head` and `tail`; `ConcurrentHashMap` distributes counts across `baseCount` and `counterCells`; `HashSet` stores its count inside its backing `HashMap`. Guessing a value would produce wrong numbers, which is worse than omitting them.

### 3.22 HEAP_STRING_SAMPLES (type=22)

```
varint  sampleCount
per entry:
  u64     hash        Same 64-bit FNV-1a algorithm used in HEAP_PRIMITIVES
  varint  strIdx      Index of the string content in the string pool
```

**Why string samples are stored:** reporting "120,000 duplicate strings" without showing what those strings actually contain is unhelpful, yet dumping millions of full string bodies would bloat the snapshot. Instead, the agent retains sample content for up to 4,096 distinct hashes by default (configurable via `VLX_HEAP_STRING_SAMPLES`) and skips strings longer than 256 bytes—duplicated strings are overwhelmingly short (status codes, type names, URL templates).

**Sampling is first-seen, not top-frequency.** True duplication frequencies are unknown until the entire heap walk finishes, by which time string payloads are no longer available, and a second heap walk is not worth the pause cost. High-frequency duplicates almost always appear among the first few thousand distinct strings anyway. This bias must remain transparent: for hashes absent from the sample table, the inspection reports duplicate count and wasted bytes without fabricating sample text.

Hashes are stored as fixed 8-byte `u64` rather than `varint` because uniformly distributed 64-bit hashes average 9-10 bytes in `varint` encoding.

### 3.15 GC_EVENTS (type=15)

```
varint  eventCount
per entry:
  varint  timeDelta
  varint  durationNanos
  varint  collectorNameStrIdx
  varint  causeStrIdx
  varint  heapUsedBefore
  varint  heapUsedAfter
  varint  flags            Bit 0: Full GC (stop-the-world)
```

`timeDelta` and `durationNanos` are recorded with nanosecond precision by native JVMTI callbacks. The remaining four fields (collector name, cause, heap before/after) cannot be queried inside those callbacks because JVMTI restricts GC callbacks to a tiny safe-for-GC-callback subset. Instead, the Java side extracts them from `GarbageCollectorMXBean` notifications and pairs them with native pause events when writing the snapshot using a 50 ms matching window.

Unmatched events leave those four fields at `0` (string index `0` is empty). `META` records `gc.named` (matched count) and `gc.detailUnmatched` (unmatched notification count). A non-zero `gc.detailUnmatched` is normal: JVMTI fires only for stop-the-world collections, whereas `GarbageCollectorMXBean` emits notifications for every collection including concurrent phases.

### 3.16 PROBE_EVENTS (type=16)

```
varint  eventCount
per entry:
  varint  timeDelta
  varint  probeId
  varint  threadId
  varint  stackId
  varint  durationNanos
  varint  payloadStrIdx     Probe description string, e.g. normalized SQL statement
  varint  controlObjectId+1 0 if not associated with a control object
  varint  flags
```

The byte layout is unchanged; the notes below clarify field semantics.

`probeId` is assigned sequentially by the Java-side probe registry in registration order. The numeric ID carries no intrinsic meaning; probe names are stored in `META` under `probe.<id>.name` and `probe.<id>.displayName` rather than in a dedicated section because only two strings per probe are needed.

Bit layout of `flags`:

| Bits | Meaning |
|---|---|
| 0-7 | Probe-specific event kind (for JDBC: `0` = query, `1` = update, `2` = batch) |
| 8 | Call exited by throwing an exception |
| 9 | No call stack was captured for this event |

Event kind occupies the low 8 bits of `flags` so distinct operations under the same probe (e.g., slow queries vs. slow batch inserts) can be analyzed separately without adding another column.

Bit 9 is essential: `stackId` does not use `+1` encoding, so writing `0` when stack capture is disabled would point to node `0` in `STACKS`, attributing unrelated methods to the probe event in the UI. Because probe stack capture is configurable (`probestack=`), events without stacks are common and must be flagged explicitly.

The accumulated timestamp from `timeDelta` represents the **start time** of the call, not the end time, so a 1 ms SQL call aligns accurately from its start on the timeline.

`payloadStrIdx` points to the **normalized template** rather than the raw statement. Normalization runs in the agent before writing—deferring it to the analysis engine would force hundreds of thousands of raw strings into the snapshot instead of a few dozen templates.

For each template, one concrete raw example is preserved in `META` under key `probe.sample.<templateStrIdx>`, whose value is the **string pool index of that example**. Storing the index avoids duplicating text that is already compressed in the string pool. Only the first seen example per template is stored, capped at 500 entries to prevent an unnormalized pathological pattern from bloating `META`.

Probes may attach custom metadata in `META` under `probe.<id>.<customKey>`. Currently two probes use this: custom probes report user-defined status and measured payload extraction overhead, while the AI probe reports total token consumption (`tokens.calls`, `tokens.prompt`, `tokens.completion`, `tokens.total`).

The AI probe writes token counts to `META` rather than per-event records because token counts are only known after the response returns, whereas method-exit instrumentation captures duration without intercepting full return payloads; adding a numeric column per probe event would break the section layout, while total token usage across the recording is the primary metric users inspect first.

`controlObjectId` links events to long-lived Control Objects (such as database connections and sockets) for leak detection (see Section 3.20).

### 3.19 PROBE_SPLITS (type=19)

```
varint  eventCount
per entry:
  varint  splitStrIdx     Split context owning this event; 0 if not within any split
```

**This section is a parallel array to `PROBE_EVENTS`**: entry `n` corresponds to entry `n` of section 16, and both sections must have the same count. Readers read both sections together; if section 19 is missing or shorter, missing entries default to `0`.

Using a separate section instead of adding a field to `PROBE_EVENTS` preserves backward compatibility: inserting a field into section 16 would misalign all existing snapshots, causing newer readers to silently decode plausible garbage. Adding a new section is purely additive, so older readers simply skip it and lose only split grouping.

`splitStrIdx` points to a **normalized endpoint template** in the string pool, such as `GET /user/{}/order/{}`. It answers "which endpoint issued this SQL query?"—grouping by `splitStrIdx` ranks endpoints by total latency, while grouping by `(splitStrIdx, payloadStrIdx)` reveals which SQL query is slow under a given endpoint.

A split event itself records its **enclosing (outer)** split context, not itself; outermost requests store `0`. Recording itself would cause a request to nest under itself when grouped by split.

### 3.20 PROBE_CONTROL_OBJECTS (type=20)

```
varint  objectCount
per entry:
  varint  openTimeDelta    Open timestamp delta relative to the previous entry
  varint  controlObjectId  Shares the same ID space as PROBE_EVENTS.controlObjectId
  varint  probeId
  varint  nameStrIdx       Description string, e.g. JDBC connection URL
  varint  closeTimeNanos   0 if still open when recording ended
  varint  openStackId+1    0 if no open stack was captured
  varint  threadId+1       Thread that opened the object; 0 if unknown
```

**Control Objects** represent long-lived resources that must be closed after use, such as database connections and sockets. Tracking them answers whether resources leaked: any object with `closeTimeNanos == 0` remained unclosed at the end of the recording.

Probe events alone cannot answer leak questions: an event reports how long a call took, whereas a leak is a persistent lifecycle state of an unclosed object.

`openStackId` is always captured rather than made optional: knowing a connection leaked without knowing who opened it is unactionable, and because opening a connection already takes milliseconds (TCP handshake, authentication), spending a few microseconds to capture a stack trace is negligible.

### 3.23 EXCEPTIONS (type=23)

```
varint  siteCount
per entry:
  varint  exceptionClassId   Exception class (index into CLASSES)
  varint  throwMethodId      Method where the exception was thrown (index into METHODS)
  varint  location           Bytecode offset within throwMethodId
  varint  stackId+1          Call stack from the first throw; 0 if unavailable
  varint  count              Total number of throws at this site
  varint  firstNanos         Timestamp of first throw
  varint  lastNanos          Timestamp of last throw
  varint  uncaughtCount      Number of throws with no matching catch handler
```

Records are sorted by `count` descending, with ties broken deterministically by `(exceptionClassId, throwMethodId, location)` so repeated exports produce identical ordering (important because indices can appear in URLs).

**This section is pre-aggregated at capture time: one record represents a throw site, not an individual throw.** Many frameworks use exceptions for control flow—`NoSuchMethodException` and `ClassNotFoundException` can fire thousands of times per second on classloading paths. Unaggregated exception recording can inflate snapshots by 40x and evict the data users actually care about. Storing one site record plus a counter handles 10,000 identical throws cleanly.

The trade-off is that **individual throws cannot be inspected**: this section cannot answer the exact timestamp or call stack of a specific throw occurrence, retaining only the first throw's stack as a sample.

Disabled by default; enable explicitly via agent option `exceptions=true`. Accounting is recorded in `META`: `exceptions.seen` (total observed), `exceptions.dropped` (dropped by rate limiting), `exceptions.overCapacity` (dropped because distinct throw sites hit the cap), and `exceptions.maxPerSecond` (configured rate limit). These counters must always be read together—a rate-limited table looks indistinguishable from a complete one without them.

### 3.17 BOOKMARKS (type=17)

```
varint  bookmarkCount
per entry:
  varint  timeNanos
  varint  nameStrIdx
  varint  color            0xRRGGBB
  varint  flags            Bit 0: dashed line
```

### 3.18 THREAD_DUMPS (type=18)

A thread dump is a point-in-time snapshot of where every thread is stopped. It answers a different question from CPU sampling: sampling is statistical (where CPU time went over an interval), whereas a thread dump captures the exact live state when an incident occurs (who is stuck and on whose lock). During a complete deadlock, CPU sampling records nothing because no thread is running, leaving thread dumps as the only source of truth.

```
varint  dumpCount
per dump:
  varint  timeNanos
  varint  labelStrIdx           Label for this dump (e.g. the Trigger name that fired it)
  varint  flags                 Bit 0: includes lock/monitor ownership info
  varint  liveVirtualThreads    Number of live virtual threads at capture time (not listed below)
  varint  threadEntryCount
  per thread entry:
    varint  threadId + 1        0 if this thread is not in THREADS
    varint  stackId + 1         0 if no Java frames were present
    varint  threadState         Same enum values as THREAD_STATES (Section 3.10)
    varint  entryFlags          Bit 0: daemon; Bit 1: virtual thread
    varint  waitObjectId        Identity hash of the monitor this thread is blocked on; 0 if none
    varint  waitClassId + 1     Class of that monitor; 0 if unknown
    varint  waitOwnerThreadId + 1   Thread currently holding that monitor; 0 if unknown
    varint  ownedLockCount
    per owned lock:
      varint  objectId          Monitor identity hash (same ID space as Section 3.11 monitorObjectId)
      varint  classId + 1
```

`elementCount` in the section table records the **number of dumps**, not total thread entries—each dump is a single logical artifact to the user.

**Coverage is limited to platform threads.** JVMTI's `GetAllStackTraces` does not return virtual threads, so no virtual thread entries appear in the list (bit 1 of `entryFlags` is reserved for future JVM support). `liveVirtualThreads` must be recorded accurately: omitting it would make a dump missing hundreds of thousands of virtual threads look identical to an application with only 30 threads.

**Lock identity hashes are not heap object IDs** (see Section 3.11). Thread dumps and monitor events share the same identity hash space, so locks correlate cleanly between the two views.

### 3.24 INSTRUMENT_CALLS (type=24)

Call tree data recorded in Instrumentation mode. Each record represents "thread T executed call path S `invocations` times for a total of `totalNanos`", rather than one record per individual method call—logging every call individually would exhaust memory within seconds because instrumentation intercepts three orders of magnitude more methods than probes.

```
varint  recordCount
per entry:
  varint  stackId          Node ID in the shared STACKS tree (Section 6)
  varint  threadId + 1     0 if thread is unknown
  varint  invocations      Exact invocation count along this call path
  varint  totalNanos       Cumulative elapsed nanoseconds
```

Because instrumentation shares the `STACKS` tree with CPU sampling, the analysis engine renders both datasets with the same Call Tree and Flame Graph views.

**Why this is separate from `CPU_SAMPLES`:** sampling captures "what the stack looked like at a point in time" with estimated weights derived from sampling intervals, whereas instrumentation captures exact invocation counts and measured durations. Mixing the two in one section would make it impossible to tell whether a number was measured or statistically estimated—which is the entire reason Instrumentation mode exists.

`instrument.mode=true` in `META` signals the analysis engine; a single snapshot may contain both sampled and instrumented data because the two modes are toggled independently.

### 3.25 TRACE_SPANS (type=25)

Spans for distributed Request Tracing. A **trace** represents a single request across all processes it traverses and carries one global trace ID; a **span** represents a unit of work within one process, linked together into a trace tree. When a server receives a request it opens a span, and when it calls a downstream service it opens a child span whose parent is the incoming span.

```
varint  spanCount
per entry:
  varint  timeDelta        Start time delta relative to the previous span
  varint  traceHi          Upper 64 bits of the 128-bit trace ID
  varint  traceLo          Lower 64 bits of the 128-bit trace ID
  varint  spanId           64-bit ID of this span
  varint  parentSpanId     64-bit ID of the parent span; 0 if this process is the trace root
  varint  durationNanos    Total wall-clock duration of this span
  varint  waitNanos        Nanoseconds of the union of observed wait intervals (completeness indicated by flags)
  varint  threadId + 1     0 if thread is unknown
  varint  nameStrIdx       Span name, typically an endpoint path or downstream target
  varint  kind             1 = server (incoming), 2 = client (outgoing)
  varint  flags            Low 8 bits: W3C trace-flags; upper bits: local JVM measurement flags
```

IDs follow **W3C Trace Context**: 16-byte trace ID, 8-byte span ID, serialized in headers as `traceparent: 00-<32 hex chars>-<16 hex chars>-<2 hex chars>`. Using the standard format guarantees that if OpenTelemetry is also active on the same request, both tools observe the exact same trace ID without manual correlation.

`traceHi` and `traceLo` are written **verbatim as signed 64-bit bit patterns**. Because trace IDs are random, half have the high bit set and appear negative in Java `long`; treating them as unsigned at any intermediate step corrupts the decoded ID while still looking like valid hex.

In `flags`, `0x100` (`WAIT_MEASURED`) indicates wait measurement was active, and `0x200` (`WAIT_INCOMPLETE`) indicates measurement was incomplete. Legacy snapshots or uninstrumented paths lacking `WAIT_MEASURED` must be displayed as unmeasured; only a complete measurement with `waitNanos == 0` represents zero observed wait time. Negative values must never be used to indicate absence.

Shared spans record actual wait intervals across threads and merge overlapping intervals by union, capped at 1,024 disjoint intervals per span (exceeding the cap sets `WAIT_INCOMPLETE`). The collector guarantees `0 <= waitNanos <= durationNanos`. Only complete measurements allow interpreting `durationNanos - waitNanos` as wall-clock time outside observed waits; it still includes scheduling delay and uninstrumented blocking and must not be labeled as CPU time. Closed spans are never backfilled, and dynamic attach cannot recover historical span associations or prior waits. See [Request Tracing](request-tracing.md) for coverage details.

**A span's parent may not exist in this snapshot.** That simply means the previous hop ran in another process—the normal case for cross-process tracing. The analysis engine identifies process entry spans by checking whether `parentSpanId` exists within the current snapshot.

**This section is absent unless tracing is enabled.** Tracing requires `trace=true` in `-javaagent` options because reading headers, formatting strings, and injecting outbound headers adds per-request overhead that users who do not need tracing should not pay by default.

Companion `META` counters: `trace.enabled`, `trace.spans`, `trace.continued` (spans continuing an upstream trace), `trace.injected` (outbound header injections succeeded), `trace.injectFailed` (client request object could not be modified), `trace.malformed` (unparseable inbound headers), `trace.overflow` (spans dropped due to excessive nesting), `trace.waitingSpans` (spans with non-zero wait time), and `trace.waitNanos` (sum of wait nanoseconds across spans).

The two wait `META` counters still represent non-zero wait counts and cumulative wait time; they do not replace per-span measurement flags and cannot by themselves distinguish unmeasured spans from complete zero-wait spans.

`trace.injectFailed` must be surfaced clearly: any hop where header injection failed cannot correlate with downstream snapshots, and hiding that failure makes it look like the downstream service was never profiled.

### 3.26 VTHREAD_LEDGER (type=26)

Virtual thread mount ledger—one row per virtual thread. A virtual thread is **mounted** while running on a platform (carrier) thread, consuming CPU; it is **unmounted** when it yields its carrier and freezes its stack on the Java heap awaiting wakeup (`Thread.sleep`, `LockSupport.park`, `java.util.concurrent` locks, and blocking I/O).

```
varint  rowCount
per entry:
  varint  threadId          Index into THREADS; always an entry with bit 1 (virtual thread) set
  varint  mountedNanos      Total nanoseconds this virtual thread spent mounted
  varint  unmountedNanos    Total nanoseconds this virtual thread spent unmounted
  varint  mountCount        Total number of mounts (initial creation counts as 1)
```

**This section exists only when `vthreadmount=true` was enabled and supported at runtime.** `vthread.trackMounts` in `META` lets readers distinguish "tracking was disabled" from "older agent without support"—both omit the section, but the former only needs a re-recording while the latter requires upgrading the agent.

Companion `META` keys: `vthread.mountEvents`, `vthread.unmountEvents`, `vthread.mountEventNanos`, `vthread.mountOrphans` (events with no matching virtual thread record; should be 0 or tiny), and `vthread.noCarrier` (unmounts where the carrier thread slot could not be queried; non-zero means some samples were attributed to an already-unmounted virtual thread).

**The aggregation bucket (Section 3.5, bit 3) is excluded from the ledger.** Bucket timings are accumulated on shared carrier state and cannot be attributed back to any individual virtual thread. Likewise, a virtual thread either has a complete row in the ledger or is absent entirely—when absent, the engine must report "not measured" rather than substituting `0`, because `0` means "never unmounted", which is completely different from "not measured".

**Enabling mount tracking changes CPU sample attribution.** When enabled, signals landing on a carrier thread are attributed to whichever virtual thread is currently mounted on it; when disabled, they are attributed to the carrier thread itself. Consequently, `CPU_SAMPLES` `threadId` distributions for the same workload differ completely between the two modes—always check `vthread.trackMounts` before comparing two snapshots.

Why a separate section instead of adding three fields to `THREADS` (Section 3.5): modifying `THREADS` would break backward compatibility and misalign older snapshots, and those three counters are meaningless for platform threads (forcing three extra zeros per platform thread).

### 3.27-3.29 Self-Contained Recording Windows

| Type | Name | Dedicated Codec and Specification |
|---|---|---|
| 27 | `CALL_TRACER` | `CallTracerData` layout 1; see [Call Tracer](call-tracer.md) |
| 28 | `COMPLEXITY` | `ComplexityPayload`; see [Complexity Analysis](complexity.md) |
| 29 | `PROBE_DETAILS` | `ProbeDetailsData` layout 1; see [Probe Details](probe-details.md) |

The decompressed payloads of these three sections are byte-for-byte identical to the payloads of live protocol frames 22, 23, and 24, with no extra generic count prefix. Each uses big-endian fixed-width fields, bounded UTF-8 strings, and self-contained metadata; the little-endian, string-pool, and `varint` rules of base sections do **not** apply to their inner bodies. The outer snapshot file header and section table remain unchanged.

Readers and writers share the dedicated codecs to validate layout version, byte length, item counts, field bounds, and trailing bytes; `CALL_TRACER` additionally validates timestamps, invocation identities, and enter/exit pairing. The common bridge imposes a 32 MiB upper bound, and individual layouts may enforce stricter caps. Generation and sequence semantics follow each dedicated codec specification; section 26 and aggregated instrumentation calls (`INSTRUMENT_CALLS`) retain their original semantics.

When any of these sections is absent, the UI must report the capability as unavailable rather than synthesizing zero samples or an empty successful recording. Older readers skip unknown optional sections; newer readers opening older snapshots preserve all previously supported views. In mixed-version agent/native/server deployments, extension availability is determined strictly by actual registration and valid payloads, never inferred from version strings.

## 4. Compatibility Rules

Engines **must** skip unknown section types rather than failing to open the snapshot, allowing newer agent snapshots to open in older engines with only the newer views omitted.

Where a base section's contract permits trailing field extensions on records, readers should skip unrecognized trailing bytes within the defined record boundary without crossing into adjacent records or sections. Self-contained payloads in sections 27-29 use strict dedicated layouts and codecs: unknown layouts, invalid fields, or unconsumed trailing bytes are rejected outright and do not follow base-record trailing-field skipping rules.

When a newer engine reads an older snapshot, base optional IDs continue to use `+1` encoding with `0` denoting absence. Missing capabilities, measurement completeness flags, and optional recording windows must be reported as unavailable or unmeasured according to their respective contracts—never silently filled with business-level zero values.
