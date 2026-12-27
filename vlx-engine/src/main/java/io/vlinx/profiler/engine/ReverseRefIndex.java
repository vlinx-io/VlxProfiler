package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.store.AccessHint;
import io.vlinx.profiler.engine.store.IntVector;
import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.engine.store.WorkArrays;
import io.vlinx.profiler.snapshot.HeapGraph;

import java.io.Closeable;

/**
 * Reverse reference index (incoming references): maps any target object ID to all objects pointing
 * to it, supporting Incoming References and Path to GC Roots queries in the Heap Walker.
 *
 * <p>Stored in Compressed Sparse Row (CSR) format using an {@code offset} array and a contiguous
 * {@code preds} array so predecessors of object {@code i} occupy {@code preds[offset[i] .. offset[i+1])},
 * requiring exactly 4 bytes per edge with zero object-header overhead.
 *
 * <h2>Spillable {@link WorkArrays} Storage</h2>
 *
 * <p>On a 100M-object, 300M-edge heap, raw {@code int[]} CSR arrays would allocate 1.6 GB on the
 * JVM heap at once. Allocating {@code offset} and {@code preds} via {@link WorkArrays} lets large
 * snapshots spill transparently to paged disk files while keeping JVM heap usage bounded. Callers
 * using {@link #build(HeapGraph)} must {@link #close()} the index; callers supplying an external
 * {@link WorkArrays} retain ownership of closing it.
 *
 * <p>Total reference edges remain bounded by {@link Integer#MAX_VALUE} because CSR offsets are
 * stored as 32-bit integers.
 */
public final class ReverseRefIndex implements Closeable {

    private final IntVector offset;
    private final IntVector preds;
    private final int objectCount;
    /** Owned work arrays closed by {@link #close()}, or {@code null} when externally supplied. */
    private final WorkArrays owned;

    private ReverseRefIndex(IntVector offset, IntVector preds, int objectCount, WorkArrays owned) {
        this.offset = offset;
        this.preds = preds;
        this.objectCount = objectCount;
        this.owned = owned;
    }

    /**
     * Builds a reverse reference index owning its own {@link WorkArrays} (auto-spilling to disk
     * above the object-count threshold); callers must {@link #close()} the returned index.
     */
    public static ReverseRefIndex build(HeapGraph graph) {
        WorkArrays arrays = WorkArrays.open(graph.objectCount(), StorageMode.AUTO);
        try {
            return build(graph, arrays, arrays);
        } catch (RuntimeException e) {
            arrays.close();
            throw e;
        }
    }

    /** Builds a reverse reference index backed by caller-managed {@link WorkArrays}. */
    public static ReverseRefIndex build(HeapGraph graph, WorkArrays arrays) {
        return build(graph, arrays, null);
    }

    private static ReverseRefIndex build(HeapGraph graph, WorkArrays arrays, WorkArrays owned) {
        int n = graph.objectCount();
        long edgeCount = graph.refCount();
        if (edgeCount > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("Reference edge count (" + edgeCount
                    + ") exceeds 32-bit CSR offset limit");
        }

        // offset is written sequentially and read randomly; preds is sequential in both phases.
        IntVector offset = arrays.ints("reverse-offset", n + 2L, AccessHint.RANDOM);
        // Pass 1: count in-degrees into offset[to + 1], then prefix-sum in place.
        for (int from = 0; from < n; from++) {
            long start = graph.refStartOf(from);
            int count = graph.refCountOf(from);
            for (int k = 0; k < count; k++) {
                int to = graph.refTargetAt(start + k);
                if (to >= 0 && to < n) {
                    offset.increment(to + 1L);
                }
            }
        }
        for (int i = 0; i < n + 1; i++) {
            offset.set(i + 1L, offset.get(i + 1L) + offset.get(i));
        }

        IntVector preds = arrays.ints("reverse-preds", edgeCount, AccessHint.SEQUENTIAL);
        // Pass 2: populate preds using a mutable copy of offset as write cursors.
        IntVector cursor = arrays.ints("reverse-cursor", n + 1L, AccessHint.RANDOM);
        for (int i = 0; i <= n; i++) {
            cursor.set(i, offset.get(i));
        }
        for (int from = 0; from < n; from++) {
            long start = graph.refStartOf(from);
            int count = graph.refCountOf(from);
            for (int k = 0; k < count; k++) {
                int to = graph.refTargetAt(start + k);
                if (to >= 0 && to < n) {
                    long slot = cursor.get(to);
                    preds.set(slot, from);
                    cursor.set(to, (int) (slot + 1));
                }
            }
        }
        // Release temporary cursor vector immediately to free page-cache capacity.
        arrays.release(cursor);
        return new ReverseRefIndex(offset, preds, n, owned);
    }

    /** Total number of objects indexed. */
    public int objectCount() {
        return objectCount;
    }

    /** Number of incoming edges pointing to {@code objectId} (parallel fields count separately). */
    public int predecessorCount(int objectId) {
        return offset.get(objectId + 1L) - offset.get(objectId);
    }

    /** Start index (inclusive) in {@link #predecessorAt(long)} for zero-allocation iteration. */
    public long predecessorStart(int objectId) {
        return Integer.toUnsignedLong(offset.get(objectId));
    }

    public long predecessorEnd(int objectId) {
        return Integer.toUnsignedLong(offset.get(objectId + 1L));
    }

    /** Returns the predecessor object ID at CSR slot {@code index}. */
    public int predecessorAt(long index) {
        return preds.get(index);
    }

    /** Allocates and returns a copy of all predecessor IDs for {@code objectId} (for UI/tests, not hot loops). */
    public int[] predecessorsOf(int objectId) {
        long from = predecessorStart(objectId);
        long to = predecessorEnd(objectId);
        int[] result = new int[(int) (to - from)];
        for (int i = 0; i < result.length; i++) {
            result[i] = preds.get(from + i);
        }
        return result;
    }

    /** Releases owned spill files and page-cache buffers if this instance created its own {@link WorkArrays}. */
    @Override
    public void close() {
        if (owned != null) {
            owned.close();
        }
    }
}
