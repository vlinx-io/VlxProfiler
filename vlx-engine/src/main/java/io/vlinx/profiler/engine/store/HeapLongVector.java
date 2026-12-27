package io.vlinx.profiler.engine.store;

import java.util.Arrays;

/** Chunked {@code long} vector stored on the JVM heap; see {@link HeapIntVector} for chunking rationale. */
public final class HeapLongVector implements LongVector {

    /** 2^19 longs (4 MB) per chunk. */
    private static final int CHUNK_SHIFT = 19;
    private static final int CHUNK_SIZE = 1 << CHUNK_SHIFT;
    private static final int CHUNK_MASK = CHUNK_SIZE - 1;

    private final long length;
    private long[][] chunks;

    public HeapLongVector(long length) {
        if (length < 0) {
            throw new IllegalArgumentException("Negative length: " + length);
        }
        this.length = length;
        int chunkCount = (int) ((length + CHUNK_SIZE - 1) >>> CHUNK_SHIFT);
        this.chunks = new long[chunkCount][];
        for (int i = 0; i < chunkCount; i++) {
            long first = (long) i << CHUNK_SHIFT;
            chunks[i] = new long[(int) Math.min(CHUNK_SIZE, length - first)];
        }
    }

    @Override
    public long length() {
        return length;
    }

    @Override
    public long get(long index) {
        return chunks[(int) (index >>> CHUNK_SHIFT)][(int) (index & CHUNK_MASK)];
    }

    @Override
    public void set(long index, long value) {
        chunks[(int) (index >>> CHUNK_SHIFT)][(int) (index & CHUNK_MASK)] = value;
    }

    @Override
    public void add(long index, long delta) {
        chunks[(int) (index >>> CHUNK_SHIFT)][(int) (index & CHUNK_MASK)] += delta;
    }

    @Override
    public void fill(long value) {
        for (long[] chunk : chunks) {
            Arrays.fill(chunk, value);
        }
    }

    @Override
    public void close() {
        chunks = new long[0][];
    }
}
