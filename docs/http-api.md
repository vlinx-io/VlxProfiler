# vlx-server HTTP API Contract

- Created: 2026-08-16 20:00
- Updated: 2026-12-31 15:52

This document defines the HTTP and WebSocket API contract between `vlx-server` and `vlx-web`. Both sides are developed independently against this specification.

By default, the server listens on `127.0.0.1:19870` over IPv4 only. All responses default to UTF-8 encoded JSON. On error, the server returns an appropriate HTTP status code with a response body of the form `{"error":"description"}`.

Static hosting serves pages and assets for `GET` requests only. Page routes under `/`, `/perf`, `/s/{id}/...`, and `/compare/...` fall back to `index.html` when no matching static file exists, enabling direct link sharing and browser refresh; paths whose final segment includes a file extension are treated as static assets. Missing `/api`, `/ws`, static asset, download, and documentation routes return `404` rather than the SPA entry point. Unregistered non-`GET` page or asset requests return `405`; registered API commands use their declared HTTP methods. Every response includes an `X-Request-Id` header containing the request identifier.

Only the six Call Tree and Flame Graph endpoints provide an additional binary transport, which is used only when explicitly requested by the client (see section 2.6). Clients that do not opt in always receive JSON.

## 1. Sessions

A "session" represents either an opened snapshot file or a connected live agent.

| Method | Path | Description |
|---|---|---|
| GET | `/api/sessions` | List all sessions |
| POST | `/api/sessions/open` | Open a snapshot file; body: `{"path":"/tmp/x.vlxsnap"}` |
| GET | `/api/sessions/{id}` | Session details, including snapshot metadata and available data views |
| DELETE | `/api/sessions/{id}` | Close a session and release its memory mapping |

Session detail response shape:

```json
{
  "id": "s1",
  "kind": "snapshot",
  "path": "/tmp/demo.vlxsnap",
  "createdAt": 1755340000000,
  "durationNanos": 6000000000,
  "meta": { "jvm.version": "21.0.10", "os.name": "Mac OS X" },
  "available": {
    "cpu": true, "alloc": true, "heap": true,
    "threads": true, "monitors": true, "telemetry": true
  },
  "counts": { "cpuSamples": 284, "allocSamples": 1760, "heapObjects": 27341 }
}
```

The `available` map tells the frontend which views to display and which to disable—this is cleaner than probing each endpoint and checking for `404`.

## 2. CPU

| Method | Path | Description |
|---|---|---|
| GET | `/api/sessions/{id}/cpu/tree` | Call Tree |
| GET | `/api/sessions/{id}/cpu/hotspots` | Hot Spots; returns a reverse call tree (backtrace) when `method` is provided |
| GET | `/api/sessions/{id}/cpu/flame` | Flame Graph data |
| GET | `/api/sessions/{id}/cpu/graph` | Call Graph |
| GET | `/api/sessions/{id}/cpu/outliers` | Outliers |

Common query parameters:

- `threadState`: `runnable` (default) / `waiting` / `blocked` / `netio` / `fileio` / `all`
- `thread`: Thread ID; omit to aggregate across all threads
- `aggregation`: `method` (default) / `class` / `package`
- `measure`: `total` (default) / `self`
- `sort`: Column used to sort Hot Spots: `self` (default) / `total` / `count` / `name`. Defaults to the metric selected by `measure` when omitted
- `order`: Hot Spots sort direction: `desc` (default) / `asc`. Changing the sort column or direction always re-sorts the full dataset before truncation, so `asc` returns the genuinely smallest entries
- `filters`: Method filters; see section 2.2
- `view` / `viewMode`: View-level text filter; see section 2.3
- `minWeight`: Prune branches whose weight is below this threshold, in the same unit as `measure` (nanoseconds or bytes). Defaults to `0` (no pruning)
- `minPercent`: Same as `minWeight`, expressed as a percentage of the entire tree (`0` to `100`). Useful when the caller does not know the total tree weight in advance. When both `minWeight` and `minPercent` are provided, the stricter threshold applies
- `depth`: Maximum number of levels to expand, with the root counting as level `1`. Defaults to `0` (unlimited)

Aside from `/cpu/graph` and `/cpu/outliers`, `/alloc/tree`, `/alloc/hotspots`, and `/alloc/graph` accept the same set of query parameters with weights measured in bytes. There is no allocation counterpart for Outliers—allocation sampling weights are bytes, so "duration of a single stay on stack" has no meaning there.

The Call Tree uses a flat array with parent indices rather than nested JSON. Deeply nested trees with hundreds of thousands of nodes are slow to parse in browsers, whereas a flat array can be fed directly into a virtualized list component:

```json
{
  "totalWeight": 5230000000,
  "nodes": [
    { "id": 0, "parent": -1, "name": "DemoApp.burnCpu", "sig": "()V",
      "cls": "DemoApp", "total": 4100000000, "self": 120000000, "count": 410 }
  ]
}
```

`parent` is the index in `nodes`, with `-1` indicating a root node. Parents are guaranteed to appear before their children so the frontend can reconstruct the tree in a single pass.

The Flame Graph returns precomputed rectangles directly:

```json
{
  "totalWeight": 5230000000,
  "maxDepth": 24,
  "frames": [
    { "depth": 0, "start": 0, "width": 5230000000, "name": "All", "nodeId": -1 }
  ]
}
```

Both `start` and `width` are expressed in weight units rather than pixels; scaling is handled by the frontend.

Because Call Tree and Flame Graph payloads can become large in JSON, both also support a binary wire transport (see section 2.6).

### 2.2 Method Filters

`filters=profiled:com.example;compact:org.springframework.;ignored:vlx.`

The entire filter rule list is encoded in a single semicolon-separated query parameter so that a URL completely captures a view—sharing the URL reproduces the exact same tree. Each rule has the form `type:classPattern`, where `type` may be abbreviated to its initial letter (`p` / `c` / `i`).

Method filters reshape the **tree structure** rather than filtering out samples. The three rule types are:

| Type | UI Label | Behavior |
|---|---|---|
| `profiled` | Expanded | Profiled normally; methods appear level by level |
| `compact` | Compacted | Keeps only the entry method called from profiled code; all nested calls inside it are folded into that single node |
| `ignored` | Ignored | Removes the method completely and attributes its time to the nearest retained caller |

Evaluation semantics follow JProfiler as the de facto standard:

- Rules are evaluated **top to bottom**; the first matching rule wins and subsequent rules are ignored.
- When no rule matches, the default behavior is the inverse of the **first rule**: if the first rule is `profiled` (allowlist), everything else defaults to `compact`; if the first rule is `compact` or `ignored` (denylist), everything else defaults to `profiled`. An empty rule list performs no filtering.
- Patterns match dot-separated fully qualified class names. Patterns without wildcards perform **prefix** matching, so `org.springframework` covers all subpackages beneath it. Patterns containing `*` (any sequence of characters) or `?` (any single character) perform full-string wildcard matching. Matching is case-sensitive.

Two important consequences:

- If a `compact` region **calls back** into `profiled` code (for example, a framework invoking your controller), that section expands again—which is typically what you want to inspect.
- `ignored` discards samples whose entire call stack consists exclusively of ignored methods, because there is no retained caller to receive their time. As a result, enabling `ignored` rules reduces `totalWeight` relative to total sampled time, and denominators across views decrease accordingly.

### 2.3 View-Level Filtering

`view=parse&viewMode=contains`

View-level filtering is distinct from Method Filters. Method Filters reshape the tree itself and reattribute weights; view-level filtering selects rows from an already-computed result **without changing any numbers**. They are kept separate because their lifecycles differ: Method Filters are a persistent profiling configuration, whereas a view filter is an ad-hoc search ("find methods containing `parse`") that can be cleared immediately.

- `viewMode`: `contains` (default) / `starts` / `ends` / `equals`
- `view`: Text to match; empty disables filtering. Always case-insensitive.

In the Call Tree, every matching node is retained along with its **entire ancestor path**—keeping only matching nodes would shatter the tree into disconnected rows and hide who called them, which is usually the exact question being asked. In Hot Spots, Call Graph, and Outliers, view filtering simply filters rows.

### 2.4 Call Graph

`GET /api/sessions/{id}/cpu/graph?minEdge=1`

Each method is represented as a single node, with incoming and outgoing calls represented as edges. Whereas the Call Tree preserves exact paths while scattering occurrences of the same method across branches, the Call Graph merges each method into one node to show all callers and callees together. The trade-off is that path context is lost: having edges `a -> b` and `b -> c` does not imply that an actual `a -> b -> c` call chain occurred.

`minEdge` is the visibility threshold in percent (default `1`): edges representing less than 1% of total time are omitted; pass `0` to include all edges. After pruning edges, any node with no remaining edges and insufficient weight of its own is also hidden.

```json
{
  "totalWeight": 300000000,
  "minEdgePercent": 1.0, "minEdgeWeight": 3000000,
  "hiddenEdges": 12, "hiddenEdgeWeight": 9400000, "hiddenNodes": 5,
  "layerCount": 4,
  "nodes": [
    { "id": 0, "key": 3, "name": "com.example.OrderService.settle", "cls": "com.example.OrderService",
      "self": 12000000, "total": 210000000, "in": 210000000, "out": 198000000,
      "layer": 2, "order": 0 }
  ],
  "edges": [ { "from": 0, "to": 1, "weight": 198000000 } ]
}
```

The three hidden-item fields (`hiddenEdges`, `hiddenEdgeWeight`, `hiddenNodes`) must be displayed in the UI so viewers know the graph is filtered—otherwise someone might conclude a method has only one caller when seven others were simply below the threshold.

`layer` is the layered-layout rank where callers always have a lower layer than callees (except for cycles caused by recursion), and `order` is the left-to-right position within a layer sorted by descending total weight. Layer assignment is computed on the server because topological sorting over the full graph is analysis rather than rendering. Recursion introduces cycles whose edges point upward; the frontend should render those as back-edges.

### 2.5 Outliers

`GET /api/sessions/{id}/cpu/outliers?limit=200`

Identifies methods that are fast on average but occasionally stall. Hot Spots ranks by cumulative time, so a method averaging 0.5 ms over 20,000 invocations with occasional 800 ms spikes will not make the top 20—yet that 800 ms spike landing on a user request causes a production timeout.

**Every number returned here is an estimate rather than an exact measurement, and the UI must state this clearly.** Sampling cannot observe exact invocation counts, so the definition steps back to **contiguous episodes**: on a given thread, consecutive samples in which a method stays on the stack form one episode whose duration is the sum of those sample weights; once the method leaves the stack and reappears later, a new episode begins. If the gap between two consecutive samples exceeds 8x the typical sampling interval, the episode is split so two separate periods separated by descheduling are not merged into one.

```json
{
  "estimated": true,
  "intervalNanos": 10000000, "gapNanos": 80000000,
  "totalEpisodes": 4210, "buckets": 16, "total": 318,
  "methods": [
    { "key": 7, "name": "com.example.PriceCalculator.compute", "cls": "com.example.PriceCalculator",
      "episodes": 2, "samples": 22, "total": 220000000,
      "max": 200000000, "min": 20000000, "mean": 110000000, "factor": 0.818,
      "histogram": [0,1,0,0,1,0,0,0,0,0,0,0,0,0,0,0] }
  ]
}
```

- `factor` is the outlier coefficient `(max - mean) / mean`, and the list is sorted by `factor` descending. `0` means every episode had identical duration; `1` means the longest episode was twice the mean. Methods with only a single episode always have `factor = 0`, since one data point cannot establish an outlier.
- Bucket `i` of `histogram` counts episodes falling in `[2^i * intervalNanos, 2^(i+1) * intervalNanos)`.
- `estimated` is always `true`, and `intervalNanos` is the lower bound of duration resolution. The UI must use both fields to distinguish estimates from exact measurements.

Three limitations must be surfaced directly to users: calls shorter than the sampling interval are rarely captured; back-to-back calls inside a tight loop merge into a single episode; and durations reflect CPU-leaning time rather than wall-clock time (the default `threadState=runnable` excludes lock and I/O waits—switch `threadState` to `all` to approximate wall-clock duration).

### 2.1 Sampling Quality

`GET /api/sessions/{id}/sampling`

Answers one question: **how much of this profile is missing?** Data is drawn from the `sampling.*` keys in the snapshot `META` section; field names and the two coverage formulas are documented in `docs/snapshot-format.md` section 3.1. Because the CPU views display this banner at the top, it is exposed as a dedicated endpoint instead of bloating the session detail payload fetched by every page.

```json
{
  "recorded": true,
  "lowThreshold": 0.8,
  "sampler": "signal",
  "safepointBias": "none",
  "coverage": 0.3142,
  "coverageRaw": 0.1508,
  "counters": {
    "signalsReceived": 41230, "samplesRecorded": 6218,
    "samplesDroppedBuffer": 0, "noThreadIdentity": 1204,
    "traceFailed": 33808, "backtraceGuarded": 3
  },
  "traceFailedByCode": [
    { "code": -3, "count": 20228, "text": "Thread is not in Java code; state unknown" }
  ],
  "backtraceGuardedByReason": [ { "reason": "stack bounds exceeded", "count": 3 } ]
}
```

Conventions:

- `recorded: false` indicates the snapshot did not record sampling quality metrics (always true for older snapshots, and a permanent valid state). In this case `coverage`, `coverageRaw`, `safepointBias`, and the fields in `counters` are **omitted** rather than set to `0`—turning "unknown" into `0` would make the UI fabricate "zero samples recorded".
- Likewise, individual counters not enabled by the sampler are omitted from `counters`.
- `coverage` excludes non-Java threads and is the metric the UI uses to decide whether to show a warning; `coverageRaw` is the naive ratio (`samplesRecorded / signalsReceived`) shown only as a diagnostic reference. Even a completely healthy run typically has `coverageRaw` around `0.5`, so alerting on it would cause constant false alarms.
- If a snapshot omits `sampling.coverage` but includes the required counters, the server computes `coverage` using the formula in `docs/snapshot-format.md` section 3.1. If neither can be computed, the field is omitted.
- `lowThreshold` is the recommended warning threshold below which the UI displays an explanation and guidance. Defining it on the server avoids diverging thresholds between frontend and backend.
- When `safepointBias` is `possible` (JVMTI sampler), explain it separately: it does not suffer from dropped samples, but samples are taken at safepoints, which is a different kind of bias.
- `traceFailedByCode[].text` provides a human-readable explanation of the error code; unknown codes omit `text` and the UI displays the numeric code verbatim. `backtraceGuardedByReason[].reason` is defined by the agent and passed through verbatim.
- Both breakdown arrays are pre-sorted by descending count for direct display.

### 2.6 Binary Transport for Call Tree and Flame Graph

Call Tree and Flame Graph payloads are the largest responses in the API. The following six endpoints provide an optional binary transport:

```
/cpu/tree          /cpu/flame
/instrument/tree   /instrument/flame
/alloc/tree        /alloc/flame
```

**JSON remains the default**, so existing clients see no behavior change. Clients opt into binary encoding via either of two mechanisms:

- Query parameter `format=binary` (`wire` is accepted as an alias), or `format=json` to explicitly request JSON;
- Request header `Accept: application/vnd.vlinx.vlxwire`.

When both are provided, the query parameter takes precedence. An unrecognized `format` value returns `400` rather than silently falling back to JSON.

Binary responses carry `Content-Type: application/vnd.vlinx.vlxwire` and header `X-Vlx-Wire-Version: 1.0`.

Both transports return **value-identical data**: node ordering and every field value match exactly, differing only in encoding. The binary format omits the `id` column because it equals the node's array index and is reconstructed by the reader.

Byte layout, section tags, and version compatibility rules are specified in `docs/wire-format.md`. The frontend decoder lives in `vlx-web/src/api/wire.ts`, controlled by the `vlx.transport.wire` `localStorage` flag (set to `off` to fall back to JSON).

## 3. Memory & Heap

| Method | Path | Description |
|---|---|---|
| GET | `/api/sessions/{id}/alloc/tree` | Allocation Call Tree; same shape as CPU Call Tree with weights in bytes |
| GET | `/api/sessions/{id}/alloc/hotspots` | Allocation Hot Spots |
| GET | `/api/sessions/{id}/heap/classes` | Class histogram |
| GET | `/api/sessions/{id}/heap/dominators` | Dominator Tree, expanded on demand |
| GET | `/api/sessions/{id}/heap/objects/{oid}` | Single object details |
| GET | `/api/sessions/{id}/heap/objects/{oid}/refs/out` | Outgoing references |
| GET | `/api/sessions/{id}/heap/objects/{oid}/refs/in` | Incoming references |
| GET | `/api/sessions/{id}/heap/objects/{oid}/gcroot` | Shortest path to GC root |
| GET | `/api/sessions/{id}/heap/leaks` | Leak Suspects report |
| GET | `/api/sessions/{id}/heap/walker*` | Heap Walker selection step chain; see section 3.1 |
| GET | `/api/sessions/{id}/inspections*` | Built-in heap Inspections; see section 3.2 |
| GET | `/api/sessions/{id}/heap/loaders` | Class loader list; see section 3.1 |

Class histogram:

```json
{
  "totalObjects": 27341, "totalShallow": 3210000,
  "classes": [
    { "classId": 12, "name": "byte[]", "count": 1310, "shallow": 5406720, "retained": 5406720 }
  ]
}
```

The Dominator Tree expands on demand to avoid transferring tens of millions of nodes at once: `?parent=-1` returns top-level dominators, and `?parent=1234` returns the immediate dominated children of object `1234`. Each call returns at most `limit` nodes (default `100`), sorted by descending Retained Size.

```json
{
  "parent": -1,
  "children": [
    { "oid": 8123, "className": "java.util.ArrayList", "shallow": 24,
      "retained": 5406744, "childCount": 1, "label": "LEAKED" }
  ]
}
```

Single object details include a **value summary**. Snapshots do not capture arbitrary field values, only three categories: array length, `String` character length, and element count of known collection classes (see `docs/snapshot-format.md` section 3.21).

```json
{
  "oid": 8123, "className": "java.util.ArrayList", "shallow": 24, "retained": 5406744,
  "valueKind": "collection", "value": 120000
}
```

- `valueKind`: `array`, `string`, or `collection`; empty string when none applies, in which case the remaining value fields are omitted;
- `value`: The numeric value itself. **`-1` means the snapshot did not record it**, which is distinct from `0`—treating unrecorded as `0` would report a populated collection as empty;
- `text`, `hasText`: Present only for `String`. Only a subset of string bodies are retained (by default up to 4,096 distinct hashes and at most 256 bytes each; see `docs/snapshot-format.md` section 3.22), so missing text is normal. `hasText` distinguishes an actual empty string `""` from an unrecorded string body, both of which carry `text: ""`.

Leak Suspects report. The heuristic flags any **single** object retaining more than `threshold` (default `0.10`) of the reachable heap, as it is usually an unbounded container.

```json
{
  "totalReachable": 3800000000, "reachableObjects": 27000000, "threshold": 0.10,
  "suspects": [
    {
      "oid": 8123, "className": "java.util.ArrayList",
      "description": "java.util.ArrayList", "summary": "...retains 1.2 GB, accounting for 32.1% of the live heap.",
      "retained": 1234567890, "share": 0.321,
      "accumulationOid": 8140, "accumulationDescription": "java.lang.Object[]",
      "accumulationRetained": 1230000000,
      "topClasses": [{ "className": "byte[]", "retained": 900000000, "count": 120000 }]
    }
  ]
}
```

`oid` identifies what is keeping the memory alive, whereas `accumulationOid` identifies the data structure where the memory actually accumulates; the two are frequently different objects. `topClasses[].retained` is the summed Shallow Size of that class inside the accumulation point's subtree, with `accumulationRetained` as the denominator for share percentages. When no suspects exceed the threshold, `suspects` is an empty array—meaning "no single object crossed the threshold", not "unchecked".

### 3.1 Heap Walker (Selection Step Chain)

| Method | Path | Description |
|---|---|---|
| GET | `/api/sessions/{id}/heap/walker` | Full selection step chain with per-step descriptions and statistics |
| GET | `/api/sessions/{id}/heap/walker/objects` | Paginated objects in the current object set |
| GET | `/api/sessions/{id}/heap/walker/classes` | Current object set grouped by class |
| GET | `/api/sessions/{id}/heap/walker/refs` | Merged references view in three directions |
| GET | `/api/sessions/{id}/heap/walker/gcroots` | Paths to GC roots for representative objects in the current set |
| GET | `/api/sessions/{id}/heap/loaders` | Class loaders present in the heap |

**The entire selection chain lives in a single `steps` query parameter.** The server does not store per-tab walker state—doing so would break browser refresh, bookmarking, and sharing links with teammates, which are core workflows during heap analysis. Every walker endpoint accepts the same `steps` string, for example:

```
class:12|in|ofclass:45|retained
```

Read left to right: "all instances of class 12 -> objects referencing them -> restricted to class 45 -> everything they retain". Stepping back simply drops trailing segments without changing a single statistic of earlier steps. Percent-encode the chain when placing it in a query string.

Each step has the form `kind` or `kind:arg`. The first step must be an absolute selector:

| Syntax | Meaning |
|---|---|
| `class:<classId>` | All instances of this class |
| `classname:<className>` | Select by class name; accepts both `byte[]` and `[B`; selects all classes sharing the name |
| `objects:<oid>,<oid>...` | Explicitly listed object IDs |
| `loader:<classLoaderName>` | Instances of all classes loaded by this class loader |

Each subsequent step transforms the previous step's object set:

| Syntax | Meaning |
|---|---|
| `in` / `in:<classId>` | Objects referencing the current set; optionally restricted to `<classId>` |
| `out` / `out:<classId>` | Objects referenced by the current set |
| `dom` / `dom:<classId>` | Immediate dominators of the current set |
| `type` | The `Class` objects of the current set |
| `retained` | Everything retained by the current set (union of dominated subtrees) |
| `elements` | Logical elements held by containers in the current set, skipping internal structures such as `Object[]` or `HashMap$Node` |
| `ofclass:<classId>` | Narrow the current set to a specific class |

Invalid chains return `400` with a message identifying the exact problem (for example, a relative first step or an unknown class name).

`/heap/walker` response:

```json
{
  "steps": "class:1|in:688",
  "heapObjects": 29279,
  "heapShallow": 8598712,
  "chain": [
    { "index": 0, "spec": "class:1", "kind": "class", "title": "All instances of byte[]",
      "objects": 9819, "shallow": 8439856, "retained": 8439856 },
    { "index": 1, "spec": "class:1|in:688", "kind": "in", "title": "java.lang.Object[] referencing them",
      "objects": 1, "shallow": 11120, "retained": 8103536 }
  ]
}
```

Each step's `spec` is the prefix chain up to that step; passing it as the new `steps` value navigates straight back to that step.

`/heap/walker/refs` accepts `direction` (`out`, `in`, or `dominating`) and aggregates references by class across the entire object set rather than listing single-object edges:

```json
{
  "steps": "class:1", "direction": "in",
  "rows": [
    { "classId": 688, "name": "java.lang.Object[]", "count": 1, "edges": 1968,
      "shallow": 11120, "retained": 8103536, "fields": ["[array element]"] }
  ]
}
```

`count` is the number of distinct objects involved, and `edges` is the total number of references (for `dominating`, how many objects in the current set are dominated). **`retained` here is a sum and therefore an upper bound, not an exact retained size**: if one object dominates another, the inner subtree is counted twice, so use it only for ranking suspects. By contrast, per-step `retained` in `/heap/walker` is exact and deduplicated.

`/heap/walker/gcroots` accepts `limit` (number of sample objects, default `3`) and `routes` (number of paths per object, default `3`). Returning multiple routes per object matters because the shortest path is often unhelpful—for example, when an object sits on a JNI local reference, the shortest route is a single hop that only says "it is a root", while the static field actually leaking it lies along a longer route.

`/heap/walker/objects` accepts `offset`, `limit`, and `sort` (`retained`, `shallow`, or `id`). Besides Shallow Size and Retained Size, each row includes the same value summary (`valueKind`, `value`) as single object details, including `-1` for unrecorded values.

### 3.2 Inspections: Surfacing Common Heap Issues Directly

| Method | Path | Description |
|---|---|---|
| GET | `/api/sessions/{id}/inspections` | Run all Inspections and return their findings |
| GET | `/api/sessions/{id}/inspections/{name}` | Run a single Inspection with the same structure as the list entry |

Heap Walker answers "who retains instances of this class?" once you already know which class to inspect. Inspections work in the opposite direction: without guessing, they surface common memory waste patterns. Six checks are currently implemented: large arrays, sparse arrays, objects held by `ThreadLocal`, duplicate strings, empty collections, and class loaders.

Pay special attention to the last check (`class-loaders`), whose semantics differ from the first five. The first five report "bytes that can be saved", whereas `class-loaders` flags "multiple live instances of the same class loader class worth checking"—plugin frameworks and script engines legitimately create multiple loaders at once. Its reported byte count is also conservative: heap edges point from each `Class` to its loader (the reverse direction), so a loader does not dominate the classes it loaded, and those classes and their static fields are excluded. To confirm a class loader leak, check whether the instance count keeps growing across repeated redeployments.

```json
{
  "totalSavings": 20338596,
  "heapPrimitives": true,
  "inspections": [
    {
      "id": "large-arrays",
      "title": "Large Arrays",
      "summary": "Arrays whose shallow size exceeds the threshold...",
      "available": true,
      "unavailableReason": "",
      "savings": 11534448,
      "objects": 7,
      "elapsedMs": 6,
      "findingCount": 1,
      "findings": [
        {
          "index": 0,
          "title": "byte[] has 7 arrays over 1.0 MB, totaling 11.0 MB",
          "detail": "The largest is 2.0 MB...",
          "objects": 7,
          "shallow": 11534448,
          "retained": 11534448,
          "savings": 11534448,
          "savingsBasis": "Retained size: bytes reclaimable by removing these arrays and objects exclusively retained by them",
          "truncated": false,
          "listed": 7,
          "steps": "inspection:large-arrays/0"
        }
      ]
    }
  ]
}
```

**`steps` is the key field in this API.** It plugs directly into `/heap/walker?steps=` for drill-down—a finding you cannot inspect further is only half an answer. Using a symbolic reference (`inspection:<id>/<index>`) instead of `objects:1,2,3` avoids putting tens of thousands of object IDs into a URL.

**`savings` is defined differently per inspection**, so each finding carries a `savingsBasis` explanation. Large arrays and empty collections measure Retained Size; sparse arrays measure only the empty slots (the array itself remains needed); duplicate strings measure "all copies minus one retained copy". Without stating the basis, numbers across findings cannot be compared meaningfully.

**When `available` is `false`, inspect `unavailableReason`.** Duplicate strings and empty collections require `heap.primitives=true` during capture. Rather than reporting zero findings—which would falsely imply a clean heap—the API explicitly states that the required data was not captured.

`truncated: true` means the finding's object list hit the cap (50,000 objects), with `listed` showing how many were included. `objects` still reports the exact total count, and `savings` is extrapolated from the mean of the listed subset.

## 4. Threads & Monitors

| Method | Path | Description |
|---|---|---|
| GET | `/api/sessions/{id}/threads` | Thread list |
| GET | `/api/sessions/{id}/threads/timeline` | Thread state timeline |
| GET | `/api/sessions/{id}/threads/virtual` | Virtual threads: mounted and unmounted durations |
| GET | `/api/sessions/{id}/threads/dumps` | List of captured Thread Dumps |
| GET | `/api/sessions/{id}/threads/dumps/{index}` | Single Thread Dump grouped by full stack trace |
| GET | `/api/sessions/{id}/threads/dumps/diff` | Diff between two Thread Dumps |
| GET | `/api/sessions/{id}/monitors/events` | Monitor event list |
| GET | `/api/sessions/{id}/monitors/stats` | Contention statistics by monitor, class, and thread, plus deadlock cycles |
| GET | `/api/sessions/{id}/monitors/graph` | Monitor history graph: three edge kinds between threads and monitors |

### 4.1 Thread List

`GET /api/sessions/{id}/threads?kind=all&q=&sort=cpu&order=desc&limit=2000&offset=0`

- `kind`: `all` (default) / `platform` / `virtual`
- `q`: Filter by thread name; empty disables filtering
- `sort`: `cpu` (default) / `blocked` / `alloc` / `start` / `name`; `order`: `desc` (default) / `asc`
- `limit`: Defaults to `2000`. Applications can create hundreds of thousands of virtual threads, whose unpaginated JSON would be tens of megabytes, so a cap is always enforced.

```json
{
  "total": 18, "threadCount": 18, "durationNanos": 16118063000,
  "virtualOverflowCount": 700400, "virtualBucketThreadId": 100037, "maxVirtualThreads": 100000,
  "threads": [
    { "threadId": 11, "name": "cpu-burner", "group": "main",
      "daemon": false, "virtual": false, "virtualBucket": false, "preExisting": false,
      "osThreadId": -1, "startTimeNanos": 87981000, "state": -1,
      "cpuTimeNanos": 2690000000, "cpuSamples": 269, "allocBytes": 0,
      "blockedCount": 666, "blockedNanos": 0, "waitedCount": 0, "lastSeenNanos": 4083693000 }
  ]
}
```

`total` is the total number of matching threads after filtering, not the page size.

`state` is the last recorded state for the thread; **`-1` means unknown** (no state record exists in the snapshot). Never display unknown as "Runnable"—that would fabricate data.

`cpuTimeNanos` is an estimate equal to the sum of all CPU sample weights attributed to the thread.

An entry with `virtualBucket: true` is not a real thread—it is the synthetic aggregation bucket created once virtual thread registration reaches the configured limit (see `docs/snapshot-format.md` section 3.5). Its `startTimeNanos` is when the bucket was created, so the UI must not present it as a long-running thread. `virtualOverflowCount` reports how many virtual threads were folded into it.

### 4.2 Virtual Thread Mount Accounting

`GET /api/sessions/{id}/threads/virtual?sort=unmounted&order=desc&limit=2000&offset=0`

Terminology: **mounted** means the virtual thread is actively executing on a platform (carrier) thread and consuming CPU; **unmounted** means it yielded its carrier and froze its stack on the Java heap while waiting to be resumed (`Thread.sleep`, `LockSupport.park`, `java.util.concurrent` locks, and blocking I/O all take this path).

- `sort`: `cpu` (default) / `mounted` / `unmounted` / `mounts` / `name`; `order`: `desc` (default) / `asc`

```json
{
  "total": 72, "tracked": true,
  "mountEvents": 696, "unmountEvents": 696,
  "durationNanos": 2665000000,
  "virtualOverflowCount": 0, "virtualBucketThreadId": -1, "maxVirtualThreads": 100000,
  "threads": [
    { "threadId": 27, "name": "vthread-sleep-0", "daemon": true, "startTimeNanos": 34000000,
      "mountedNanos": 3120000, "unmountedNanos": 2637000000, "mountCount": 31,
      "cpuTimeNanos": 0, "cpuSamples": 0, "allocBytes": 0 }
  ]
}
```

**When `tracked` is `false`, `mountedNanos`, `unmountedNanos`, and `mountCount` are all `-1`, meaning "not recorded", not zero.** Capturing these metrics requires `vthreadmount=true`. The UI must clearly distinguish the two—displaying unrecorded metrics as "never unmounted" fabricates data.

**Enabling `vthreadmount=true` also changes CPU sample attribution**: samples taken while mounted are attributed to the virtual thread itself; when disabled, they are attributed to the carrier thread. Always check this setting before comparing CPU views across two snapshots.

The overflow aggregation bucket is excluded from this list because it is not a real thread and its shared carrier-thread time cannot be distributed back to individual virtual threads. See `virtualOverflowCount` for how many virtual threads overflowed.

### 4.3 Thread State Timeline

`GET /api/sessions/{id}/threads/timeline?q=&limit=300`

Grouped by thread, where each thread carries a sequence of `[startNanos, state]` transition points; each segment runs until the start of the next segment:

```json
{
  "durationNanos": 6000000000,
  "source": "stateChanges",
  "total": 18, "truncated": false,
  "virtualOverflowCount": 0, "virtualBucketThreadId": -1, "maxVirtualThreads": 100000,
  "threads": [
    { "threadId": 3, "name": "cpu-burner", "daemon": true, "virtual": false,
      "segments": [[0, 0], [1200000000, 1], [1250000000, 0]] }
  ]
}
```

State codes match the snapshot format: `0` Runnable, `1` Waiting, `2` Blocked, `3` Net I/O, `4` File I/O, `5` Inactive. **`-1` means no evidence for that interval**, which the UI must leave blank/uncolored.

`source` explains where the timeline came from, and the UI should communicate it transparently:

| Value | Meaning |
|---|---|
| `stateChanges` | Derived from exact state transition records in the `THREAD_STATES` section |
| `cpuSamples` | `THREAD_STATES` is empty; falls back to CPU samples by merging adjacent same-state samples at sampling-interval resolution, with unsampled gaps marked `-1` |
| `none` | Neither source is present; `threads` is empty |

The virtual thread aggregation bucket is omitted because a timeline for a synthetic bucket is meaningless. When the number of threads exceeds `limit`, threads with more segments and higher CPU time are prioritized, and `truncated` is set to `true`.

### 4.4 Monitor Event List

`GET /api/sessions/{id}/monitors/events?kind=all&thread=&sort=time&limit=2000&offset=0`

- `kind`: `all` (default) / `blocked` (waiting to enter a monitor) / `waited` (waiting for notification)
- `thread`: Filter to a specific thread ID
- `sort`: `time` (default) / `duration`

```json
{
  "total": 2655,
  "recorded": { "owner": false, "monitorIdentity": false, "duration": false },
  "events": [
    { "id": 2, "timeNanos": 90006000, "durationNanos": 0, "kind": "blocked",
      "threadId": 14, "threadName": "contender-3",
      "ownerThreadId": -1, "ownerThreadName": "",
      "monitorClass": "java.lang.Object", "monitorIdentity": 0,
      "stackTop": "DeadlockApp.lambda$contendForAWhile$0" }
  ]
}
```

`recorded` reports **which optional monitor event fields were actually captured in this snapshot**. While the wire/snapshot schema is fixed, the collector may only record "who blocked, when, and on which monitor class", leaving owner, monitor identity, and duration blank. The UI uses `recorded` to hide unavailable columns instead of showing rows of `0` and "Unknown" that look like "unowned" or "0 ns wait".

`monitorIdentity` is a **monitor instance identifier**, where `0` means unrecorded. It guarantees one property: within a single run, events on the same monitor share the same value, and distinct monitors almost always have distinct values. That is sufficient to group scattered events by monitor and verify whether two edges in a deadlock cycle contend on the same lock.

**`monitorIdentity` is NOT a Heap Snapshot object ID**, so do not pass it to `/heap/*` endpoints. The agent populates it with the object's identity hash. Heap object IDs are assigned lazily during a heap walk, whereas monitor events happen beforehand (and most snapshots contain no heap dump at all); correlating the two would require pinning a global reference to every contended monitor until shutdown, which would create a memory leak in the target JVM. In the snapshot binary section this field is named `monitorObjectId` (`docs/snapshot-format.md` section 3.11), and it holds this same identity value.

### 4.5 Contention Statistics & Deadlocks

`GET /api/sessions/{id}/monitors/stats?limit=200`

```json
{
  "totalEvents": 2655, "blockedEvents": 2650, "waitedEvents": 5,
  "totalDurationNanos": 0,
  "recorded": { "owner": true, "monitorIdentity": true, "duration": true },
  "deadlockDetectable": true,
  "deadlocks": [
    { "id": 0, "detectedAtNanos": 1000000000,
      "links": [
        { "threadId": 0, "threadName": "deadlock-thread-1",
          "waitsForThreadId": 1, "waitsForThreadName": "deadlock-thread-2",
          "monitor": "java.lang.Object#1019298652",
          "monitorClass": "java.lang.Object", "monitorIdentity": 1019298652,
          "sinceNanos": 1000000000, "durationNanos": 9000000000,
          "stackTop": "DeadlockDemo.grabSecondLock" }
      ] }
  ],
  "byMonitor": [
    { "key": "java.lang.Object#1019298652", "count": 12,
      "blockedCount": 12, "waitedCount": 0,
      "totalDurationNanos": 830000000, "maxDurationNanos": 210000000 }
  ],
  "byClass": [], "byThread": []
}
```

All three aggregation tables (`byMonitor`, `byClass`, `byThread`) share the same shape, sorted by cumulative duration descending and breaking ties by event count—when durations were not recorded, all rows tie at `0` and count becomes the meaningful sort key.

Deadlock detection builds a wait-for graph where each monitor event contributes a time-bounded directed edge (`threadId` -> `ownerThreadId`); a cycle of simultaneous edges forms a deadlock. `links` forms a closed cycle where the last link waits on the first link's thread. Each cycle is reported once.

**Only blocked intervals that remain unresolved when recording stops participate in deadlock detection.** This eliminates false positives based on a fundamental property of `synchronized` monitors: monitor entry has no timeout, so once a real deadlock forms it never resolves and its blocking intervals are still open at the end of capture. Any block that ended mid-run eventually acquired the lock and was not deadlocked.

Without this rule, false positives are severe: each event covers an interval, whereas the recorded owner is an instantaneous snapshot read by the agent. Under heavy contention, lock ownership changes every few microseconds, so treating instantaneous reads as valid across the whole interval fabricates nonexistent cycles. Tested against a deadlock-free target with consistent lock ordering (`examples/LockStormApp.java`, 6 seconds with `monitorowner`), omitting this rule produced 120–213 false cycles; with the rule enabled it reports `0`, while `examples/DeadlockApp.java` reliably reports its single genuine cycle.

`deadlockDetectable: false` means **deadlocks cannot be evaluated from this data** (owner information is missing, so wait-for edges cannot be built)—it does not mean "no deadlocks occurred". The UI must never conflate the two.

### 4.6 Time Range Filtering

`/monitors/events`, `/monitors/stats`, and `/monitors/graph` all accept `from` and `to` in nanoseconds relative to the start of recording; omitting them covers the entire recording.

**The interval is half-open `[from, to)`, and membership is determined by the event start time rather than overlap.** Both rules guarantee additivity: partitioning a timeline into adjacent windows and summing their counts matches the unpartitioned total. Overlap semantics double-count events spanning a boundary, and closed intervals double-count events starting exactly on a boundary; either breaks reconciliation between windowed and full-session views.

Deadlock detection ignores `[from, to)`. Because its criterion requires blocks still open at the end of recording, filtering by a sub-window could drop edges whose start time fell earlier and make a real deadlock disappear—which would misreport an intact deadlock as absent.

### 4.7 Monitor History Graph

`GET /api/sessions/{id}/monitors/graph?from=0&to=6000000000&limit=300`

```json
{
  "fromNanos": 0, "toNanos": 12036860000, "wholeRange": true,
  "eventCount": 5666,
  "firstEventNanos": 12000000, "lastEventEndNanos": 12030000000,
  "recorded": { "owner": true, "monitorIdentity": true, "duration": true },
  "edgeCounts": { "blocked": 16, "waited": 3, "held": 15 },
  "totalEdges": 34, "truncated": false,
  "threads": [
    { "threadId": 17, "name": "deadlock-thread-1",
      "blockedCount": 1, "blockedNanos": 7983274000,
      "waitedCount": 0, "waitedNanos": 0,
      "heldCount": 1, "causedNanos": 7983305000 }
  ],
  "monitors": [
    { "key": "12#1577319198", "label": "java.lang.Object#1577319198",
      "monitorClass": "java.lang.Object", "monitorIdentity": 1577319198,
      "count": 1, "totalDurationNanos": 7983305000 }
  ],
  "edges": [
    { "kind": "blocked", "threadId": 19, "threadName": "deadlock-thread-3",
      "monitor": "12#1577319198", "monitorLabel": "java.lang.Object#1577319198",
      "count": 1, "totalDurationNanos": 7983305000, "maxDurationNanos": 7983305000 }
  ]
}
```

Three edge kinds:

- **`blocked`** (thread -> monitor): the thread attempted to enter a synchronized block held by another thread and had to wait.
- **`waited`** (thread -> monitor): the thread called `Object.wait()`, voluntarily releasing the monitor to await notification. Unlike blocking, waiting is voluntary.
- **`held`** (monitor -> thread): the thread held this monitor while actively blocking at least one other thread.

Multiple contention events between the same thread and monitor are aggregated into a single edge with summed `count` and `totalDurationNanos`.

**`held` edges are inferred from the `owner` field of blocked events.** Snapshots do not record every monitor enter/exit pair—doing so would incur prohibitive overhead. Whenever thread A is blocked on a monitor currently owned by thread B, that generates a `held` edge from the monitor to thread B.

This creates a clear semantic boundary: **uncontended locks never appear in the graph.** A thread holding a lock exclusively all day without another thread contending for it emits no events and does not appear here. That is not missing data; this view records "who blocked whom", not "who ever acquired a lock". To inspect uncontended locks held at a point in time, use Thread Dumps.

Edge weight represents "blocking impact": a `blocked` edge carries total time that thread spent waiting on the monitor, while a `held` edge carries total time other threads spent waiting while that thread held the monitor. Thick `held` edges are the primary bottleneck signal—they pinpoint critical sections starving other threads.

When `recorded.monitorIdentity` is `false`, distinct monitor instances of the same class collapse into a single node, distorting the graph; the UI must notify the user.

`threads` and `monitors` include only nodes referenced by the returned `edges`. Sending thousands of disconnected nodes after truncating edges at `limit` would clutter the canvas with isolated dots.

### 4.8 Thread Dumps

`GET /api/sessions/{id}/threads/dumps`

```json
{
  "count": 1,
  "dumps": [
    { "index": 0, "timeNanos": 9084795000, "label": "Deadlock capture",
      "threadCount": 14, "groupCount": 6,
      "hasLocks": true, "liveVirtualThreads": 0 }
  ]
}
```

`GET /api/sessions/{id}/threads/dumps/{index}`

```json
{
  "index": 0, "timeNanos": 9084795000, "label": "Deadlock capture",
  "threadCount": 14, "groupCount": 6, "hasLocks": true, "liveVirtualThreads": 0,
  "groups": [
    { "stackId": 42, "count": 3, "stackTop": "DeadlockApp.lambda$start$1",
      "frames": ["DeadlockApp.lambda$start$1", "java.lang.Thread.run"],
      "threadsTruncated": false,
      "threads": [
        { "threadId": 17, "name": "deadlock-thread-1", "state": 2,
          "daemon": true, "virtual": false,
          "waitMonitor": "java.lang.Object#1105561848",
          "waitMonitorIdentity": 1105561848,
          "waitOwnerThreadId": 18, "waitOwnerThreadName": "deadlock-thread-2",
          "held": [{ "monitor": "java.lang.Object#1577319198",
                     "monitorIdentity": 1577319198 }] }
      ] }
  ]
}
```

**Threads are grouped by their full stack trace, not by the top frame.** Grouping by the top frame alone would lump every parked thread together under `Unsafe.park`. A 60-thread dump is hard to read one thread at a time, whereas in real systems most threads sit in identical stacks (worker pools waiting for tasks, connection pools waiting for connections), collapsing to 7 or 8 groups that immediately summarize what the process is doing. Groups are sorted by descending thread count.

Threads with no Java frames (pure native threads) form their own group with `stackTop: ""` and `frames: []`. Leaving it empty is strictly better than inventing a synthetic method name.

Threads not waiting on a monitor omit the `waitMonitor*` fields, and threads holding no monitors omit `held` (using `0` or `-1` would be misread as waiting on monitor `0`).

**Coverage is limited to platform threads.** JVMTI's `GetAllStackTraces` does not return virtual threads, so `liveVirtualThreads` must be displayed prominently (never hidden inside a collapsed drawer): without it, a dump missing hundreds of thousands of virtual threads looks indistinguishable from a 30-thread process.

`GET /api/sessions/{id}/threads/dumps/diff?a=0&b=1`

```json
{
  "a": { "index": 0, "timeNanos": 3000000000, "label": "Scheduled thread dump", "threadCount": 62 },
  "b": { "index": 1, "timeNanos": 6000000000, "label": "Scheduled thread dump", "threadCount": 64 },
  "counts": { "added": 7, "removed": 5, "changed": 1, "same": 56 },
  "added": [], "removed": [],
  "changed": [
    { "threadId": 12, "name": "worker-1",
      "fromState": 0, "toState": 2,
      "fromStackTop": "com.example.Repo.query",
      "toStackTop": "com.example.util.Json.parse",
      "fromStackId": 3, "toStackId": 7 }
  ],
  "virtualThreads": { "liveAtA": 25, "liveAtB": 25 }
}
```

Three result categories: threads present only in dump `a` (exited), present only in dump `b` (newly started), and present in both with a changed state or stack trace. The third category is typically the most informative—spotting a thread that moved from handling requests to blocking on a lock is impossible from a single dump.

**Comparison matches by thread ID, not thread name.** Thread names can collide (for example across thread pools), which would falsely pair two different threads. Unregistered threads with `threadId == -1` cannot be uniquely identified and are excluded from diffing.

`virtualThreads` reports how many virtual threads were live at each dump. Since virtual threads are absent from platform thread dumps, they are excluded from the diff, and this counter makes the uncovered population explicit.

## 5. Telemetries

`GET /api/sessions/{id}/telemetry?channels=0,1,5`

```json
{
  "channels": [
    { "id": 0, "name": "Heap Used", "unit": "bytes",
      "points": [[0, 12345678], [1000000000, 23456789]] }
  ]
}
```

Points are encoded as `[relativeNanos, value]` 2-element arrays rather than objects (`{"t":...,"v":...}`) because telemetry streams can contain tens of thousands of points and repeated keys would roughly double payload size.

### 5.1 Bookmarks

`GET /api/sessions/{id}/bookmarks`

```json
{
  "count": 2,
  "bookmarks": [
    { "timeNanos": 4700000000, "name": "Batch import started", "color": "#e0a33f", "dashed": false }
  ]
}
```

A bookmark marks a specific timestamp during recording along with a short label (also emitted by the `addBookmark` trigger action). `timeNanos` shares the same clock origin as telemetry points and GC events so bookmarks overlay directly on the same timeline. `color` is pre-formatted by the server as `#rrggbb`.

Bookmarks use a dedicated endpoint instead of being embedded in telemetry responses: in Live Sessions new bookmarks can arrive at any moment and be refreshed independently without refetching the entire telemetry series.

## 6. Live Sessions

Sessions come in two kinds: `snapshot` (loaded from a snapshot file) and `live` (connected to a running agent). **All analysis endpoints in sections 2 through 5 work identically on both kinds.** Live sessions periodically flush incoming data into a readable snapshot every 1–2 seconds, so all nine view categories work with zero special-case code.

Live sessions additionally expose the WebSocket channel in section 6.1 for pushing real-time telemetry and sending control commands.

The `kind` field on `GET /api/sessions` and `GET /api/sessions/{id}` distinguishes the two. For a live session, `path` is an empty string until a snapshot has been saved.

### 6.1 WebSocket

`WebSocket /ws/sessions/{id}`

Upon connecting, the server immediately sends a `state` message:

```json
{
  "type": "state",
  "kind": "live",
  "connected": true,
  "durationNanos": 49200000000,
  "agentDropped": 0,
  "serverDropped": 0,
  "serverBufferPermyriad": 61,
  "commands": [
    { "cmd": "startCpuSampling", "enabled": true, "why": "" },
    { "cmd": "startAllocSampling", "enabled": false,
      "why": "Allocation sampling was not enabled at startup and cannot be turned on at runtime" }
  ]
}
```

The `why` field in `commands` drives UI feedback: **disabled buttons must explain why they cannot be clicked.** The agent can only toggle recording categories whose hooks were installed at startup; if `alloc=true` was omitted at launch, allocation sampling cannot be enabled later, and the UI must explain this rather than silently ignoring clicks.

Connecting to an offline snapshot session does not error; instead the server sends:

```json
{ "type": "kind", "kind": "snapshot", "text": "This is an offline snapshot; live telemetry and control commands are unavailable" }
```

The frontend uses this message to hide the live control bar.

Subsequently, the server pushes four message types:

```json
{ "type": "telemetry", "points": [[0, 5000000000, 12345678], [5, 5000000000, 40]] }
{ "type": "stats", "timeNanos": 5000000000, "cpuSamples": 1024, "allocSamples": 88,
  "agentDropped": 0, "serverDropped": 0,
  "agentBufferPermyriad": 0, "serverBufferPermyriad": 61 }
{ "type": "log", "level": "warn", "timeNanos": 3000000000, "text": "Buffer full; dropped 12 events" }
{ "type": "disconnected", "reason": "...", "text": "Agent disconnected. Captured data remains queryable and can still be saved as a snapshot" }
```

Each telemetry point is a `[channelId, relativeNanos, value]` 3-tuple to avoid key overhead at dozens of points per second.

**Drop counters are reported separately.** `agentDropped` counts events never sent because the agent's buffer filled up; `serverDropped` counts events received by the server but dropped because its ring buffer filled up. Because the causes and remedies differ (tuning agent vs. server buffer capacity), both counters are surfaced—otherwise truncated data would look identical to complete data.

Control commands sent by the client:

```json
{ "type": "command", "cmd": "startCpuSampling" }
{ "type": "command", "cmd": "saveSnapshot", "arg": "/tmp/x.vlxsnap" }
{ "type": "command", "cmd": "addBookmark", "arg": "Load test started" }
```

Supported `cmd` values: `startCpuSampling`, `stopCpuSampling`, `startAllocSampling`, `stopAllocSampling`, `startMonitorRecording`, `stopMonitorRecording`, `takeHeapSnapshot`, `takeThreadDump`, `saveSnapshot`, `runGc`, `markHeap`, `setSamplingInterval`, `startProbe`, `stopProbe`, `addBookmark`.

When a command is dispatched, the server responds first with `commandSent`, followed by `commandReply` once the agent completes it:

```json
{ "type": "commandSent", "id": 1, "cmd": "stopCpuSampling" }
{ "type": "commandReply", "id": 1, "ok": true, "text": "..." }
```

Both messages correlate via `id`, ensuring rapid repeated clicks match their corresponding replies.

If a command cannot be sent, the server returns an `error` message explaining the cause and remediation:

```json
{ "type": "error", "text": "Allocation sampling was not enabled when the agent started and cannot be enabled at runtime. Add alloc=true to the agent startup options and reattach." }
```

`addBookmark` is recorded directly by the server without forwarding to the agent, as the operator creates the bookmark from the UI and no additional agent state is needed.

### 6.2 How the Agent Connects

The agent initiates an outbound connection to the server rather than waiting for the server to dial in. Target JVMs often run inside containers where inbound access requires discovering addresses, opening ports, and modifying network policies; outbound connections avoid all of that.

```bash
java -agentpath:./dist/libvlxagent.so=cpu=true,server=127.0.0.1:19871,token=@<token-file-path> -jar app.jar
```

On startup, the server generates a random token and writes it to a file readable and writable only by the current user (the path is logged at startup); a custom token can also be supplied via `--agent-token`.

**The agent ingest port always binds strictly to loopback, independent of `--host`.** The very first frame carries complete process details, and the same channel accepts control commands—exposing it alongside `--host 0.0.0.0` would expose control of the target JVM on the network. To profile a remote host, use `vprof attach --host`, which establishes an SSH tunnel forwarding the port back to loopback.

See [docs/live-protocol.md](live-protocol.md) for the framing protocol.

### 6.3 MBean Browser

**Available only for Live Sessions.** Calling these endpoints on an offline snapshot returns `409`—MBeans represent live runtime state that does not exist in a static snapshot. The UI hides the MBean navigation entry altogether on offline sessions rather than showing a disabled menu item.

| Method | Path | Description |
|---|---|---|
| GET | `/api/sessions/{id}/mbeans` | List all MBeans grouped by domain |
| GET | `/api/sessions/{id}/mbeans/info?name=` | Attributes (with current values) and operations of one MBean |
| POST | `/api/sessions/{id}/mbeans/write` | Write a single attribute value |
| POST | `/api/sessions/{id}/mbeans/invoke` | Invoke an operation with arguments in the `args` array |
| POST | `/api/sessions/{id}/mbeans/subscribe` | Subscribe to notifications from an MBean |
| POST | `/api/sessions/{id}/mbeans/unsubscribe` | Unsubscribe from notifications |
| GET | `/api/sessions/{id}/mbeans/notifications` | Drain queued notifications in one call |

**All MBean traffic travels over the agent channel—no separate JMX port is opened.** Because the agent is already in-process, it queries `MBeanServer` directly. Opening a JMX port would require modifying JVM startup flags and exposing another port in containers—an unnecessary cost just to inspect runtime state.

Queries execute in the agent's Java bridge (`io.vlinx.profiler.agent.mbean.MBeanBridge`), so **`-javaagent:vlx-agent.jar` must be attached alongside `-agentpath`**. If it is missing, these endpoints return an actionable error message explaining what to add.

List response:

```json
{
  "ok": true, "count": 27, "readOnly": false, "truncated": false,
  "beans": [{ "name": "java.lang:type=Memory", "domain": "java.lang" }]
}
```

In the detail response, each attribute carries its current value; if reading a specific attribute throws an exception (such as a misconfigured connection pool or uninitialized component), that attribute carries an `error` field without breaking the entire MBean view:

```json
{
  "ok": true, "name": "java.lang:type=Threading", "readOnly": false,
  "attributes": [
    { "name": "ThreadCount", "type": "int", "readable": true, "writable": false,
      "description": "", "value": "23" }
  ],
  "operations": [
    { "name": "getThreadInfo", "returnType": "...", "parameters": [{ "name": "p0", "type": "long" }],
      "callable": false }
  ]
}
```

`callable: false` indicates the operation takes parameter types that cannot be entered as plain text inputs (such as `CompositeData` or custom objects). The UI disables invocation and explains why instead of letting users fill inputs only to fail conversion. Operations whose parameters are all primitives or strings can be invoked by passing values in order via `args`.

**When an operation has overloads with the same name, matching by arity alone is insufficient.** For example, `getThreadCpuTime` on `java.lang:type=Threading` has two single-argument overloads accepting `long` and `long[]`. The implementation selects the first overload with matching arity for which every argument converts cleanly.

Notifications are **buffered and polled**, not pushed:

```
GET /api/sessions/{id}/mbeans/notifications
{ "ok": true, "count": 2, "dropped": 0, "subscribed": 1,
  "notifications": [{ "bean": "...", "type": "...", "sequence": 14,
                      "timeStamp": 1789..., "message": "...", "userData": "" }] }
```

**This endpoint drains the queue on read and therefore is not idempotent—do not retry failed requests**, or a batch may be lost. Wait for the next poll cycle on transient failure. `dropped` counts notifications evicted by the agent's bounded queue: notification rates are outside the profiler's control (a noisy MBean can emit thousands per second), so the queue drops the oldest entries when full and reports the drop count explicitly.

**Write operations are protected by three guards:** UI confirmation; `POST` rather than `GET` (preventing prefetching, caching, or accidental navigation); and an agent-side read-only flag (`mbeanreadonly=true`) that blocks all attribute writes and operation invocations while leaving reads unaffected. `readOnly` is reported in responses so the UI disables write and invoke controls accordingly.

Before writing an attribute, the bridge queries its declared type and converts the input, reporting the target type clearly if conversion fails. After writing, it reads the attribute back immediately: JMX permits an MBean to accept a write silently without applying it, so reading back confirms the actual new value.

### 6.4 After Agent Disconnection

**The session stays open.** All captured data remains queryable and can still be saved as a snapshot; only control commands become unavailable (returning `409`). Closing a session on disconnect would discard the data captured right before a target process crash—often the single most valuable capture to preserve.

## 7. Frontend Routes

Every feature has its own distinct URL, and both direct navigation and browser refresh must load the exact view:

| Path | Page |
|---|---|
| `/` | Session list and snapshot opener |
| `/s/{id}` | Session overview |
| `/s/{id}/telemetry` | Telemetries charts |
| `/s/{id}/cpu/tree` | CPU Call Tree |
| `/s/{id}/cpu/hotspots` | Hot Spots |
| `/s/{id}/cpu/flame` | Flame Graph |
| `/s/{id}/cpu/graph` | Call Graph |
| `/s/{id}/cpu/outliers` | Outliers |
| `/s/{id}/cpu/filters` | Method Filters configuration |
| `/s/{id}/memory/tree` | Allocation Call Tree |
| `/s/{id}/memory/hotspots` | Allocation Hot Spots |
| `/s/{id}/heap/classes` | Class histogram |
| `/s/{id}/heap/dominators` | Biggest Objects (Dominator Tree) |
| `/s/{id}/heap/leaks` | Leak Suspects; `?oid=` highlights a specific suspect (linked from Biggest Objects badges) |
| `/s/{id}/heap/objects/{oid}` | Object details and references |
| `/s/{id}/heap/walker` | Heap Walker; full step chain in `?steps=`, active tab in `?view=` |
| `/s/{id}/inspections` | Inspections; `?check=` selects the active check in the sidebar |
| `/s/{id}/threads` | Threads |
| `/s/{id}/threads/dumps` | Thread Dumps; `?view=` switches between single dump and diff, `?n=` selects a dump, `?a=` / `?b=` selects dumps to diff |
| `/s/{id}/monitors` | Monitors; `?view=` selects the subview (including `graph` for Monitor History Graph), `?range=` selects the time window |
| `/s/{id}/probes` | Probes; `?probe=` selects the probe, `?view=` switches between grouped hotspots and event list |
| `/s/{id}/trace` | Request Tracing; `?sort=` selects ordering, `?trace=` selects a trace |
| `/s/{id}/exceptions` | Exceptions; `?sort=` sorts by total or uncaught count, `?q=` filters, `?site=` selects a throw site |
| `/s/{id}/gc` | GC Activity; individual pause events plus collector and cause breakdowns |

Filter, sort, and thread selection state lives in query parameters so the complete page state can be restored and shared via URL.

## 8. Snapshot Comparison

Comparison endpoints live under `/api/compare/...` rather than `/api/sessions/{id}/...` because they inherently read two sessions at once (and telemetry comparison supports even more). Participating sessions are passed as query parameters—**`a` is the baseline ("before") and `b` is the target ("after")**—using session IDs previously opened via `POST /api/sessions/open`.

| Method | Path | JProfiler Comparison Equivalent |
|---|---|---|
| GET | `/api/compare/objects` | Objects |
| GET | `/api/compare/hotspots` | HotSpots / AllocationHotSpots |
| GET | `/api/compare/tree` | CallTree / AllocationTree |
| GET | `/api/compare/telemetry` | Telemetry comparisons |

Both `/api/compare/hotspots` and `/api/compare/tree` accept `kind`: `cpu` (default), `alloc`, or `probe`. `kind=probe` corresponds to JProfiler's `ProbeHotSpots` and `ProbeCallTree` comparisons (see section 8.5).

### 8.1 Name-Based Matching and `presence`

Cross-snapshot comparisons always match by **name**: classes by class name, and methods or call-tree nodes by display name. Object IDs and method IDs are internal to each snapshot and cannot be compared across files. Renamed classes or methods appear as one removed entry and one added entry—an inherent property of name-based matching that the API makes explicit.

Every comparison row includes a `presence` field:

| Value | Meaning |
|---|---|
| `both` | Present in both snapshots |
| `beforeOnly` | Present only in baseline `a` (disappeared in `b`) |
| `afterOnly` | Present only in target `b` (newly appeared in `b`) |

**`presence` must be returned explicitly rather than inferred from zeros**: a node can legitimately exist with `0` weight, so conflating "path absent" with "0 ns elapsed" obscures regressions—especially since branches appearing on only one side are often the first place to look.

Before matching, display names are normalized: JVM-generated hidden lambda class names embed a per-process memory address (for example `DemoApp$$Lambda.0x0000007001000a08.run()`) that changes on every launch. Without stripping that address, nearly every thread stack in Java would split at the lambda frame and mark the entire subtree beneath it as removed/added. The trade-off is that multiple lambdas in the same class merge into one normalized name.

### 8.2 Class Histogram Comparison

`GET /api/compare/objects?a=s1&b=s2&sort=shallow&limit=500`

- `sort`: `shallow` (default) / `instances` / `retained` / `name`; the first three sort by descending absolute delta
- `limit`: Defaults to `500`

```json
{
  "a": { "id": "s1", "name": "v1.vlxsnap", "path": "/tmp/v1.vlxsnap" },
  "b": { "id": "s2", "name": "v2.vlxsnap", "path": "/tmp/v2.vlxsnap" },
  "sort": "shallow", "total": 278,
  "instancesBefore": 27341, "instancesAfter": 41105,
  "shallowBefore": 8388608, "shallowAfter": 43515904,
  "maxAbsInstanceDelta": 13764, "maxAbsShallowDelta": 35127296, "maxAbsRetainedDelta": 35127296,
  "classes": [
    { "name": "[B", "presence": "both",
      "instancesBefore": 1310, "instancesAfter": 15074, "instanceDelta": 13764,
      "shallowBefore": 8388608, "shallowAfter": 43515904, "shallowDelta": 35127296,
      "retainedBefore": 8388608, "retainedAfter": 43515904, "retainedDelta": 35127296 }
  ]
}
```

`maxAbs*` reports the largest absolute delta across the **entire result set**, not just the returned page. The UI uses it as the full-scale bar width so bar lengths stay stable when changing page size or paginating.

### 8.3 Hot Spots Comparison

`GET /api/compare/hotspots?a=s1&b=s2&kind=cpu&threadState=runnable&aggregation=method&limit=300`

`kind` is `cpu` (default) or `alloc`; `threadState`, `aggregation`, and `measure` behave identically to section 2.

```json
{
  "a": {}, "b": {}, "kind": "cpu", "unit": "nanos",
  "totalBefore": 10820000000, "totalAfter": 10640000000, "total": 42,
  "analysisLimit": 1500, "truncatedBefore": false, "truncatedAfter": false,
  "maxAbsSelfDelta": 3880000000, "maxAbsTotalDelta": 6720000000,
  "hotspots": [
    { "name": "DemoApp.legacySort()", "cls": "DemoApp", "sig": "()J",
      "presence": "beforeOnly",
      "selfBefore": 3880000000, "selfAfter": 0, "selfDelta": -3880000000,
      "totalBefore": 3880000000, "totalAfter": 0, "totalDelta": -3880000000,
      "countBefore": 388, "countAfter": 0 }
  ]
}
```

`analysisLimit` is how many top entries were fetched from each side **before pairing** (several times larger than `limit`). Because each input list is capped, `beforeOnly` can mean either that the method disappeared in `b` or that it dropped below the top `analysisLimit`. Whenever `truncatedBefore` or `truncatedAfter` is `true`, the UI must surface this caveat so users do not mistake falling off the top-N list for complete removal.

### 8.4 Call Tree Comparison

`GET /api/compare/tree?a=s1&b=s2&kind=cpu&minWeight=1000000`

Uses the same flat-array-with-parent-index structure as section 2 (`parent` is an index into `nodes`, `-1` for roots, parents always precede children), augmented with before/after pairs and `presence`.

```json
{
  "a": {}, "b": {}, "kind": "cpu", "unit": "nanos",
  "totalBefore": 10820000000, "totalAfter": 10640000000,
  "minWeight": 1000000, "truncated": false,
  "nodes": [
    { "id": 0, "parent": -1, "name": "java.lang.Thread.run()", "presence": "both",
      "totalBefore": 10820000000, "totalAfter": 10210000000, "totalDelta": -610000000,
      "selfBefore": 0, "selfAfter": 0, "selfDelta": 0,
      "countBefore": 1082, "countAfter": 1021 }
  ]
}
```

`minWeight` prunes any branch whose total weight is below the threshold on **both** sides. This pruning is safe because a child's total weight never exceeds its parent's, so if the parent is light on both sides, no descendant delta can exceed the threshold either. Defaults to `0` (no pruning).

`truncated: true` indicates the output hit the 60,000-node limit. Children at every level are sorted by descending absolute delta, so depth-first traversal visits the largest changes first and truncation drops only smaller deltas.

The synthetic virtual root combining both trees is omitted from `nodes` because it has no corresponding method; its combined totals appear at the top level as `totalBefore` and `totalAfter`.

### 8.5 Probe Comparison

Probe comparison answers "which SQL query slowed down?" and "which HTTP endpoint regressed?". CPU comparisons miss these issues because a thread waiting for a database response is not burning CPU and barely shows up in CPU samples.

Both endpoints reuse the existing comparison routes with `kind=probe`, since the payload shape is consistent even though the domain differs.

#### Grouped Hot Spots: Count and Latency Deltas per SQL Template

`GET /api/compare/hotspots?kind=probe&a=s1&b=s2&probe=jdbc&split=&limit=200`

- `probe`: Filter to a single probe by **name** (such as `jdbc` or `redis`); empty disables filtering
- `split`: Filter to calls under a single endpoint (exact string match); empty disables filtering
- `limit`: Maximum rows returned, default `200`

**Why probes are filtered by name rather than ID:** numeric probe IDs are assigned per snapshot, and adding a built-in probe shifts subsequent IDs. Filtering by numeric ID could silently compare JDBC in one snapshot against HTTP in another, producing plausible-looking numbers with completely wrong conclusions. If a named probe does not exist in one snapshot, that side is treated as empty and the diff accurately shows all entries on the other side as added/removed—reflecting a genuine configuration difference rather than an error.

```json
{
  "a": { "id": "s1", "name": "before.vlxsnap", "path": "/tmp/before.vlxsnap" },
  "b": { "id": "s2", "name": "after.vlxsnap", "path": "/tmp/after.vlxsnap" },
  "kind": "probe", "unit": "nanos", "probe": "jdbc", "split": "",
  "totalBefore": 10000000, "totalAfter": 10000000,
  "countBefore": 1, "countAfter": 10,
  "total": 1,
  "maxAbsTotalDelta": 0, "maxAbsCountDelta": 9,
  "groups": [
    { "payload": "select name from users where id = ?", "probeName": "JDBC",
      "presence": "both",
      "countBefore": 1, "countAfter": 10, "countDelta": 9,
      "totalBefore": 10000000, "totalAfter": 10000000, "totalDelta": 0,
      "avgBefore": 10000000, "avgAfter": 1000000, "avgDelta": -9000000,
      "maxBefore": 10000000, "maxAfter": 1000000 }
  ]
}
```

The example above illustrates a classic N+1 query regression: **total time did not change at all, only invocation count did.** Reporting count and duration separately is essential—doubling total time could mean a query became twice as slow or was executed twice as often, which look identical in total time but require completely different fixes.

Matching uses the **literal `payload` text**, not string-pool indices (each snapshot builds its own string table). It also intentionally skips the lambda-address normalization from section 8.1—SQL templates do not contain hidden lambda addresses, whereas normalizing hex literals would corrupt statements such as `where hash = 0xabc`.

#### Two-Level Tree: Endpoints and Their Nested SQL Calls

`GET /api/compare/tree?kind=probe&a=s1&b=s2&minWeight=1000000`

Level 1 holds endpoints (splitting contexts), and level 2 holds the SQL or downstream calls invoked under each endpoint. Unlike CPU Call Trees, this tree is inherently two levels deep.

```json
{
  "a": {}, "b": {},
  "kind": "probe", "unit": "nanos",
  "totalBefore": 20000000, "totalAfter": 50000000,
  "minWeight": 1000000,
  "hasSplitsBefore": true, "hasSplitsAfter": true,
  "truncated": false,
  "nodes": [
    { "id": 0, "parent": -1, "name": "GET /orders/{}", "presence": "both",
      "countBefore": 1, "countAfter": 1, "countDelta": 0,
      "totalBefore": 20000000, "totalAfter": 50000000, "totalDelta": 30000000,
      "nestedCountBefore": 2, "nestedCountAfter": 2,
      "nestedNanosBefore": 10000000, "nestedNanosAfter": 30000000 },
    { "id": 1, "parent": 0, "name": "select name from users where id = ?", "presence": "both",
      "countBefore": 2, "countAfter": 2, "countDelta": 0,
      "totalBefore": 10000000, "totalAfter": 30000000, "totalDelta": 20000000,
      "nestedCountBefore": 0, "nestedCountAfter": 0,
      "nestedNanosBefore": 0, "nestedNanosAfter": 0 }
  ]
}
```

`nodes` follows the same ordering as section 8.4: parents precede children, `parent` is an array index, and `-1` marks level 1.

At the endpoint level, `totalBefore` / `totalAfter` measure the **request itself**, not the sum of nested SQL queries. A request also includes serialization, template rendering, and lock waits. Downstream probe totals are tracked separately in `nestedCount*` and `nestedNanos*` so you can immediately tell whether a regression came from the database—in the example above, the endpoint slowed by 30 ms, of which 20 ms came from SQL and 10 ms from elsewhere. On level-2 nodes, all four `nested*` fields are always `0`.

Events outside any endpoint are grouped under a fallback node named `(Outside any endpoint)` (covering schema migrations, seed scripts, scheduled jobs, etc.) so the sum across groups reconciles with total probe events.

`minWeight` prunes branches that are light on both sides. For endpoint nodes, weight is evaluated using the **maximum** of request duration and nested call duration: a fast endpoint that triggers heavy asynchronous or multi-threaded downstream SQL must not be pruned. This differs from section 8.4's CPU diff tree where child weight never exceeds parent weight.

`hasSplitsBefore` / `hasSplitsAfter` indicate whether a splitting probe (such as HTTP Server) was active during each capture. When both are `false`, only the fallback node exists, and the UI should explain how to enable splitting rather than presenting a confusing tree.

### 8.6 Telemetry Comparison

`GET /api/compare/telemetry?ids=s1,s2,s3&measure=last&channels=0,5`

**This is the only comparison endpoint that supports comparing more than two snapshots at once**: `ids` is a comma-separated list of at least two session IDs with no fixed upper bound (`a` and `b` are also accepted for consistency with the other comparison endpoints).

Why telemetry is special: telemetry is a time series, and two snapshots rarely share the same duration or start/end alignment—overlaying raw curves by elapsed timestamp compares unrelated moments. Instead, **each snapshot's curve is reduced to summary statistics and arranged across snapshots**, turning the x-axis into snapshot order so 3 or 5 snapshots plot just as cleanly as 2.

`measure` chooses which statistic the UI charts by default: `last` (default, value at end of capture) / `max` / `avg` / `min` / `first`. All five statistics are returned in every response so switching metrics requires no additional request.

```json
{
  "measure": "last",
  "snapshots": [
    { "id": "s1", "name": "v1.vlxsnap", "path": "/tmp/v1.vlxsnap",
      "createdAt": 1755340000000, "durationNanos": 12000000000 }
  ],
  "channels": [
    { "id": 5, "name": "Threads", "unit": "count",
      "stats": [
        { "present": true, "points": 12, "min": 11, "max": 13, "avg": 12, "first": 11, "last": 13 },
        { "present": false }
      ] }
  ]
}
```

`stats` aligns 1-to-1 with `snapshots`. `present: false` means **that snapshot did not record this channel**, and all other fields are omitted—the UI must leave a gap rather than plotting `0`, since "not recorded" is not "zero". Channels absent from every selected snapshot are omitted from `channels`.

A `unit` of `permyriad` represents parts per 10,000 (basis points): the agent stores CPU load as integer permyriad values to avoid floating-point fields in the snapshot format.

### 8.7 Comparison Routes

| Path | Page |
|---|---|
| `/compare` | Select snapshots to compare or open additional snapshots |
| `/compare/objects` | Class instances and memory footprint |
| `/compare/hotspots` | CPU Hot Spots comparison |
| `/compare/alloc-hotspots` | Allocation Hot Spots comparison |
| `/compare/tree` | CPU Call Tree comparison |
| `/compare/alloc-tree` | Allocation Call Tree comparison |
| `/compare/probe-hotspots` | Probe Hot Spots comparison; `?probe=` selects probe by name |
| `/compare/probe-tree` | Two-level endpoint and SQL comparison |
| `/compare/telemetry` | Telemetry comparison |

Selected snapshots are encoded in `?ids=s1,s2` in selection order (`#1` is baseline "before", `#2` is "after"; the telemetry view uses all listed IDs). Filter, sort, and Method Filters (`filters`, see section 2.2) state also lives in query parameters, making every comparison view directly addressable, refresh-safe, and shareable. The Method Filters page writes edited rules back into `filters`, which all CPU views consume.

## 9. Probes

Probes answer "what did this operation do and how long did it take?"—the JDBC probe records SQL statements, and the HTTP probe records requests.

Do not conflate Probes with CPU views: CPU views show where CPU cycles were spent across methods, whereas Probes show wall-clock latency spent on external operations such as SQL queries. A slow query waiting on the database barely appears in CPU sampling because the thread is idle while waiting.

| Method | Path | Description |
|---|---|---|
| GET | `/api/sessions/{id}/probes` | List of probes with event counts and total durations |
| GET | `/api/sessions/{id}/probes/events` | Probe event list |
| GET | `/api/sessions/{id}/probes/hotspots` | Grouped by normalized payload |
| GET | `/api/sessions/{id}/probes/backtrace` | Reverse call tree for a payload: which code paths issued it |
| GET | `/api/sessions/{id}/probes/splits` | Grouped by splitting context (endpoint latency ranking) |
| GET | `/api/sessions/{id}/probes/controls` | Control Objects (detects unclosed resource leaks) |
| GET | `/api/sessions/{id}/probes/telemetry` | Two time-bucketed series: events/sec and average latency |
| GET | `/api/sessions/{id}/probes/events/{eventId}` | Single event with full call stack |

### 9.1 Probe List

`GET /api/sessions/{id}/probes`

```json
{
  "total": 3502,
  "stackDepth": 32,
  "probes": [
    { "id": 0, "name": "jdbc", "displayName": "JDBC",
      "eventCount": 3502, "totalNanos": 289924698, "threwCount": 625,
      "throttledCount": 0, "custom": false,
      "resolveNanos": 0, "resolveCalls": 0, "resolveFailures": 0 }
  ]
}
```

`custom: true` marks a user-defined probe (see `docs/custom-probes.md`), making it clear when troubleshooting whether extraction logic came from a built-in probe or a user configuration.

The final three fields apply only to custom probes (always `0` for built-in probes) and measure the overhead of **extracting the payload string itself**: `resolveNanos` is cumulative nanoseconds spent resolving, `resolveCalls` is the invocation count, and `resolveFailures` is how many resolutions failed. Because extraction chains run on application threads in the hot path using user-selected methods, measuring and surfacing their actual cost lets users verify overhead directly. A non-zero `resolveFailures` means some events have empty payloads; agent logs identify which step in the resolution chain failed.

In the event list (section 9.2), `eventTypeName` for custom probes carries the intercepted method name from the matching rule. Built-in probe event names (such as JDBC `Query` or `Update`) are known to the analyzer, whereas custom probe event types are rule indices known only to the collector and stored in `META` under `probe.<id>.event.<index>`. This prevents multi-rule custom probes from displaying opaque labels like "Type 0" and "Type 1".

`stackDepth` records the configured per-event stack capture depth (`probestack=` agent option); `0` means no stacks were captured. The UI uses it to explain why opening an event shows no stack trace rather than appearing broken.

### 9.2 Probe Event List

`GET /api/sessions/{id}/probes/events?probe=&thread=&q=&minNanos=0&sort=time&limit=2000&offset=0`

- `probe`: Filter to a single probe by numeric ID
- `thread`: Filter to a single thread ID
- `q`: Case-insensitive substring match against `payload`
- `minNanos`: Minimum event duration in nanoseconds
- `sort`: `time` (default) / `duration`

```json
{
  "total": 3502,
  "events": [
    { "id": 1003, "timeNanos": 1204000000, "durationNanos": 6701583,
      "probeId": 0, "probeName": "JDBC", "eventType": 0, "eventTypeName": "Query",
      "threadId": 0, "threadName": "main",
      "payload": "select u.city, count(*), sum(o.amount) from users u join orders o ...",
      "threw": false, "hasStack": true,
      "stackTop": "org.h2.jdbc.JdbcStatement.executeQuery" }
  ]
}
```

When `hasStack` is `false`, ignore `stackTop` (it is an empty string). In the snapshot format, `stackId = 0` does not mean "absent"—node `0` is a real stack tree entry, so showing it without checking `hasStack` would attribute an unrelated method to the SQL statement.

`threw` indicates that the operation exited via an exception, which is a key distinction when triaging latency versus failures.

`eventTypeName` is a human-readable event type name. Because event type IDs are probe-specific and not tabulated in the snapshot, built-in probes map to known names while unrecognized types fall back to `Type N`.

`payload` is the normalized template. To see a raw example, inspect `sampleText` on the hotspot entry, or capture with `normalize=false` (which creates one group per literal string and is intended only for debugging normalization itself).

### 9.3 Grouped Hot Spots (by Payload)

`GET /api/sessions/{id}/probes/hotspots?probe=&sort=total&limit=200`

- `sort`: `total` (default, by cumulative duration) / `count` / `avg` / `max`

```json
{
  "groupCount": 1630,
  "totalNanos": 289924698,
  "groups": [
    { "payload": "select u.city, count(*), sum(o.amount) from users u join orders o ...",
      "probeId": 0, "probeName": "JDBC",
      "count": 625, "totalNanos": 129458000, "avgNanos": 207132,
      "minNanos": 21000, "maxNanos": 6701583,
      "threwCount": 0, "sampleEventId": 1003,
      "sampleText": "select u.city, count(*), sum(o.amount) from users u join ..." }
  ]
}
```

`payload` is the **normalized template**, not the raw query: literals are replaced with `?`, comments are stripped, and `IN (...)` lists collapse to a single placeholder so `where id = 1` and `where id = 2` aggregate together. Normalization happens on the agent so hundreds of thousands of raw strings are never emitted.

`sampleText` preserves **one concrete example** for the template. The template tells you *which query family* is slow, while `sampleText` shows *what a real invocation looked like*—without it, readers staring at `where id = ?` have to guess parameter values. The agent retains the first example seen per template (up to 500 templates); empty string if unrecorded.

`sampleEventId` points to the slowest event in the group. Clicking "View Stack Trace" in the UI opens this event—shipping full stacks for hundreds of invocations is unnecessary, and the slowest event is the most actionable.

Before vs. after normalization on the same benchmark target: **2,002 events collapsed from 1,630 groups down to 8 groups.**

### 9.4 Single Event with Call Stack

`GET /api/sessions/{id}/probes/events/{eventId}`

Contains all fields of an event list item plus `stack`, ordered from top frame to bottom frame:

```json
{
  "id": 1003, "durationNanos": 6701583, "probeName": "JDBC", "threadName": "main",
  "payload": "select u.city, count(*), sum(o.amount) from users u join orders o ...",
  "hasStack": true,
  "stack": [
    { "className": "org.h2.jdbc.JdbcStatement", "methodName": "executeQuery",
      "signature": "(Ljava/lang/String;)Ljava/sql/ResultSet;",
      "sourceFile": "JdbcStatement.java" },
    { "className": "JdbcDemo", "methodName": "main",
      "signature": "([Ljava/lang/String;)V", "sourceFile": "JdbcDemo.java" }
  ]
}
```

The first frame is the method that initiated the probed operation. Internal profiler frames are stripped during capture and never appear here.

### 9.5 Grouped by Endpoint (Splits)

`GET /api/sessions/{id}/probes/splits?sort=total&limit=200&children=false&childLimit=200`

- `sort`: `total` (default) / `count` / `avg` / `max`
- `children`: When `true`, includes the nested call breakdown beneath each endpoint (a full two-level tree)
- `childLimit`: Maximum child entries per endpoint, default `200`

Answers "which endpoint is slow?".

```json
{
  "splitCount": 3,
  "hasSplits": true,
  "outside": { "count": 1003, "totalNanos": 57000000 },
  "splits": [
    { "name": "GET /reports/top", "probeId": 1, "probeName": "HTTP Server",
      "count": 20, "totalNanos": 20012000, "avgNanos": 1000600, "maxNanos": 3900000,
      "threwCount": 0, "nestedCount": 40, "nestedNanos": 19200000 }
  ]
}
```

`totalNanos` is the wall-clock duration of the **request itself**, not the sum of its nested SQL queries. A request also includes serialization, rendering, and lock contention; substituting SQL sum for endpoint duration would hide endpoints that are slow outside the database. Downstream calls are reported separately in `nestedCount` and `nestedNanos`, allowing direct comparison against `totalNanos`.

`outside` aggregates events **not belonging to any endpoint** (such as DDL initialization, batch loaders, or scheduled tasks) so endpoint totals reconcile with total probe events.

`hasSplits: false` indicates no splitting probe was active during capture (for example, JDBC was enabled without HTTP Server); the UI hides the splits view instead of displaying an empty table.

With `children=true`, each split gains two fields and `outside` gains three:

```json
{
  "outside": {
    "count": 1003, "totalNanos": 57000000,
    "name": "(Outside any endpoint)",
    "childrenTruncated": false,
    "children": [ { "name": "select count(*) from orders", "probeId": 0,
                    "probeName": "JDBC", "count": 1003, "totalNanos": 57000000,
                    "avgNanos": 56829, "maxNanos": 210000, "threwCount": 0 } ]
  },
  "splits": [
    { "name": "GET /reports/top", "count": 20, "totalNanos": 20012000,
      "nestedCount": 40, "nestedNanos": 19200000,
      "childrenTruncated": false,
      "children": [ { "name": "select count(*) from orders", "count": 20,
                      "totalNanos": 18000000, "avgNanos": 900000,
                      "maxNanos": 2100000, "threwCount": 0, "probeId": 0,
                      "probeName": "JDBC" } ] }
  ]
}
```

Children are sorted by descending `totalNanos` and sum to the parent's `nestedNanos`. When `childrenTruncated` is `true`, `childLimit` cut off the tail so the child sum will be smaller than `nestedNanos`; surfacing this flag prevents the appearance of mismatched totals.

Children are opt-in via `children=true` because the endpoint list view does not need them and real snapshots can have tens of thousands of nested entries.

### 9.6 Drilling Down from an Endpoint to SQL

`GET /api/sessions/{id}/probes/hotspots?split=GET%20/reports/top`

Both `hotspots` and `events` accept `split`, taking the endpoint `name` from section 9.5.

This answers "which SQL query makes this endpoint slow?". Without `split`, a query executed by three different endpoints collapses into a single row (for example 320 total calls); filtering by `split=GET /reports/top` isolates just the 20 calls executed under that endpoint.

The response includes `split` (the active filter, or `""` when unfiltered) and `hasSplits` (whether the snapshot contains split context).

### 9.6.1 Reverse Call Tree (Backtrace) for a Payload

`GET /api/sessions/{id}/probes/backtrace?payload=select+*+from+orders+where+id+%3D+%3F&probe=&split=`

- `payload`: Exact payload string to aggregate; **required**. Omitting it returns `400`—aggregating all SQL queries into one backtrace would mix unrelated callers and point engineers to the wrong code.
- `probe`, `split`: Optional filters matching section 9.2 and 9.6.

This fills the gap left by inspecting only the slowest single event's stack. A single SQL template is often issued from multiple places—a list endpoint, an export job, and a cache-miss loader. Inspecting only the slowest invocation hides the other callers, whereas knowing *all* call sites issuing a query is essential before changing code.

```json
{
  "payload": "select * from orders where id = ?",
  "eventCount": 734,
  "totalNanos": 47800000,
  "noStackCount": 0,
  "stackDepth": 32,
  "totalWeight": 47800000,
  "nodes": [
    { "id": 0, "parent": -1, "name": "org.postgresql.jdbc.PgStatement.execute",
      "cls": "org.postgresql.jdbc.PgStatement", "sig": "()Z",
      "total": 47800000, "self": 0, "count": 734 },
    { "id": 1, "parent": 0, "name": "com.demo.OrderRepository.findById",
      "cls": "com.demo.OrderRepository", "sig": "(J)V",
      "total": 47800000, "self": 0, "count": 734 }
  ]
}
```

`nodes` uses the exact same flat-array-with-parent-index shape as CPU Hot Spots backtraces (section 2): **parents always precede children**, allowing the frontend to reuse the same renderer. Roots are the frames that executed the probed call, and deeper levels walk backward toward callers.

`noStackCount` counts events in the group that **had no recorded call stack** and therefore could not enter the tree. Reporting it explicitly explains why tree counts may be lower than the group total in section 9.3 (typically because `probestack=0`, reflected by `stackDepth == 0`).

Percentages use `totalWeight` (events with stacks) as the denominator rather than `totalNanos` (which includes stackless events), ensuring branch percentages sum to 100%.

### 9.7 Control Objects (Resource Leak Detection)

`GET /api/sessions/{id}/probes/controls?leaked=false&sort=alive&limit=2000`

- `leaked`: When `true`, returns only objects still open at the end of recording
- `sort`: `alive` (default, longest-lived first) / `open` (by open timestamp)

```json
{
  "total": 46,
  "leakedCount": 5,
  "matched": 5,
  "objects": [
    { "id": 42, "probeId": 0, "probeName": "JDBC",
      "name": "jdbc:h2:mem:leak;DB_CLOSE_DELAY=-1",
      "openNanos": 205700000, "closeNanos": -1, "aliveNanos": 329600000,
      "leaked": true, "threadId": 0, "threadName": "main",
      "openStackTop": "java.sql.DriverManager.getConnection",
      "openStack": [ { "className": "java.sql.DriverManager", "methodName": "getConnection",
                       "signature": "...", "sourceFile": "DriverManager.java" } ] }
  ]
}
```

**Control Objects** represent long-lived resources that must be opened and closed, such as database connections or sockets. `leaked: true` (equivalently `closeNanos: -1`) marks resources that remained open when capture ended.

`openStack` is essential—knowing a connection leaked without knowing which call site opened it is not actionable.

For unclosed objects, `aliveNanos` is measured up to the end of recording; for closed objects, it is the actual open-to-close lifetime, allowing both to be ranked meaningfully together.

### 9.8 Probe Telemetry

`GET /api/sessions/{id}/probes/telemetry?probe=&split=&buckets=120`

```json
{
  "bucketNanos": 54000000,
  "buckets": 10,
  "eventsPerSecond": [0, 19, 0, 4334, 0, 0, 0, 0, 0, 0],
  "avgNanos": [0, 116657000, 0, 116000, 0, 0, 0, 0, 0, 0]
}
```

Two time-bucketed series answer what aggregate averages hide: "was this endpoint consistently slow, or did it spike during one specific minute?".

`eventsPerSecond` is normalized to a per-second rate rather than raw per-bucket counts, so chart heights stay comparable regardless of recording duration and bucket width.

Series are computed on the fly from the in-memory probe event table rather than stored redundantly during capture, avoiding duplicate state that could drift out of sync.

### 9.9 Throttling

Each entry in the probe list (section 9.1) includes `throttledCount`: the number of events dropped due to rate limiting.

Throttling is enforced by the probe framework, defaulting to 200,000 events **per probe, per thread, per second** (configurable via `maxeventspersecond=`; `0` disables throttling). It protects the snapshot when an instrumented method is unexpectedly hot—for example, a tight loop throwing exceptions can otherwise flood the snapshot and crowd out the rest of the recording.

A non-zero `throttledCount` means the probe data was clipped and must be displayed visibly—otherwise a throttled period looks deceptively quiet, masking the exact burst that needs attention.

Custom probes share the same throttling mechanism and report `throttledCount` identically.

### 9.10 Custom Probes

Users can define custom probes without modifying agent code via a YAML file (`probefile=`), an inline CLI definition (`probe=`), or `@VlxProbe` annotations in application code (`annotations=`). Once attached, custom probes behave identically to built-in probes across every endpoint—same probe list, hotspots, splits, and drill-down—plus the four custom metadata/overhead fields documented in section 9.1.

See `docs/custom-probes.md` for syntax, safety guardrails, and troubleshooting guidance.

## 10. Exceptions

Exceptions are aggregated during capture by `(exception class, throw site)`, so this API returns a summary table rather than individual throw events. Not storing every individual throw is an intentional design choice to avoid extreme data amplification (see `docs/snapshot-format.md` section 3.23).

**Disabled by default.** Enable via the agent option `exceptions=true`.

### 10.1 Throw Site List

```
GET /api/sessions/{id}/exceptions?sort=count&q=&limit=200
```

`sort` accepts `count` (total throws, default) or `uncaught` (uncaught throws). `uncaught` is often higher-signal: control-flow exceptions are caught immediately, whereas uncaught exceptions usually indicate real failures. `q` performs a substring match against exception class names and throw sites.

```json
{
  "enabled": true,
  "seen": 40050,
  "dropped": 0,
  "overCapacity": 0,
  "maxPerSecond": 50000,
  "siteCount": 4,
  "matched": 4,
  "totalCount": 40050,
  "totalUncaught": 50,
  "sites": [
    {
      "index": 0,
      "exceptionClass": "java.lang.NumberFormatException",
      "throwSite": "java.lang.Integer.parseInt",
      "sourceFile": "Integer.java",
      "location": 212,
      "count": 20000,
      "uncaughtCount": 0,
      "firstNanos": 31198000,
      "lastNanos": 123533000,
      "hasStack": true,
      "stackTop": "java.lang.Integer.parseInt()"
    }
  ]
}
```

The first five fields account for **recording completeness** and must be shown prominently at the top of the UI. When `dropped` is large relative to `seen`, the table represents a sample rather than an exhaustive count; hiding those counters would make clipped data look complete.

`uncaughtCount` counts throws for which JVMTI found no matching `catch` block on the stack. Note that JVMTI walks up the stack when reporting the event, so exceptions caught several frames higher are still counted as caught; only exceptions propagating all the way out of the thread entry point increment `uncaughtCount`.

### 10.2 Single Throw Site with Call Stack

```
GET /api/sessions/{id}/exceptions/{index}
```

Returns the same fields as a list row plus `stack`, using the same frame shape as section 9.4.

**This stack is captured on the first throw at that site**, not the last or an average. Because throws from the same bytecode location usually follow a similar path, retaining one representative stack reveals the calling business path without reintroducing per-throw data amplification.

## 11. GC Activity

```
GET /api/sessions/{id}/gc?limit=5000
```

```json
{
  "count": 33,
  "totalPauseNanos": 10882000,
  "maxPauseNanos": 1663000,
  "fullCount": 1,
  "reclaimedBytes": 2444000000,
  "named": 33,
  "detailUnmatched": 0,
  "collectors": [
    { "name": "G1 Young Generation", "count": 32, "totalPauseNanos": 9219000, "maxPauseNanos": 563000 }
  ],
  "causes": [{ "cause": "G1 Evacuation Pause", "count": 32 }],
  "events": [
    {
      "timeNanos": 58453000,
      "durationNanos": 563000,
      "collectorName": "G1 Young Generation",
      "cause": "G1 Evacuation Pause",
      "heapUsedBefore": 28876544,
      "heapUsedAfter": 5986192,
      "reclaimedBytes": 22890352,
      "full": false
    }
  ]
}
```

This endpoint answers a different question than telemetry channel 11 (`Cumulative GC Time`). The cumulative curve only increases and tells you total GC time so far; this endpoint tells you *which individual pause lasted longest and what the heap looked like before and after*. Diagnosing sporadic latency spikes requires individual pause records, since a 200 ms pause barely registers as a tiny step on a cumulative curve.

**The two halves of each record come from different sources, so read `named` and `detailUnmatched` together.** Pause timestamps and durations come from JVMTI GC callbacks with nanosecond precision, whereas collector name, GC cause, and before/after heap usage come from Java-side GC notifications. JVMTI GC callbacks run inside a restricted JVM state (safe-for-GC-callback functions only) where querying collector names is illegal, so metadata must arrive via the Java bridge.

- `named < count`: some pauses lack detail metadata, most commonly because `-agentpath` was attached without `-javaagent`. Pause durations remain accurate; only collector names and heap sizes are absent.
- `detailUnmatched > 0`: some Java GC notifications had no matching JVMTI pause. This is normal—JVMTI fires only for stop-the-world pauses, while JMX GC notifications also fire for concurrent collection phases.

Correlation matches by timestamp within a 50 ms window, which accounts for millisecond-level granularity of JVM uptime timestamps in GC notifications.

## 12. Request Tracing

When a request crosses multiple processes, each process records its own snapshot with no inherent link between them. Request Tracing bridges snapshots by having the caller inject a W3C `traceparent` header and the callee extract and continue it, linking spans across snapshots under a shared trace ID.

**Terminology:** a **trace** is the end-to-end journey of a request across all processes under a single trace ID; a **span** is one segment of work within a single process. See `docs/request-tracing.md` for full design details.

| Method | Path | Description |
|---|---|---|
| GET | `/api/sessions/{id}/traces` | List traces present in this snapshot |
| GET | `/api/sessions/{id}/traces/{traceId}` | All spans of a trace within this process |
| GET | `/api/sessions/{id}/traces/{traceId}/spans/{spanId}/calls` | Probe calls inferred to have occurred on that thread during the span |
| GET | `/api/traces/{traceId}` | **Which open snapshots also contain this trace** |

The final endpoint is the only one without a session ID—it powers cross-process navigation without forcing the UI to guess which snapshot holds the next hop.

### 12.1 Trace List

`GET /api/sessions/{id}/traces?sort=longest&limit=200`

Five `sort` modes: `longest` (default, longest local span), `time` (start timestamp), `spans` (span count), `wait` (waiting time), and `busy` (non-waiting time).

```json
{
  "enabled": true,
  "continued": 12,
  "injected": 13,
  "injectFailed": 0,
  "malformed": 0,
  "overflow": 0,
  "batchShared": 0,
  "untrackedCalls": 0,
  "splitCalls": 240,
  "spanCount": 25,
  "traceCount": 13,
  "waitingSpanCount": 3,
  "traces": [
    {
      "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
      "rootName": "GET http://inventory/api/stock/{}",
      "rootKind": "client",
      "spanCount": 2,
      "serverSpans": 1,
      "clientSpans": 1,
      "startNanos": 412196708,
      "localSpanNanos": 59948042,
      "longestSpanNanos": 59948042,
      "busyNanos": 12948042,
      "waitNanos": 47000000
    }
  ]
}
```

`busyNanos` and `waitNanos` are retained as legacy numeric aliases; they are sums across spans and must not be treated as end-to-end wall-clock time or actual CPU time. All 64-bit integer fields also provide a sibling `*Exact` decimal string field, which frontends and exporters should use to preserve precision.

Each span reports `waitMeasured`, `waitComplete`, and `cpuTimeMeasured=false`. Unmeasured wait, complete wait, and incomplete wait are three distinct states; a completely measured zero wait is still `waitMeasured=true`. The trace summary additionally reports `waitUnmeasuredSpanCount`, `waitIncompleteSpanCount`, and `measuredWaitNanos`. `uncoveredWallNanos` is returned as a decimal string only when wait measurement is complete across all spans (and `null` otherwise); it represents wall-clock time not covered by observed waits and must not be labeled as CPU time. `waitingSpanCount` counts only spans with non-zero wait and must not be used to infer measurement capability. Cross-thread waits take the interval union; see [Request Tracing](request-tracing.md) for detailed constraints.

**`localSpanNanos` is not end-to-end latency.** It measures wall-clock duration covered by spans inside this process only; work performed in other processes is absent from this snapshot. Because it is always a lower bound on total latency, the UI must label it clearly.

The top-level accounting counters are critical for interpreting trace fidelity:

- `continued`: Spans that successfully continued an upstream trace by reading an incoming header.
- `injected`: Outbound calls where `traceparent` was successfully injected.
- **`injectFailed`**: Outbound calls where the HTTP client's request object was immutable and header injection failed. **Must be displayed prominently**—missing links downstream are caused by failed injection, not missing downstream capture (for example, immutable request objects in OkHttp and `java.net.http`).
- `malformed`: Incoming trace headers that could not be parsed.
- `overflow`: Spans dropped because nesting exceeded the depth cap.
- **`batchShared`**: Spans that **share the same inbound batch duration** with other traces. A single Kafka `poll` fetches a batch of records belonging to multiple traces; each trace gets its own span, but `poll` latency belongs to the batch fetch and cannot be subdivided per record, so every span carries the shared poll duration. **When non-zero, the UI must warn users** so they do not sum those spans and double-count latency.
- **`untrackedCalls`**: Number of probe events not associated with any request context (`splitCalls` is the total). Rather than a new collector metric, this counts probe events with an empty split context—in a snapshot with splitting enabled, untracked calls usually occur on worker threads where context was not propagated, signaling that cross-thread propagation should be enabled.

### 12.2 Spans of a Trace

`GET /api/sessions/{id}/traces/{traceId}`

```json
{
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "spanCount": 2,
  "startNanos": 412196708,
  "localSpanNanos": 59948042,
  "spans": [
    {
      "spanId": "00f067aa0ba902b7",
      "parentSpanId": "0000000000000000",
      "parentIsRemote": false,
      "name": "GET http://inventory/api/stock/{}",
      "kind": "client",
      "startNanos": 412196708,
      "durationNanos": 59948042,
      "waitNanos": 47000000,
      "busyNanos": 12948042,
      "threadId": 12,
      "threadName": "http-nio-127.0.0.1-18799-exec-2"
    }
  ]
}
```

`durationNanos` is the wall-clock duration of the span, `waitNanos` is the observed waiting portion (parked, blocked, or monitor wait), and `busyNanos` is the remainder (`durationNanos - waitNanos`). **`waitNanos == 0` means "no wait measured", not "guaranteed zero wait"**: only paths explicitly instrumented by the collector produce non-zero wait durations.

`kind` is either `server` (inbound call handled by this process) or `client` (outbound call made by this process).

**`parentIsRemote: true` means the parent span ran in another process** and has no matching span in this snapshot. This is the normal cross-process handoff indicator used by the UI to draw an incoming remote hop.

An all-zero `parentSpanId` (`0000000000000000`) indicates this process originated the trace.

### 12.2.1 Probe Calls Inferred Within a Span

`GET /api/sessions/{id}/traces/{traceId}/spans/{spanId}/calls?limit=200`

**These associations are inferred, not directly recorded.** Spans in the snapshot do not carry call stacks or explicit edges to probe events. Instead, this endpoint filters the probe event table for events on the same thread whose timestamps fall within the span's `[fromNanos, toNanos]` interval.

```json
{
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "spanId": "00f067aa0ba902b7",
  "spanName": "GET http://inventory/api/stock/{}",
  "threadId": 12,
  "threadName": "http-nio-8080-exec-1",
  "fromNanos": 412196708,
  "toNanos": 472144750,
  "overlappingSpanCount": 1,
  "inferred": true,
  "callCount": 2,
  "totalNanos": 3000000,
  "calls": [
    { "id": 11, "timeNanos": 413000000, "durationNanos": 2100000,
      "probeName": "JDBC", "payload": "select * from stock where sku = ?",
      "threw": false }
  ]
}
```

`inferred` is always `true`; the UI must label results as inferred rather than exact causal ownership.

`overlappingSpanCount` reports how many other spans overlapped this interval on the same thread. **A non-zero value means this table over-attributes calls**—work done inside a child span also shows up under the parent span—and the UI must warn the user.

`id` is the probe event index, which links directly to the Probes view for inspecting the full call stack.

Why spans do not directly store a `stackId`: doing so would require changing the agent writer, snapshot format version, and reader cursors, while older snapshots would still lack the field. This interval-based approximation validates usefulness without breaking format compatibility.

### 12.3 Locating a Trace Across Open Snapshots

`GET /api/traces/{traceId}`

```json
{
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "sessions": [
    {
      "sessionId": "s1",
      "path": "/tmp/front.vlxsnap",
      "processName": "TraceHopDemo front 18798 18799",
      "pid": 28731,
      "spanCount": 2,
      "rootName": "GET http://127.0.0.1:18799/orders/{}"
    },
    {
      "sessionId": "s2",
      "path": "/tmp/back.vlxsnap",
      "processName": "TraceHopDemo back 18799 18798",
      "pid": 28616,
      "spanCount": 2,
      "rootName": "GET /orders/{}"
    }
  ],
  "found": 2
}
```

Searches across **all currently open sessions**, so open all relevant snapshots via `POST /api/sessions/open` first. `found == 1` indicates the trace appears only in the current session.

## 13. Diagnostics

| Method | Path | Description |
|---|---|---|
| GET | `/api/sessions/{id}/diagnostics` | Run all diagnostic analyzers and return conclusions per group |
| GET | `/api/sessions/{id}/diagnostics/{name}` | Run a single diagnostic group with the same structure as the list entry |

All earlier endpoints show *what the data looks like*, assuming you already know which chart to open and what counts as abnormal. Diagnostics work in reverse: they proactively surface actionable findings and tell you which view to inspect next.

Analyzers run in a fixed order:

| `id` | Description | Required Data |
|---|---|---|
| `lock-contention` | Lock contention hot spots: monitors causing the most blocked thread time | Monitor events |
| `gc-pressure` | GC pressure: pause share, single-pause duration, and heap occupancy | GC events |
| `n-plus-one` | N+1 queries: the same SQL template executed repeatedly within a single request | Probe events plus tracing or splitting probes |
| `pool-starvation` | Thread pool starvation: all worker threads occupied and stalled | Thread Dumps |
| `leak-suspects` | Leak Suspects | Heap (requires `heap=true`) |
| The six heap Inspection IDs | See section 3.2 | Heap (requires `heap=true`) |

Query parameters:

- `heap`: Set `true` to include heap-based diagnostics. Defaults to `false` because Leak Suspects and heap Inspections require computing the Dominator Tree, which can take several minutes on tens of millions of objects. When omitted, heap groups explicitly state they were skipped rather than reporting zero findings.
- Any threshold key, such as `gc.maxPauseShare=0.03`. Unrecognized keys return `400` along with the list of valid keys; silently ignoring typos would mislead users into thinking their override took effect.

```json
{
  "total": 1,
  "unavailable": 3,
  "durationNanos": 954747000,
  "heapIncluded": false,
  "thresholds": [
    {
      "key": "gc.maxPauseShare",
      "value": 0.077,
      "label": "Report when GC pause time reaches this share of recording duration",
      "basis": "Based on HotSpot's own GCTimeRatio..."
    }
  ],
  "diagnoses": [
    {
      "id": "n-plus-one",
      "title": "N+1 Queries",
      "summary": "The same SQL template was executed repeatedly within a single request",
      "available": true,
      "unavailableReason": "",
      "count": 1,
      "elapsedMs": 3,
      "conclusions": [
        {
          "index": 0,
          "ref": "n-plus-one/0",
          "title": "This SQL ran 50 times in a single request to 'GET /report', resembling an N+1 query: select name from users where id = ?",
          "detail": "This repetition occurred across 4 requests...",
          "basis": "Triggered when both conditions hold: the same template runs at least 20 times in a single request... Keys: nplusone.minRepeats and nplusone.minRequests.",
          "confidence": "high",
          "confidenceLabel": "High",
          "confidenceReason": "The same repetition occurred in 4 requests, making an isolated batch operation unlikely.",
          "impact": 3300000,
          "impactUnit": "nanos",
          "impactText": "3.3 ms",
          "impactBasis": "Sum of execution durations for this template across the repeating requests.",
          "verify": "In the Probes view, filter by endpoint and drill into this SQL template...",
          "evidence": [
            { "label": "SQL template", "value": "select name from users where id = ?" },
            { "label": "Observed in", "value": "GET /report" },
            { "label": "Max executions per request", "value": "50" }
          ]
        }
      ]
    }
  ]
}
```

Key design principles:

**Conclusions are never ranked across groups.** Lock contention costs time, heap Inspections cost memory, and pool starvation stalls threads—no honest formula can declare whether "3 seconds" is strictly worse than "20 MB". Fabricating a weighted score creates false precision. Instead, conclusions are sorted within each group by that group's native metric, and groups appear in the fixed order above. `impactUnit` specifies the group's unit (`nanos`, `bytes`, or `count`).

**`ref` appears in URLs, so ordering is deterministic.** Running the same snapshot with the same thresholds always yields the same group order and conclusion indices. Changing thresholds creates a separate cache entry keyed by the threshold map so configurations coexist cleanly.

**`confidence` has only three levels (`high`, `medium`, `low`) and always includes `confidenceReason`.** Sampled data has statistical variance—with only three samples, "40 ms blocked" and "400 ms blocked" cannot be reliably separated. Overstating confidence risks sending engineers to optimize healthy code.

**`basis` always states the threshold value, its origin, and its parameter key.** Origins fall into two categories: GC thresholds reference HotSpot's `GCTimeRatio` and `MaxGCPauseMillis` for independent verification; project-chosen defaults are explicitly labeled as such.

**When `available` is `false`, inspect `unavailableReason`.** It specifies what data is missing and which agent flag enables it on the next capture, rather than giving a vague "insufficient data" message or reporting zero findings.

**`verify` tells users where to confirm the finding.** Surfacing a conclusion without a verification path leaves the investigation half-finished.

The CLI command `vprof diagnose <snapshot>` runs the exact same analyzers and thresholds, and integration tests verify that both produce identical numbers.

## 14. Dedicated Recorders & Probe Details

The following APIs are registered on the main router. State, defaults, capacity bounds, enums, and final validation are owned by the backend; the web client reads status, catalog, `configSpec`, and `pageSpec` rather than maintaining a separate copy of business defaults. Older snapshots, older agents, disconnected sessions, and read-only states must clearly surface capability reasons.

| Capability | Base API Path | Full Contract | UI Routes & CLI |
| --- | --- | --- | --- |
| Call Tracer | `/api/sessions/{id}/cpu/call-tracer` | [Status, events, details, and control](call-tracer.md) | `/s/:id/cpu/call-tracer`; `vprof call-tracer <snapshot>` |
| Complexity Analysis | `/api/sessions/{id}/complexity` | [Configuration, recording, bucketing, fitting, and export](complexity.md) | `/s/:id/cpu/complexity`; `vprof complexity <snapshot>` |
| gRPC / Class Loading Details | `/api/sessions/{id}/probes/details` | [Details, analysis, configuration, and control](probe-details.md) | `/s/:id/probes/grpc`, `/s/:id/probes/class-loading`; `vprof probe-details <snapshot>` |

Read operations use `GET`; start/stop, clear, configuration, and create/delete operations use the non-`GET` methods defined in each contract. Invalid parameters return `400`, missing events return `404`, and missing capabilities, stale generations, read-only/disconnected sessions, or recording-state conflicts return `409` per endpoint contract. 64-bit integer IDs, sequence numbers, nanoseconds, and counts are transmitted as decimal strings; empirical floating-point fit metrics are explained separately from exact input sizes.

Deep SPA routes resolve directly to the SPA entry point; API routes, missing static assets, downloads, and documentation never fall back to `index.html`. Browser navigation and restorable filter state should still be verified against actual page URLs, as HTTP entry-point checks do not replace real browser verification.
