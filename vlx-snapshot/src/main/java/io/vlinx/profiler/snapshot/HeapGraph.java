package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;

import java.io.Closeable;
import java.io.IOException;

/**
 * Memory-mapped heap object graph for the Heap Walker.
 *
 * <p>The object and outgoing-reference sections store uncompressed fixed-width records so they
 * can be memory-mapped for random indexed access. Opening a 40 GB heap snapshot consumes
 * negligible JVM heap; the operating system faults in pages on demand.
 *
 * <p>Object IDs are contiguous integers starting at 0 and serve directly as array indices,
 * eliminating hash-table lookup overhead on multi-tens-of-millions-object heaps.
 *
 * <p>Outgoing edges are grouped contiguously by source object, so iterating over an object's
 * outgoing references is a sequential memory scan (see {@link #forEachOutRef(int, RefVisitor)}).
 */
public final class HeapGraph implements Closeable {

    // Field offsets within a 24-byte object record
    private static final int OBJ_CLASS_ID = 0;
    private static final int OBJ_SHALLOW_SIZE = 4;
    private static final int OBJ_REF_START = 8;
    private static final int OBJ_REF_COUNT = 16;
    private static final int OBJ_FLAGS = 20;

    // Field offsets within an 8-byte reference edge record
    private static final int REF_TARGET = 0;
    private static final int REF_KIND_AND_NAME = 4;

    /** Bit 0: this object is a GC root. */
    public static final int FLAG_GC_ROOT = 1;
    /**
     * Bit 1: this object already existed when the heap mark baseline was taken.
     *
     * <p>Objects lacking this bit were allocated after the mark, provided {@link #markPresent()}
     * is true. When no heap mark was taken, no object carries this bit and it must not be used
     * to infer newly allocated objects.
     */
    public static final int FLAG_OLD = 1 << 1;
    /** Bit 2: {@code java.lang.Class} object itself. */
    public static final int FLAG_CLASS = 1 << 2;

    /** Callback for traversing outgoing reference edges without boxing or collection allocation. */
    @FunctionalInterface
    public interface RefVisitor {
        /**
         * @param fromObjectId source object ID
         * @param toObjectId   target object ID
         * @param refKind      reference kind, see {@code VlxFormat.REF_*}
         * @param nameStrIdx   field name index in the string pool (0 for array elements)
         */
        void visit(int fromObjectId, int toObjectId, int refKind, int nameStrIdx);
    }

    private final MappedRecordArray objects;
    private final MappedRecordArray refs;
    private final StringPool strings;
    private final ClassTable classes;
    private final HeapRoots roots;
    private final boolean markPresent;
    private final boolean refFieldNames;

    public HeapGraph(MappedRecordArray objects, MappedRecordArray refs,
                     StringPool strings, ClassTable classes, HeapRoots roots) {
        this(objects, refs, strings, classes, roots, false, true);
    }

    public HeapGraph(MappedRecordArray objects, MappedRecordArray refs,
                     StringPool strings, ClassTable classes, HeapRoots roots,
                     boolean markPresent) {
        this(objects, refs, strings, classes, roots, markPresent, true);
    }

    /**
     * @param markPresent   whether a heap mark baseline was recorded before capturing this heap;
     *                      when false, {@link #FLAG_OLD} is 0 on every object and cannot distinguish new objects
     * @param refFieldNames whether reference edges store actual string-pool field name indices;
     *                      when false, {@link #refNameAt(long)} returns empty string
     *                      (see {@link SnapshotMeta#heapRefFieldNames()})
     */
    public HeapGraph(MappedRecordArray objects, MappedRecordArray refs,
                     StringPool strings, ClassTable classes, HeapRoots roots,
                     boolean markPresent, boolean refFieldNames) {
        this.objects = objects;
        this.refs = refs;
        this.strings = strings;
        this.classes = classes;
        this.roots = roots;
        this.markPresent = markPresent;
        this.refFieldNames = refFieldNames;
    }

    /**
     * Returns whether a heap mark baseline was taken prior to capturing this heap.
     *
     * <p>When false, {@link #isNewSinceMark(int)} always returns false rather than reporting
     * the entire unmarked heap as newly allocated.
     */
    public boolean markPresent() {
        return markPresent;
    }

    /** Total number of objects in the heap; valid object IDs are {@code [0, objectCount)}. */
    public int objectCount() {
        long n = objects.recordCount();
        if (n > Integer.MAX_VALUE) {
            throw new SnapshotFormatException(
                    "Object count exceeds 32-bit int limit; 64-bit IDs require format v2");
        }
        return (int) n;
    }

    /** Total number of outgoing reference edges. */
    public long refCount() {
        return refs.recordCount();
    }

    public int classIdOf(int objectId) {
        return objects.getInt(objectId, OBJ_CLASS_ID);
    }

    /** Shallow size of the object in bytes, excluding referenced objects. */
    public long shallowSizeOf(int objectId) {
        return objects.getInt(objectId, OBJ_SHALLOW_SIZE) & 0xFFFFFFFFL;
    }

    /** Starting index of this object's outgoing edges in the references section. */
    public long refStartOf(int objectId) {
        return objects.getLong(objectId, OBJ_REF_START);
    }

    /** Number of outgoing reference edges from this object. */
    public int refCountOf(int objectId) {
        return objects.getInt(objectId, OBJ_REF_COUNT);
    }

    public int flagsOf(int objectId) {
        return objects.getInt(objectId, OBJ_FLAGS);
    }

    public boolean isGcRoot(int objectId) {
        return (flagsOf(objectId) & FLAG_GC_ROOT) != 0;
    }

    /** Returns true if this object was allocated after the heap mark (always false if unmarked). */
    public boolean isNewSinceMark(int objectId) {
        return markPresent && (flagsOf(objectId) & FLAG_OLD) == 0;
    }

    /** Visits all outgoing reference edges from {@code objectId}. */
    public void forEachOutRef(int objectId, RefVisitor visitor) {
        long start = refStartOf(objectId);
        int count = refCountOf(objectId);
        for (int i = 0; i < count; i++) {
            long edge = start + i;
            int target = refs.getInt(edge, REF_TARGET);
            int packed = refs.getInt(edge, REF_KIND_AND_NAME);
            // Bits [0..4] store reference kind; bits [5..7] store reference strength and must be masked out.
            visitor.visit(objectId, target, packed & VlxFormat.REF_KIND_MASK, packed >>> 8);
        }
    }

    /** Reads the target object ID of an edge directly by index (faster than callbacks on hot loops). */
    public int refTargetAt(long edgeIndex) {
        return refs.getInt(edgeIndex, REF_TARGET);
    }

    public int refKindAt(long edgeIndex) {
        return refs.getInt(edgeIndex, REF_KIND_AND_NAME) & VlxFormat.REF_KIND_MASK;
    }

    /**
     * Reference strength of this edge, see {@code VlxFormat.REF_STRENGTH_*}.
     *
     * <p>Dominator Tree and Retained Size calculations distinguish soft/weak references so
     * softly reachable caches that the JVM will reclaim under memory pressure are not reported
     * as retained memory leaks.
     *
     * <p>Legacy snapshots have 0 in these bits, which maps to strong references without extra version checks.
     */
    public int refStrengthAt(long edgeIndex) {
        return (refs.getInt(edgeIndex, REF_KIND_AND_NAME) >>> VlxFormat.REF_STRENGTH_SHIFT) & 0x7;
    }

    public int refNameIndexAt(long edgeIndex) {
        return refs.getInt(edgeIndex, REF_KIND_AND_NAME) >>> 8;
    }

    /**
     * Returns whether reference edges in this snapshot carry actual string-pool field names.
     *
     * <p>When false, the upper 24 bits contain raw JVMTI field ordinals rather than string pool
     * indices; see {@link SnapshotMeta#heapRefFieldNames()}.
     */
    public boolean refFieldNamesPresent() {
        return refFieldNames;
    }

    /**
     * Field name on this reference edge, or empty string for array elements or when field names
     * were not recorded in this snapshot.
     */
    public String refNameAt(long edgeIndex) {
        return refFieldNames ? strings.get(refNameIndexAt(edgeIndex)) : "";
    }

    /**
     * Finds the edge index from {@code from} to {@code to}, or -1 if no direct edge exists.
     *
     * <p>Performs a linear scan over {@code from}'s outgoing edges; intended for rendering
     * reference paths rather than bulk traversal.
     */
    public long findEdge(int from, int to) {
        long start = refStartOf(from);
        int count = refCountOf(from);
        for (int i = 0; i < count; i++) {
            if (refs.getInt(start + i, REF_TARGET) == to) {
                return start + i;
            }
        }
        return -1;
    }

    public HeapRoots roots() {
        return roots;
    }

    public ClassTable classes() {
        return classes;
    }

    public StringPool strings() {
        return strings;
    }

    /** Display label for an object, formatted as {@code java.lang.String @123}. */
    public String describe(int objectId) {
        int classId = classIdOf(objectId);
        String name = classId >= 0 && classId < classes.size()
                ? classes.displayName(classId) : "UnknownClass#" + classId;
        return name + " @" + objectId;
    }

    /** Sum of shallow sizes across all objects in the heap (performs a full scan of the object table). */
    public long totalShallowSize() {
        long total = 0;
        int n = objectCount();
        for (int i = 0; i < n; i++) {
            total += shallowSizeOf(i);
        }
        return total;
    }

    @Override
    public void close() throws IOException {
        objects.close();
        refs.close();
    }
}
