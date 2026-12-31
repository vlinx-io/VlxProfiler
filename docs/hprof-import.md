# Importing JDK HPROF Heap Dumps

Created: 2026-08-25 18:05

Updated: 2026-12-31 15:52

vlx can directly analyze HPROF heap dumps exported by `jmap` and `jcmd` by converting them into vlx's native snapshot format first:

```
vprof convert heap.hprof
vprof heap heap.vlxsnap
```

The output is a standard `.vlxsnap` file containing only the heap sections. Dominator Tree, Class Histogram, Paths to GC Roots, Heap Walker, snapshot comparison—every feature that does not require CPU sampling works out of the box on the converted file.

## Why Convert to `.vlxsnap` First

The alternative would be building an in-memory graph directly from HPROF; vlx intentionally does not do this.

`.vlxsnap` is laid out for random access: object IDs are contiguous record indices, records are fixed-width, and the object/edge sections are uncompressed, so once the engine `mmap`s the file it jumps straight to any object by offset arithmetic. HPROF is the exact opposite—it is a sequential stream whose object IDs are sparse 64-bit addresses; locating an object requires either a linear scan or building an auxiliary hash table.

Converting to `.vlxsnap` lets the entire analysis engine run unchanged, and the converted file can be reopened repeatedly without re-parsing HPROF each time.

## Command

```
vprof convert <hprof-file> [options]

  -o <path>              Output file path (defaults to the same directory and stem with .vlxsnap)
  --oop-size <4|8>       In-heap object reference size in bytes (auto-detected by default)
  --no-class-refs        Omit the synthetic edge from each object to its defining class
```

Setting the `VLX_DEBUG` environment variable prints individual dropped reference edges (up to 20).

## Conversion Process

Conversion requires two passes. The first pass assigns a dense index to every object and reads each class's field layout; the second pass writes reference edges—emitting an edge requires knowing the target address's dense index, which may appear later in the HPROF stream.

**Address-to-index mapping** is the core of conversion. HPROF object IDs are sparse 64-bit addresses, whereas vlx requires contiguous 0-based indices. This map is stored as two flat open-addressing primitive arrays (`LongIntMap`) rather than `HashMap<Long, Integer>`—the latter would require two boxed objects plus a map entry per object, consuming hundreds of megabytes on 10 million objects.

Record mapping:

| HPROF | vlx |
|---|---|
| `CLASS_DUMP` | One entry in the class table, plus one object entry in the object table (the class object) |
| `INSTANCE_DUMP` | One entry in the object table; one field edge with field name per non-null reference field |
| `OBJECT_ARRAY_DUMP` | One entry in the object table; one array-element edge (unnamed) per non-null element |
| `PRIMITIVE_ARRAY_DUMP` | One entry in the object table, no outgoing edges |
| `ROOT_*` records | One entry in the GC root section, plus the GC root flag on the target object |
| `START_THREAD` | One entry in the thread table, linking stack frames to threads |

Outgoing edges emitted for each class object include its superclass, class loader, signers, protection domain, every reference-typed static field, and reference entries in the constant pool.

## Reference Strength

The top 3 bits of the edge-kind byte encode reference strength (see Section 3.13 of `docs/snapshot-format.md`). Strength is determined from the source object's class hierarchy: walking superclasses, `java.lang.ref.SoftReference` yields soft, `WeakReference` yields weak, `PhantomReference` yields phantom, and `FinalReference` (`Finalizer` is a subclass) yields finalizer. Only the `referent` field carries non-strong strength; all other fields (`queue`, `next`, `discovered`) remain strong references.

**Only the `referent` field declared by `java.lang.ref.Reference` itself is matched.** Matching purely by field name would misclassify any user class that happened to declare a field named `referent`.

Why this matters: a large cache held exclusively via soft references would otherwise be counted toward an object's Retained Size and look like a memory leak, even though the JVM reclaims it automatically under memory pressure.

## How Shallow Sizes Are Computed

**HPROF does not record actual object sizes.** Despite its name, `instanceSize` in `CLASS_DUMP` is the sum of fields across the inheritance chain assuming 8-byte references, excluding both object header and alignment padding—for `java.lang.String`, HPROF reports `14`, whereas the object occupies `24` bytes on the heap.

vlx therefore computes Shallow Size directly:

- Regular objects: object header + sum of fields + padding to an 8-byte boundary.
- Arrays: array header + element count × element size + alignment padding.
- Class objects: an estimated header plus total bytes of static fields. HPROF does not provide this value, so it must be estimated; class objects typically represent well under 0.1% of the heap and do not affect rankings.

The object header is 12 or 16 bytes depending on compressed OOPs, and the array header is 16 or 24 bytes accordingly.

**HPROF does not record the in-heap pointer size.** IDs inside the dump are always 8 bytes as a file-format convention, and `instanceSize` is always computed assuming 8-byte references, so neither reveals whether compressed OOPs were active. On HotSpot, heaps up to 32 GB enable compressed OOPs by default, making each in-heap reference 4 bytes.

vlx guesses based on the dump file size: dumps larger than 32 GB must have compressed OOPs disabled (8-byte references); smaller dumps default to 4-byte compressed references. If the guess is wrong, object arrays and reference fields will be off by a factor of two—pass `--oop-size` to override.

Verified against live heaps: for a JVM reporting 240 MB of heap usage, the converted snapshot's summed Shallow Size was 239.9 MB.

## Differences from Agent-Captured Snapshots

Capturing a snapshot via the vlx agent and exporting an HPROF dump via `jcmd` from the same process at the same moment yields consistent analysis conclusions (the top retainers are the same objects, with sizes differing only by activity between the two captures). Several differences stem from the HPROF format itself rather than bugs:

- **HPROF contains no CPU samples, allocation samples, monitor events, or telemetries.** Converted snapshots contain heap data only, so commands like `vprof hotspots` and `vprof flame` have no data to display.
- **Class counts differ.** JVMTI sees significantly more `java.lang.Class` instances than HPROF `CLASS_DUMP` records (e.g., 1,511 vs. 666 in testing); the extra entries are hidden classes (such as lambdas) and array classes.
- **Class objects are labeled differently.** Under JVMTI, a class object's class is `java.lang.Class`; during HPROF conversion, vlx preserves the class's own name so `vprof heap` displays `DemoApp` directly instead of `java.lang.Class`, which is more informative when hunting leaks.
- **Edge counts differ.** JVMTI reports edges such as implemented interfaces and constant-pool references that have no HPROF record equivalent.
- **A small number of HPROF edges point to objects missing from the dump.** This is standard JDK behavior: unmaterialized objects in the CDS archived heap are skipped by the JDK heap dumper even though other objects still reference them. In one 9 MB dump, 836 such edges originated from a single array. vlx drops dangling edges during conversion and reports the count on the command line.

## Known Limitations

- Android's HPROF dialect (which adds custom record types) is not supported.
- Stack traces are not converted. `STACK_TRACE` records in standard JDK heap dumps are typically empty, so GC roots carry no stack traces, and the method table and call tree remain empty.
- Maximum object count remains 2^32 - 1, matching `.vlxsnap` format v1.
