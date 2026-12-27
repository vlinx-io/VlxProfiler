package io.vlinx.profiler.engine.store;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;

/**
 * Chunked {@code int} vector stored on the JVM heap.
 *
 * <p>Splitting into 4 MB chunks removes Java's {@link Integer#MAX_VALUE} single-array element limit
 * and avoids multi-hundred-megabyte contiguous heap allocations that can fail under fragmentation.
 */
public final class HeapIntVector implements IntVector {

    /** 2^20 ints (4 MB) per chunk. */
    private static final int CHUNK_SHIFT = 20;
    private static final int CHUNK_SIZE = 1 << CHUNK_SHIFT;
    private static final int CHUNK_MASK = CHUNK_SIZE - 1;

    /** VarHandle for atomic fetch-and-add during parallel graph-indexing phases. */
    private static final VarHandle ELEMENT = MethodHandles.arrayElementVarHandle(int[].class);

    private final long length;
    private int[][] chunks;

    public HeapIntVector(long length) {
        if (length < 0) {
            throw new IllegalArgumentException("Negative length: " + length);
        }
        this.length = length;
        int chunkCount = (int) ((length + CHUNK_SIZE - 1) >>> CHUNK_SHIFT);
        this.chunks = new int[chunkCount][];
        for (int i = 0; i < chunkCount; i++) {
            long first = (long) i << CHUNK_SHIFT;
            chunks[i] = new int[(int) Math.min(CHUNK_SIZE, length - first)];
        }
    }

    @Override
    public long length() {
        return length;
    }

    @Override
    public int get(long index) {
        return chunks[(int) (index >>> CHUNK_SHIFT)][(int) (index & CHUNK_MASK)];
    }

    @Override
    public void set(long index, int value) {
        chunks[(int) (index >>> CHUNK_SHIFT)][(int) (index & CHUNK_MASK)] = value;
    }

    @Override
    public void increment(long index) {
        chunks[(int) (index >>> CHUNK_SHIFT)][(int) (index & CHUNK_MASK)]++;
    }

    @Override
    public int getAndIncrementAtomic(long index) {
        int[] chunk = chunks[(int) (index >>> CHUNK_SHIFT)];
        return (int) ELEMENT.getAndAdd(chunk, (int) (index & CHUNK_MASK), 1);
    }

    @Override
    public void fill(int value) {
        for (int[] chunk : chunks) {
            Arrays.fill(chunk, value);
        }
    }

    @Override
    public void close() {
        chunks = new int[0][];
    }
}
