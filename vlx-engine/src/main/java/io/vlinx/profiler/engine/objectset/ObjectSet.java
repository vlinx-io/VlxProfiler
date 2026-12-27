package io.vlinx.profiler.engine.objectset;

import io.vlinx.profiler.engine.store.AccessHint;
import io.vlinx.profiler.engine.store.LongVector;
import io.vlinx.profiler.engine.store.WorkArrays;

import java.io.Closeable;
import java.util.function.IntConsumer;

/**
 * Bitmap-backed set of heap object IDs representing one step in a {@link HeapWalker} selection chain.
 *
 * <h2>Why a Bitmap</h2>
 *
 * <p>Every selection step must answer membership queries ({@link #contains(int)}), cardinality, and
 * ordered iteration. Storing object IDs in an {@code int[]} would require sorting and binary search
 * for membership tests, which becomes a bottleneck when scanning hundreds of millions of reference
 * edges in merged reference views. A bitmap turns membership checks into a single bit test at a
 * fixed cost of {@code objectCount / 8} bytes (~12 MB for 100M objects).
 *
 * <p>Backing storage is allocated through {@link WorkArrays} rather than raw {@code long[]} arrays
 * so large heaps automatically spill to paged disk files under a bounded page-cache budget.
 *
 * <h2>Usage Contract</h2>
 *
 * <p>Not thread-safe: underlying paged vectors maintain mutable page-cache state, so callers
 * ({@link HeapWalker}) must serialize access.
 *
 * <p>{@link #close()} releases the backing vector back to {@link WorkArrays} and should be called
 * promptly once an intermediate set is no longer needed.
 */
public final class ObjectSet implements Closeable, RetainedSize.Set {

    private final WorkArrays owner;
    private final LongVector words;
    /** Universe size (total object count in the heap); valid object IDs are in {@code [0, universe)}. */
    private final int universe;

    private long cardinality;
    private boolean closed;

    private ObjectSet(WorkArrays owner, LongVector words, int universe) {
        this.owner = owner;
        this.words = words;
        this.universe = universe;
    }

    /**
     * Allocates an empty object set over {@code [0, universe)}.
     *
     * @param name diagnostic and spill-file label
     */
    public static ObjectSet allocate(WorkArrays arrays, String name, int universe) {
        long wordCount = Math.max(1, (universe + 63L) >>> 6);
        // Use RANDOM access hint because bitmaps are heavily probed via contains() and are compact
        // enough to stay resident in the page cache.
        LongVector words = arrays.longs(name, wordCount, AccessHint.RANDOM);
        return new ObjectSet(arrays, words, universe);
    }

    /** Total number of objects in the heap universe (not the set size; see {@link #cardinality()}). */
    public int universe() {
        return universe;
    }

    /** Number of objects currently in this set. */
    public long cardinality() {
        return cardinality;
    }

    public boolean isEmpty() {
        return cardinality == 0;
    }

    /**
     * Adds {@code objectId} to this set.
     *
     * @return {@code true} if {@code objectId} was newly added, {@code false} if already present or out of bounds
     */
    public boolean add(int objectId) {
        if (objectId < 0 || objectId >= universe) {
            return false;
        }
        long index = objectId >>> 6;
        long bit = 1L << (objectId & 63);
        long value = words.get(index);
        if ((value & bit) != 0) {
            return false;
        }
        words.set(index, value | bit);
        cardinality++;
        return true;
    }

    public boolean contains(int objectId) {
        if (objectId < 0 || objectId >= universe) {
            return false;
        }
        return (words.get(objectId >>> 6) & (1L << (objectId & 63))) != 0;
    }

    /** Clears all bits while retaining the allocated vector for reuse. */
    public void clear() {
        words.fill(0L);
        cardinality = 0;
    }

    /**
     * Iterates over member object IDs in ascending order.
     *
     * <p>Skips zero 64-bit words in one check, making iteration over sparse selections orders of
     * magnitude faster than bit-by-bit probing.
     */
    public void forEach(IntConsumer visitor) {
        long wordCount = words.length();
        for (long w = 0; w < wordCount; w++) {
            long value = words.get(w);
            while (value != 0) {
                int bit = Long.numberOfTrailingZeros(value);
                visitor.accept((int) (w << 6) + bit);
                value &= value - 1;
            }
        }
    }

    /**
     * Returns the smallest member object ID {@code >= from}, or {@code -1} if none exists.
     *
     * <p>Used for cursor-based pagination without rescanning from bit 0 on every page.
     */
    public int nextSetBit(int from) {
        if (from >= universe) {
            return -1;
        }
        int start = Math.max(0, from);
        long w = start >>> 6;
        long wordCount = words.length();
        long value = words.get(w) & (-1L << (start & 63));
        while (true) {
            if (value != 0) {
                return (int) (w << 6) + Long.numberOfTrailingZeros(value);
            }
            if (++w >= wordCount) {
                return -1;
            }
            value = words.get(w);
        }
    }

    /** Unions all elements from {@code other} into this set. */
    public void addAll(ObjectSet other) {
        other.forEach(this::add);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        owner.release(words);
    }
}
