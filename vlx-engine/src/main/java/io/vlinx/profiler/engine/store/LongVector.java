package io.vlinx.profiler.engine.store;

import java.io.Closeable;

/**
 * Mutable 64-bit-indexed vector of 64-bit integers with the same storage semantics as {@link IntVector}.
 *
 * <p>Used for retained sizes (which routinely exceed 4 GB) and 64-bit bitmap words.
 */
public interface LongVector extends Closeable {

    long length();

    long get(long index);

    void set(long index, long value);

    void fill(long value);

    /** Adds {@code delta} in place at {@code index}, heavily used during retained-size accumulation passes. */
    default void add(long index, long delta) {
        set(index, get(index) + delta);
    }

    /** See {@link IntVector#hint(AccessHint)}. */
    default void hint(AccessHint hint) {
    }

    @Override
    void close();
}
