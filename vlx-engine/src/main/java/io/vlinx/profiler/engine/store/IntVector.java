package io.vlinx.profiler.engine.store;

import java.io.Closeable;

/**
 * Mutable 64-bit-indexed vector of 32-bit integers backed either by JVM heap chunks or paged disk files.
 *
 * <p>Abstracting storage behind an interface lets graph algorithms (such as dominator tree
 * construction and reverse reference indexing) run identically on small heaps in memory and on
 * multi-hundred-million-object heaps spilled to disk, producing bit-identical results.
 *
 * <p>Implementations are not thread-safe for general access: paged implementations maintain mutable
 * page-cache and last-accessed-page state.
 */
public interface IntVector extends Closeable {

    /** Number of elements in this vector. */
    long length();

    int get(long index);

    void set(long index, int value);

    /** Fills all elements with {@code value} (paged implementations write full pages directly). */
    void fill(int value);

    /** Increments the element at {@code index} in place, avoiding a duplicate page lookup on paged vectors. */
    default void increment(long index) {
        set(index, get(index) + 1);
    }

    /**
     * Atomically increments the element at {@code index} and returns its previous value.
     *
     * <p>Used only during parallel graph-indexing phases (in-degree counting and predecessor array
     * scatter), which execute exclusively in {@link StorageMode#HEAP}. Paged implementations run
     * single-threaded because they share a non-thread-safe {@link PageCache}, so the non-atomic
     * default implementation suffices there.
     */
    default int getAndIncrementAtomic(long index) {
        int old = get(index);
        set(index, old + 1);
        return old;
    }

    /**
     * Updates the access-pattern hint when an algorithm transitions phases (for example, sequential
     * write during construction followed by random reads during queries). Ignored by in-heap vectors.
     */
    default void hint(AccessHint hint) {
    }

    /** Releases backing resources (closing and deleting temporary spill files or dropping heap chunks). */
    @Override
    void close();
}
