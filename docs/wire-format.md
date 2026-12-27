# Binary Wire Format for Call Tree and Flame Graph (VLXW v1)

- Created: 2026-09-02 22:05
- Updated: 2026-12-27 17:13

This document defines the binary data transfer contract between `vlx-server` (writer) and `vlx-web` (reader). Both sides maintain independent implementations: the server in `vlx-protocol/src/main/java/io/vlinx/profiler/protocol/WireFormat.java` and `WireWriter.java`, and the frontend in `vlx-web/src/api/wire.ts`. Update this document first before modifying either implementation.

## 0. Problem Statement

Call Tree and Flame Graph payloads are by far the two largest HTTP API responses; all other endpoints are orders of magnitude smaller. In JSON, every node repeats its full method name, signature, and class name verbatim—on a tree with over 100,000 nodes, the same method name is serialized hundreds of times. The binary wire format eliminates this overhead in two ways: deduplicating all strings into a single string table referenced by index, and encoding integers with variable-length coding so small values take a single byte.

Benchmark measurements (168,000-node Call Tree; benchmark harness in `tools/WireFormatCheck.java`):

| Payload | JSON | Binary | Binary Ratio |
|---|---|---|---|
| Call Tree, uncompressed | 43,475,997 bytes | 2,261,198 bytes | 5.2% |
| Call Tree, after gzip | 2,245,531 bytes | 725,818 bytes | 32.3% |
| Flame Graph, uncompressed | 23,936,289 bytes | 2,661,760 bytes | 11.1% |
| Flame Graph, after gzip | 1,853,051 bytes | 1,290,970 bytes | 69.7% |

**JSON support is not removed and remains the default.** JSON serves as the control plane and human-readable debugging format; clients that do not opt into binary receive the exact same JSON responses as before.

## 1. Requesting Binary Format

Only six endpoints support binary format—the Call Tree and Flame Graph endpoints (see [docs/http-api.md](http-api.md), Section 2):

```
/api/sessions/{id}/cpu/tree          /api/sessions/{id}/cpu/flame
/api/sessions/{id}/instrument/tree   /api/sessions/{id}/instrument/flame
/api/sessions/{id}/alloc/tree        /api/sessions/{id}/alloc/flame
```

Clients can request binary format in either of two ways:

- Query parameter `format=binary` (`wire` is an accepted synonym), or `format=json` to explicitly request JSON;
- Request header `Accept: application/vnd.vlinx.vlxwire`.

When both are provided, **the query parameter takes precedence**. URL parameters win so that sharing a URL guarantees the recipient sees the exact same response (HTTP request headers cannot be shared via a link).

An unrecognized `format` value returns HTTP `400` immediately rather than silently falling back to JSON. If a typo like `format=binry` quietly returned JSON, debugging would falsely look like the binary path was broken.

Response headers:

```
Content-Type: application/vnd.vlinx.vlxwire
X-Vlx-Wire-Version: 1.0
```

The version is also embedded in the binary header; echoing it in an HTTP header makes packet captures and `curl -i` inspection immediate without counting bytes.

## 2. Byte Order: Little-Endian

All fixed-width fields use **little-endian** byte order. Both ends of the wire run on little-endian architectures—the server JVM on x86-64 or ARM64, and the browser on the same CPUs. Writing little-endian in Java and reading via `DataView` with `littleEndian = true` in JavaScript avoids byte swapping on both sides; if a section is later mapped zero-copy into a `Uint32Array`, little-endian is also the only order matching TypedArray native endianness. Big-endian ("network byte order") would only force redundant byte swaps at both ends.

Variable-length integers are endian-independent, emitting 7-bit groups from least significant to most significant.

## 3. Layout

```
+----------------------------------+  0
| Header (16 bytes)                |
+----------------------------------+  16
| Section Directory (12 bytes ea.) |  sectionCount entries
+----------------------------------+  16 + 12 * sectionCount
| Section Payloads (contiguous)    |  Same order as directory
+----------------------------------+  EOF
```

### 3.1 Header (16 bytes, fixed)

| Offset | Length | Field | Description |
|---|---|---|---|
| 0 | 4 | magic | `56 4C 58 57`, i.e. `VLXW` |
| 4 | 1 | versionMajor | Currently `1` |
| 5 | 1 | versionMinor | Currently `0` |
| 6 | 2 | payloadType | `1` = Call Tree, `2` = Flame Graph |
| 8 | 4 | sectionCount | Number of entries in the section directory |
| 12 | 4 | reserved | Set to `0` |

### 3.2 Section Directory (12 bytes per entry)

| Offset | Length | Field |
|---|---|---|
| 0 | 4 | Section ID |
| 4 | 4 | Encoding |
| 8 | 4 | Payload byte length |

Section payloads appear immediately after the directory in the exact same order, with no alignment padding. Readers compute each section's starting offset by accumulating byte lengths as they scan the directory.

## 4. Encodings

| ID | Name | Content |
|---|---|---|
| 0 | `RAW` | Raw bytes (unused currently; reserved for future extensions) |
| 1 | `U64` | Single 64-bit unsigned integer, 8 bytes little-endian |
| 2 | `BOOL` | 1 byte: `0` = false, `1` = true |
| 3 | `STRINGS` | String table: `varint count`, followed by `varint byteLength + UTF-8 bytes` per entry |
| 4 | `UVARINT` | Unsigned `varint` array: `varint count`, followed by `count` unsigned `varint` elements |
| 5 | `ZVARINT` | Signed `varint` array: zigzag-encoded (`(n << 1) ^ (n >> 63)`) then `varint`, with `varint count` prefix |

`varint` follows Protocol Buffers encoding: the low 7 bits of each byte carry data, and the most significant bit is `1` if more bytes follow.

## 5. Section IDs

Section IDs are globally unique rather than scoped per `payloadType`. A reader can identify any section solely from its ID without first dispatching on `payloadType`.

| ID | Encoding | Present In | Meaning |
|---|---|---|---|
| 1 | `U64` | Both | Total weight, corresponding to JSON `totalWeight` |
| 2 | `BOOL` | Call Tree | `filtered` (whether Method Filters are active) |
| 3 | `BOOL` | Call Tree | `viewFiltered` (whether view-level filtering is active) |
| 4 | `U64` | Flame Graph | `maxDepth` |
| 10 | `STRINGS` | Both | String table; all method names, signatures, and class names reference indices here |
| 11 | `UVARINT` | Call Tree | String table index of each node's `name` |
| 12 | `UVARINT` | Call Tree | String table index of each node's `sig` |
| 13 | `UVARINT` | Call Tree | String table index of each node's `cls` |
| 14 | `ZVARINT` | Call Tree | `parent` index in the node array; `-1` for roots |
| 15 | `UVARINT` | Call Tree | `total` |
| 16 | `UVARINT` | Call Tree | `self` |
| 17 | `UVARINT` | Call Tree | `count` |
| 20 | `UVARINT` | Flame Graph | `depth` |
| 21 | `UVARINT` | Flame Graph | `start` |
| 22 | `UVARINT` | Flame Graph | `width` |
| 23 | `UVARINT` | Flame Graph | String table index of `name` |
| 24 | `ZVARINT` | Flame Graph | `nodeId`; `-1` for the synthetic root rectangle |

All columnar arrays within a given payload **must have identical length** (the node count or rectangle count). Readers must validate this invariant: if one column is short by even one element, every subsequent row misaligns while still rendering what looks like a plausible tree in the UI.

### 5.1 Why JSON `id` Has No Column

In JSON Call Tree responses, each node carries an `id` that is strictly its zero-based index in the `nodes` array (flattened by `CpuApi.walkNodes` on the server). Transmitting it would merely repeat `0, 1, 2, ...`; readers reconstruct `id` from the array index directly. This invariant is verified by unit tests rather than assumed.

### 5.2 First Rectangle of the Flame Graph

The first rectangle in a Flame Graph payload is always the server-synthesized root: `depth = 0`, `start = 0`, `width = totalWeight`, `name = "All"`, and `nodeId = -1`. The frontend uses it as the reset-to-root zoom target. The JSON endpoint produces the exact same synthetic root, so rectangle sequences are identical across both formats.

## 6. Versioning and Forward/Backward Compatibility

**A `versionMajor` change signifies an incompatible layout.** Readers must immediately fail with a version mismatch error rather than attempting to decode—best-effort decoding would produce corrupted data that still renders silently in the UI.

**A `versionMinor` change means only new sections were added.** Readers extract the section IDs they recognize and skip unrecognized sections using the byte length in the section directory. Adding a new field therefore only requires assigning a new section ID, while older clients continue to read a complete, valid set of existing fields. Both sides guard this with tests: on the server, `WireFormatApiTest` injects an unknown section with ID `9999` and verifies that all known sections decode identically.

Conversely, readers must verify that every required section is present and fail explicitly when one is missing rather than substituting an empty array—otherwise a server bug that omits a section would appear to the user as an empty Call Tree.

## 7. Numeric Range

Weights are measured in nanoseconds or bytes. JavaScript numbers are IEEE 754 double-precision floats, exact up to `2^53`. A one-hour recording is `3.6e12` nanoseconds—three orders of magnitude below `2^53`. Values exceeding `2^53` lose precision, but JSON has the exact same limitation (`JSON.parse` also produces IEEE 754 doubles), so the binary wire format introduces no new range constraint.

## 8. Known Opportunities for Further Size Reduction

The Flame Graph `start` column is the largest single column: its values are on the scale of total weight (tens or hundreds of billions of nanoseconds), taking ~6 `varint` bytes per value. On the 168,000-rectangle benchmark above, `start` accounts for 999,295 bytes—37.5% of the entire 2,661,760-byte binary payload.

Because the engine emits rectangles in level order (`FlameGraphBuilder` performs a breadth-first pass first), `start` is monotonically non-decreasing within every depth level—verified across all 17 levels and 168,000 rectangles with zero inversions. Delta-encoding `start` relative to the previous rectangle on the same level with zigzag coding would shrink that column to ~673,144 bytes, saving 326,151 bytes (12.3% overall).

This optimization is intentionally deferred because it requires a new encoding type and current payload sizes are already compact enough. If implemented later, it would introduce a new encoding ID; because older clients reject unrecognized encoding IDs per Section 6, it would require a `versionMajor` bump rather than a minor version bump.
