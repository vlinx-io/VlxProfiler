# vprof export: Exporting Snapshots to CSV, SVG, and OTLP

Created: 2026-08-25 17:11

Updated: 2026-12-31 15:52

`vprof export` reads a `.vlxsnap` file and writes one of its views to a file or standard output. It starts no server, opens no browser, and requires no interactive input, so it fits directly into CI pipelines.

```
vprof export <snapshot> --view <view> [options]
```

## Quick Start

```bash
# Export biggest objects as CSV
vprof export app.vlxsnap --view biggest-objects -o objects.csv

# Export a Flame Graph as a standalone SVG you can open directly in a browser
vprof export app.vlxsnap --view flame -o flame.svg

# Omit -o to write to stdout and pipe into other tools
vprof export app.vlxsnap --view hotspots -n 20 | column -s, -t
```

## Available Views

| View | Content | Format |
| --- | --- | --- |
| `biggest-objects` | Biggest Objects: top-level dominators in the Dominator Tree, sorted by Retained Size | CSV |
| `class-histogram` | Class Histogram: instance count and memory usage per class | CSV |
| `hotspots` | CPU Hot Spots: self time consumed by each method | CSV |
| `call-tree` | Call Tree flattened into a table with parent row references | CSV |
| `monitors` | Lock contention aggregated by the monitor object's class | CSV |
| `thread-dump` | Thread Dumps: threads with identical stacks grouped together | CSV |
| `lock-graph` | Three edge kinds of the lock history graph: blocked, waited, and held | CSV |
| `flame` | Flame Graph | SVG, or folded/collapsed stacks |
| `cpu-profile` | Complete CPU samples exported as an OpenTelemetry profiles signal | OTLP protobuf, or OTLP/JSON |

The first two views require heap data in the snapshot (`heap=true` during capture); `hotspots`, `call-tree`, `flame`, and `cpu-profile` require CPU sampling; `monitors` and `lock-graph` require lock events; and `thread-dump` requires thread dumps (captured via Triggers—see `docs/triggers.md`). If the required section is absent, the command exits with code `3` (see below).

## Options

| Option | Description | Default |
| --- | --- | --- |
| `-o`, `--output <file>` | Destination file path; writes to stdout when omitted | stdout |
| `--format <format>` | `csv`, `xml`, `html`, `svg`, `collapsed`, `otlp`, or `otlp-json` | Follows view |
| `-n <count>` | Maximum number of rows to export (`0` means all); ignored by `cpu-profile` | 200 |
| `--width <pixels>` | SVG canvas width | 1200 |
| `--min-width <percent>` | Omit SVG frames narrower than this percentage | 0.1 |
| `--dump <index>` | Zero-based index of the thread dump to export for `thread-dump` | 0 |

`--format collapsed` is supported only by the `flame` view and emits folded stacks in the format `bottom;middle;top weight_nanos`, compatible with tools such as speedscope and `flamegraph.pl`.

`--format otlp` and `--format otlp-json` are supported only by the `cpu-profile` view; see "OTLP Export" below.

## Exit Codes

| Code | Meaning |
| --- | --- |
| 0 | Export succeeded |
| 1 | Invalid arguments: unknown view name, missing snapshot path, or incompatible format/view pair |
| 2 | Snapshot unreadable: file missing, not a valid snapshot, or truncated |
| 3 | Snapshot readable, but the requested view has no data |
| 4 | Output write failed: directory could not be created, permission denied, or disk full |

Separating exit codes `2` and `3` is intentional. Code `2` indicates a broken environment or artifact where the entire profiling run is untrustworthy; code `3` indicates a valid snapshot that simply did not collect that data category (for example, `locks=true` was not enabled). In CI, code `2` should fail the pipeline while code `3` can typically skip that step and continue.

## Output Streams

**Data goes strictly to stdout; status messages and summaries go strictly to stderr.** When `-o` is provided, stdout receives zero bytes and the "Wrote ..." summary prints to stderr. As a result, redirection always produces clean CSV:

```bash
vprof export app.vlxsnap --view hotspots > hotspots.csv
```

The same holds on error: stdout remains empty, with no half-written tables. Every view is computed completely before writing, so mid-run failures never leave behind a truncated file that looks valid.

## CSV Columns

CSV output uses UTF-8 encoding, `\n` line endings, and RFC 4180 quoting (fields containing commas, quotes, or newlines are quoted, with interior quotes doubled). All durations are in nanoseconds and all sizes are in bytes, with units encoded in the column names. Percentages are numbers between `0` and `100` rounded to two decimal places without a `%` suffix.

**The column names below are stable.** CI baseline comparisons select values by column name, so renaming them would break historical baselines; they remain unchanged unless the snapshot format itself changes.

### biggest-objects

| Column | Description |
| --- | --- |
| `rank` | 1-based rank |
| `object_id` | Object identifier within the snapshot |
| `class_name` | Dotted class name, e.g. `java.util.ArrayList` |
| `shallow_size_bytes` | Shallow Size: bytes occupied by the object itself |
| `retained_size_bytes` | Retained Size: total bytes freed if this object were collected |
| `retained_percent` | Retained Size as a percentage of total reachable memory |
| `dominated_child_count` | Number of objects directly dominated in the Dominator Tree |
| `gc_root` | Whether the object itself is a GC root (`true` or `false`) |

This view lists **top-level dominators**—direct children of the super-root in the Dominator Tree. Because they are mutually disjoint, their Retained Sizes can be compared directly. Sorting the entire heap by Retained Size would fill the top N with parent-child chains along a single reference path instead of distinct major memory holders.

### class-histogram

| Column | Description |
| --- | --- |
| `rank` | Rank sorted by Shallow Size descending |
| `class_name` | Dotted class name |
| `instance_count` | Number of instances |
| `shallow_size_bytes` | Sum of Shallow Sizes across instances |
| `average_shallow_size_bytes` | Average Shallow Size per instance |
| `retained_size_sum_bytes` | Simple sum of per-instance Retained Sizes (an upper bound, since nested references are counted multiple times) |
| `shallow_percent` | Shallow Size as a percentage of total heap Shallow Size |

### hotspots

| Column | Description |
| --- | --- |
| `rank` | Rank sorted by self time descending |
| `method` | Method formatted as `ClassName.methodName()` |
| `self_time_ns` | Self time: credited only when sampled at the top of the stack |
| `total_time_ns` | Total time: credited whenever present anywhere on the sampled stack |
| `sample_count` | Number of samples in which this method appeared |
| `self_percent` | Self time as a percentage of total filtered sample weight |
| `total_percent` | Total time as a percentage of total filtered sample weight |

Both percentages use the total filtered sample weight as the denominator—not the sum of the exported rows—so truncating the list with `-n` never inflates the top entry toward 100%.

### call-tree

| Column | Description |
| --- | --- |
| `row` | 1-based row number in pre-order traversal |
| `parent_row` | Row number of the parent node (`0` for root nodes) |
| `depth` | Depth in the tree (`0` for roots) |
| `method` | Method formatted as `ClassName.methodName()` |
| `self_time_ns` | Self time of this node |
| `total_time_ns` | Total time of this subtree |
| `sample_count` | Number of samples landing in this subtree |
| `total_percent` | Total time as a percentage of the entire tree's total time |

Including `parent_row` lets downstream scripts reconstruct the tree without parsing indentation, which is fragile in CSV and breaks into dangling rows when truncated by `-n`.

### monitors

| Column | Description |
| --- | --- |
| `rank` | Rank sorted by total time descending |
| `monitor_class` | Dotted class name of the monitor object |
| `event_kind` | `blocked` (waiting to enter a synchronized block) or `waited` (waiting in `Object.wait`) |
| `event_count` | Number of contention events |
| `total_time_ns` | Cumulative contention time |
| `max_time_ns` | Longest single contention event |
| `average_time_ns` | Average duration per event (integer division) |
| `thread_count` | Number of distinct threads affected |
| `total_percent` | Percentage of total lock contention time |

`event_kind` always uses the fixed English tokens `blocked` and `waited`, independent of UI locale.

Contention is aggregated by the monitor object's class rather than by object instance: code that allocates a fresh lock object per iteration would otherwise scatter into thousands of one-off rows, hiding which lock type is actually causing contention.

### thread-dump

| Column | Description |
| --- | --- |
| `rank` | Rank sorted by thread count descending |
| `thread_count` | Number of threads in this stack group |
| `stack_top` | Top frame of the stack (empty for threads with no Java frames) |
| `threads` | Space-separated thread names in this group |
| `waiting_on` | Space-separated identity descriptors of locks blocking threads in this group |
| `holding` | Space-separated identity descriptors of locks held by threads in this group |

**Grouping uses the entire call stack, not just the top frame.** Many waiting threads share `Unsafe.park` at the top, so grouping by top frame alone would conflate unrelated stacks. For per-thread inspection, refer to the companion `jstack`-style text dump written alongside the snapshot when the agent captures a dump.

Each invocation exports one dump, selected via `--dump`.

**Thread dumps cover platform threads only** because JVMTI cannot retrieve stacks for virtual threads. The count of live virtual threads at capture time is recorded in the snapshot and shown in the UI.

### lock-graph

| Column | Description |
| --- | --- |
| `rank` | Rank sorted by cumulative time descending |
| `edge_kind` | `blocked`, `waited`, or `held` |
| `thread` | Thread on this edge |
| `monitor` | Monitor on this edge, formatted as `ClassName#identity` |
| `event_count` | Number of contention events merged into this edge |
| `total_time_ns` | Cumulative time |
| `max_time_ns` | Longest single event |

`held` edges are inferred from the owner field of `blocked` events: when thread A is blocked on a monitor held by thread B at that moment, a `held` edge is recorded for B on that monitor. Consequently, **uncontended locks do not appear in this table**—it records who blocked whom, not every lock ever acquired.

Multiple contention events between the same thread and monitor are merged into one row with summed `event_count`.

## Flame Graph SVG

The generated SVG is completely self-contained—styles and scripts are inlined, colors are computed and written directly into attributes at generation time, and fonts use generic family names only. Archived SVGs render identically months later on an offline machine.

Interactive controls in the SVG: hover over a frame to see its full name and timing at the bottom; click a frame to zoom into its span; click "Reset Zoom", click the background, or press `Esc` to return to the full graph.

Frame colors are hashed deterministically from the method name so the same method has the same color across snapshots, making before/after comparisons easy to scan visually.

`--min-width` omits frames narrower than the threshold (default `0.1`, i.e., 0.1%). Because filtering happens at generation time, omitted frames do not reappear when zooming in; lower the threshold to inspect finer branches at the cost of a larger SVG file.

## OTLP Export

`--view cpu-profile` exports the full CPU sampling profile as an OpenTelemetry **profiles signal**. OTLP is OpenTelemetry's standard data format consumed by backends such as Grafana and Pyroscope, and profiles is its newest signal dedicated to profiling data.

```bash
# Protobuf binary format (default)
vprof export app.vlxsnap --view cpu-profile -o cpu.otlp.pb

# OTLP/JSON encoding of the same data
vprof export app.vlxsnap --view cpu-profile --format otlp-json -o cpu.otlp.json
```

### Target Specification Versions

| Source | Version | Used Portions |
| --- | --- | --- |
| [opentelemetry-proto](https://github.com/open-telemetry/opentelemetry-proto) | v1.11.0 (released 2026-07-21) | `opentelemetry/proto/profiles/v1development/profiles.proto` |
| [opentelemetry-specification](https://github.com/open-telemetry/opentelemetry-specification) | v1.60.0 | `specification/profiles/data-format.md`, `mappings.md` |
| [semantic-conventions](https://github.com/open-telemetry/semantic-conventions) | v1.44.0 | `docs/general/profiles.md`, `docs/registry/attributes/thread.md` |

**This signal is not yet finalized.** Its package path is `v1development` and the specification status is Alpha, so field names and numbers may change. Exported files are suitable for feeding current consumers rather than long-term archival. This repository vendors the three `.proto` files verbatim under `tools/otlp-proto/`, with provenance and fetch timestamps documented in its README.

### File Contents

The output file contains a single raw `ProfilesData` message with no outer envelope, following the comment in `.proto`:

> ProfilesData represents the profiles data that can be stored in persistent storage.

Note that the main OTLP specification (`docs/specification.md` in `opentelemetry-proto`) defines gRPC and HTTP transports rather than on-disk files, and `specification/protocol/file-exporter.md` currently covers traces, metrics, and logs **without mentioning profiles**. Writing a bare `ProfilesData` message therefore follows the message comment above in the absence of a stricter file-exporter specification.

The profiles data model descends from pprof: values are stored in seven lookup tables and samples reference them by index. `vprof` populates them as follows:

| Table | Contents |
| --- | --- |
| `function_table` | Methods appearing on sampled stacks. `name` uses `com.example.Service.handle()` (matching `hotspots`); `system_name` uses the JVM internal name plus descriptor; `filename` is the source file name |
| `location_table` | Each distinct `(method, line)` pair, tagged with `profile.frame.type=jvm` |
| `stack_table` | Each distinct call stack, **top frame first** |
| `attribute_table` | The frame-type attribute above plus `thread.name` for each thread |
| `string_table` | All strings referenced by the tables above |
| `mapping_table`, `link_table` | Only the required zero-value entry at index 0 |

Samples are merged per `(stack, thread)` into a `Sample`: `values` holds the summed weight in nanoseconds, and `timestamps_unix_nano` preserves every individual sample timestamp without loss. Both `sample_type` and `period_type` are `(cpu, nanoseconds)`, and `period` uses the snapshot's recorded sampling interval.

### Dropped Fields

Several snapshot fields have no semantic equivalent in OTLP profiles. Rather than shoehorning them into unrelated fields, **they are dropped explicitly**, and every export prints per-category drop counts to stderr:

| Dropped Data | Reason |
| --- | --- |
| Bytecode index (`bci`) | `Location.address` represents a native instruction address expected to fall inside a `Mapping` load range, not an intra-method bytecode offset |
| Thread state (`Runnable` / `Blocked` / ...) | No corresponding field exists in OTLP; encoding it as a custom attribute would split identical stacks into separate `Sample` entries using a key unknown to consumers |
| Method `native`, synthetic, and inlined flags | No corresponding fields |
| Managed thread ID, OS TID, thread group, daemon, and virtual flags | Semantic conventions define `thread.id` as the managed `Thread.threadId()`, whereas the snapshot stores vlx's internal thread index and OS TID—neither matches, so only `thread.name` is exported |
| Native library mappings | Per `specification/profiles/mappings.md`, `Mapping` entries expect attributes such as build IDs; these samples contain Java method frames with neither load addresses nor build IDs, so no mappings are emitted |
| Heap, locks, allocations, GC, telemetries, traces, etc. | This view exports CPU samples only |

Timestamps have millisecond anchor precision: snapshot event timestamps are nanosecond offsets relative to recording start, converted to Unix epoch nanoseconds using the millisecond metadata key `recording.startMillis`. When that key is absent (for example, snapshots converted from JFR), the start epoch is estimated as snapshot creation time minus recording duration, and the command prints a notice to stderr.

### Exact Numerical Consistency

For the same snapshot, aggregating OTLP samples by top frame produces per-method self times that are **exact to the nanosecond** compared to `self_time_ns` from `vprof export --view hotspots`, and total times match identically as well (recursive frames on a stack are counted once in both). Both paths run over the exact same sample set and default filters. Automated verification asserts this exact match and validates with `protoc` against the official `.proto` definitions that exported files decode cleanly.

## CI Integration

A minimal regression script:

```bash
set -e
vprof export build/app.vlxsnap --view hotspots -n 50 -o hotspots.csv
vprof export build/app.vlxsnap --view biggest-objects -n 50 -o objects.csv
vprof export build/app.vlxsnap --view flame -o flame.svg
vprof export build/app.vlxsnap --view cpu-profile -o cpu.otlp.pb

# Missing view data is not a pipeline failure; skip gracefully
code=0
vprof export build/app.vlxsnap --view monitors -o monitors.csv || code=$?
case $code in
  0) ;;
  3) echo "No lock events recorded in this run" ;;
  *) exit $code ;;
esac
```

CSV row ordering is deterministic for a given snapshot: ties are broken consistently so repeated exports produce byte-identical output, meaning `diff` reflects real performance changes only. Collapsed stacks are also sorted by line and can be diffed directly.
