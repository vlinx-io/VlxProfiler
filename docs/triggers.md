# Triggers

Created: 2026-08-21 11:40

Updated: 2026-12-27 17:17

Triggers let the agent decide automatically when to take action. In production, nobody can watch a UI and click buttons at the exact moment an incident occurs—and the instant heap usage exceeds 80% is often the only moment worth capturing before GC sweeps the evidence away.

A trigger is a single rule: **when** to fire (a condition) and **what** to do (a sequence of actions executed in order).

```
Heap usage > 80%  ->  Add bookmark  ->  Take heap dump  ->  Save snapshot to /var/log/leak.vlxsnap
   Condition                        Actions executed from left to right
```

## Two Ways to Configure Triggers

Configuration files and inline agent arguments share the exact same key names, so a trigger can be moved between them without changing semantics.

### In a Configuration File

Best suited for rules tracked in version control or triggers with multiple actions.

```yaml
triggers:
  - name: high-heap-usage
    description: Capture a snapshot with heap dump once when heap usage exceeds 80%
    condition:
      type: heapUsage
      threshold: 80%
      interval: 1s
    limit: 1
    actions:
      - type: print
        text: Heap usage critical; capturing snapshot
      - type: bookmark
        name: Heap usage exceeded 80%
      - type: heapDump
      - type: saveSnapshot
        path: /var/log/vlx/leak-{time}-{n}.vlxsnap
```

Point the agent to the file via `triggers=`:

```
-agentpath:./libvlxagent.dylib=cpu=true,triggers=/etc/vlx/triggers.yaml
```

Conditions can also be flattened directly onto the trigger entry to remove one level of indentation:

```yaml
triggers:
  - name: high-heap-usage
    on: heapUsage
    threshold: 80%
    interval: 1s
    actions: [...]
```

Actions support two shorthand forms. Single-argument actions can be written on one line, or the entire action list can be written as a pipe-separated inline string:

```yaml
    actions:
      - bookmark(Start)
      - saveSnapshot(/tmp/a.vlxsnap)
    # Or on a single line
    actions: bookmark(Start)|saveSnapshot(/tmp/a.vlxsnap)
```

The parser supports a strict subset of YAML: indentation-based mappings and sequences, single-line scalar values, and `#` comments. Flow syntax (`[a, b]`), multiline strings, and anchors are not supported. Indentation must use spaces; tabs are rejected with an error.

### Inline in Agent Options

For quick scenarios, pass one or more `trigger=` options directly without creating a file.

```
-agentpath:./libvlxagent.dylib=cpu=true,output=/tmp/a.vlxsnap,trigger=name=heap-high;on=heapUsage>80%;interval=1s;limit=1;do=heapDump|saveSnapshot(/tmp/leak.vlxsnap)
```

Fields are separated by semicolons (`;`) and actions by pipes (`|`). **Commas are not allowed inside inline triggers** because top-level agent arguments are comma-delimited and would split the value prematurely. Use a YAML file if a trigger name or parameter needs commas.

Action arguments go in parentheses: `saveSnapshot(path)`, `bookmark(name)`, `sleep(2s)`.

## Trigger Conditions

| Condition | When it fires | Related fields |
|---|---|---|
| `jvmStart` | Once when the agent finishes initializing | None |
| `jvmExit` | Once as the JVM begins shutting down | None |
| `timer` | Periodically at a fixed interval | `interval` (required), `delay` |
| `heapUsage` | When heap used / heap max exceeds a threshold | `threshold` (required), `interval` |
| `cpuLoad` | When process CPU usage exceeds a threshold | `threshold` (required), `interval` |
| `oom` | When the JVM reports resource exhaustion (heap or native thread limit) | None |
| `methodCall` | When a specified method is invoked | `method` (required) |

`on: heapUsage` with `threshold: 80%` can also be written concisely as `on: heapUsage>80%`.

Important behaviors:

- **Threshold conditions are edge-triggered.** A trigger fires once when the metric crosses above the threshold and re-arms only after dropping back below it. Otherwise, sustained high heap usage would write a snapshot on every poll interval and fill the disk within minutes.
- **Heap usage is computed as `used / max`**, matching `(Runtime.totalMemory() - freeMemory()) / maxMemory()`. Because `used` includes uncollected garbage, the ratio fluctuates with GC cycles. Raise the threshold or lengthen `interval` to reduce false positives.
- **CPU load treats saturating all cores as 100%.** On a 10-core machine, a single fully busy thread reads 10%, not 100%.
- **`jvmExit` actions run during shutdown before the final snapshot is written.** A `heapDump` on `jvmExit` is therefore included in the final snapshot. Conversely, placing `sleep` here delays process exit.
- **`methodCall` is evaluated on the Java side rather than in native code.** Other conditions are polled by an agent background thread, whereas detecting a method invocation requires inserting instrumentation into the target method. Format `method` as `fully.qualified.ClassName.methodName` (e.g., `method: com.example.OrderService.place`), or use `*` for all methods on that class. Missing class names are rejected immediately during argument validation rather than silently failing to fire. Only application-loaded classes may be targeted—JDK classes cannot resolve agent classes and are rejected with an explicit explanation. **Actions attached to `methodCall` execute synchronously on the calling application thread**, so never attach second-scale actions like `heapDump` to high-frequency methods.
- **`oom` fires at most once.** Once the heap is exhausted, repeated captures worsen instability, and the first capture is the cleanest.

## Trigger Actions

| Action | Behavior | Argument |
|---|---|---|
| `saveSnapshot` | Write all currently collected data to a snapshot file | Output path (generated by default rule if omitted) |
| `heapDump` | Walk the entire heap and record the object graph | None |
| `markHeap` | Tag all objects currently on the heap so later heap dumps identify newly allocated objects | None |
| `unmarkHeap` | Clear tags set by `markHeap` and reclaim most of the native memory used | None |
| `threadDump` | Capture a Thread Dump: writes a text file and stores it in the snapshot | Text file path |
| `monitorDump` | Write held and awaited monitors per thread to a text file (also included in thread dumps) | Text file path |
| `startRecording` | Enable recording for a category | `all` (default) / `cpu` / `alloc` / `monitors` / `probes` / `telemetry` |
| `stopRecording` | Disable recording for a category | Same as above |
| `bookmark` | Place a marker on the timeline | Label (defaults to the trigger name) |
| `sleep` | Wait before running the next action | Duration, e.g. `2s` |
| `print` | Write a line to the agent log | Message text |
| `printMethodCall` | Log the triggering method call: method name, thread, and arguments | Empty or `values` |

`heapDump` and `saveSnapshot` are frequently paired—always in that order (`heapDump` first, then `saveSnapshot`) so the heap dump is included in the saved file. Running `saveSnapshot` alone produces a snapshot without heap data.

### markHeap: Identifying Newly Allocated Objects Since a Reference Point

When investigating memory growth, the key question is: "Which objects appeared on the heap during this operation?" A class histogram alone cannot answer this—a class's total instance count may stay constant even if every single instance was replaced. `markHeap` tags every object currently on the heap so any untagged object in a subsequent heap dump is guaranteed to be new since the mark.

A typical setup pairs two triggers—one to mark the starting point and another to capture the snapshot afterward:

```
trigger=name=mark-start;on=methodCall;method=com.example.Api.beginRequest;do=markHeap
trigger=name=capture-new;on=methodCall;method=com.example.Api.endRequest;do=heapDump|saveSnapshot(/tmp/new.vlxsnap)
```

When opening the snapshot, the Heap Walker exposes a `new` step containing only the objects allocated since the mark, supporting class aggregation and reference-chain traversal just like any other object set.

The class histogram also recognizes heap marks: each class row displays **New Since Mark** and **New Shallow Size** columns, a toggle filters to classes with new instances since the mark, and each row links directly to the Heap Walker step `new|ofclass:<classId>`. In the HTTP API, `/heap/classes` exposes `newObjects` and `newShallow` totals alongside per-row `newCount` and `newShallow`, with `?only=new` to filter and `?sort=new` to sort by newly allocated count. These fields and filters are available only on marked snapshots; passing `only=new` on an unmarked snapshot returns an explicit error (see below).

Key operational notes:

- **Marking itself produces no snapshot data.** It only establishes a baseline for a subsequent heap walk. Configuring `markHeap` without a later `heapDump` has no effect on output.
- **Marking pauses the application**: it performs a full GC followed by a full heap walk. It is much cheaper than a full heap dump—measured at 40 ms on a 539K-object heap and 1.3-2.0 s on a 10M-object heap (including ~0.4 s for full GC), compared with 1,491 ms and >9 s for `heapDump` on the same heaps, because marking visits objects without traversing reference edges. Even so, do not attach it to hot methods.
- **Marking consumes persistent native memory.** Marks are stored in each object's JVMTI tag; the JVM maintains a tag-table entry per tagged object (~64 bytes per object in local measurements). Marking a 10M-object heap added ~630 MB of native memory (NMT Serviceability grew from 17 KB to 645,548 KB), and saving the snapshot does not release it because the mark remains active for future snapshots. A 100M-object heap uses roughly 6 GB.
- **`unmarkHeap` reclaims most, but not all, of that native memory.** On the same machine, clearing marks reduced NMT Serviceability from 645,548 KB to 252,662 KB and entry count from 10.21M to 157K—confirming that the ~64 bytes per object are freed while the tag table's hash bucket array (~247 MB) stays allocated until process exit. Re-marking reuses that bucket array without further growth: a mark -> unmark -> mark cycle returned to 645,550 KB. Untagging 10M objects took 1.8 s and also requires an application pause.
- **Multiple marks are allowed**; the most recent mark takes precedence.
- Executing the `new` step on an unmarked snapshot returns an explicit error instead of returning the entire heap—reporting the entire heap as "new" without a baseline would be misleading.

Output paths support the following placeholders:

| Placeholder | Expanded value |
|---|---|
| `{n}` | Trigger firing counter (shared across all triggers, so lexicographical filename order matches chronological order) |
| `{name}` | Trigger name |
| `{time}` | Trigger timestamp, e.g. `20260821-113109` |
| `{pid}` | Process ID |

If no path is specified, files are written in the directory of `output=` as `vlx-trigger-<trigger-name>-<time>-<n>.vlxsnap` (or in the process working directory if `output=` is not set).

### Notes on printMethodCall

`printMethodCall` is valid only under a `methodCall` condition and is rejected during validation on any other condition. Sample log output:

```
Trigger "place-order": com.example.OrderService.place(1000, String(length 6), 3.5)  thread main
```

**String arguments log only their length by default, not their contents.** Strings often contain sensitive user data (SQL queries, phone numbers, tokens). Pass `printMethodCall(values)` explicitly to log string contents; values longer than 64 characters are truncated.

**Reference arguments log only their class name and never invoke `toString()`.** Application `toString()` methods may throw exceptions, run slowly, or trigger side effects (lazy-loading collections or making network calls). Logging from a profiler must not alter application behavior.

When `printMethodCall` is not configured, bytecode instrumentation omits allocating an argument array and boxing primitive parameters, avoiding unnecessary per-call overhead for actions such as `saveSnapshot` or `heapDump`.

### Notes on startRecording

`startRecording` toggles whether captured events are recorded, not whether event sources are attached. Event sources are attached once at JVM startup when the agent loads; if a category was not enabled at startup, starting recording later cannot produce events. To control allocation recording via triggers, enable `alloc=true` at startup and immediately pause it on `jvmStart`:

```
alloc=true,trigger=on=jvmStart;do=stopRecording(alloc),trigger=on=cpuLoad>80%;do=startRecording(alloc)
```

Event-source overhead is present from startup, but only events occurring after CPU load crosses 80% are recorded. Attempting to start recording for a category disabled at startup logs an explicit warning rather than failing silently.

## Rate Limiting and Enablement

| Field | Meaning |
|---|---|
| `limit` | Maximum number of firings; `0` (default) means unlimited |
| `cooldown` | Minimum time interval between consecutive firings |
| `enabled` | Set `false` to keep a rule defined without activating it |

## Common Recipes

**Periodic snapshot every 10 minutes**—one file per firing:

```
trigger=on=timer;interval=10m;do=heapDump|saveSnapshot(/var/log/vlx/hourly-{n}.vlxsnap)
```

**Capture two thread dumps 3 seconds apart on a CPU spike**—both are stored in the snapshot for side-by-side comparison in the UI:

```
trigger=on=cpuLoad>90%;interval=2s;cooldown=5m;do=threadDump(/var/log/vlx/hot-{n}-a.txt)|sleep(3s)|threadDump(/var/log/vlx/hot-{n}-b.txt)
```

**Investigate suspected lock contention**:

```
trigger=on=timer;interval=30s;do=monitorDump(/var/log/vlx/locks-{n}.txt)
```

**Last-chance capture on OutOfMemoryError**:

```
trigger=on=oom;do=heapDump|saveSnapshot(/var/log/vlx/oom-{pid}.vlxsnap)
```

### Tracking Calls to a Specific Method

```
trigger=name=place-order;on=methodCall;method=com.example.OrderService.place;do=printMethodCall|bookmark
```

Bookmarks appear on the timeline so those exact moments stand out during post-mortem analysis. To capture full snapshots instead, replace the action with `saveSnapshot`, but account for invocation frequency first—actions execute synchronously, and saving ten snapshots per second will stall the application. Pairing with `limit=1` or `cooldown=30s` is standard practice.

## Dual Output for Thread Dumps

Each `threadDump` action produces two outputs: a plain-text file and snapshot section 18.

Both serve distinct workflows. The text file is immediately readable during an incident and can be compared directly with `jstack` output without any viewer. The snapshot section cross-references the call stack tree (via node IDs), thread table (via thread IDs), and monitor events so the UI can group identical stacks and diff two dumps side by side at `/s/{session}/threads/dumps`.

Comparing dumps in the UI requires at least two captures, e.g. `on=timer;interval=10s;limit=2`.

`monitorDump` writes only a text file because monitor ownership and waiter information are already embedded in snapshot thread dumps.

Lock details require the corresponding JVMTI monitor capabilities. If the JVM declines them, the thread dump still succeeds with thread states and stack traces only, noted clearly in the dump header.

**Thread dumps cover platform threads only.** JVMTI `GetAllStackTraces` does not return virtual threads; this is a JVM interface limitation rather than an omission. The dump header records the number of live virtual threads at capture time so the scope is explicit.

## How Heap Marking Was Implemented

An earlier design concern around `markHeap` was how to identify the same object across two heap walks when object IDs are assigned freshly on each walk and heap walking itself uses JVMTI tags to store those temporary object IDs.

In practice, **the 64-bit JVMTI tag uses only the lower 33 bits for object IDs**, leaving 30 upper bits unused. Reserving bit 62 as the heap-mark bit solves the problem cleanly: heap-walk callbacks mask off bit 62 before reading object IDs, preserve bit 62 when writing new object IDs, and clear only the low bits during cleanup—requiring no separate object-identity table.

Both `markHeap` and `unmarkHeap` are fully supported, adding four entries to snapshot META: `heap.marked`, `heap.markedObjects`, `heap.markTimeNanos`, and `heap.newSinceMark`. See [markHeap: Identifying Newly Allocated Objects Since a Reference Point](#markheap-identifying-newly-allocated-objects-since-a-reference-point) above for usage details.
