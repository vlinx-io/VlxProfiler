package io.vlinx.profiler.snapshot;

import java.util.Arrays;

/** Growable primitive {@code long} array (see {@link IntArray}), used for timestamps and byte counts. */
public final class LongArray {

    private long[] data;
    private int size;

    public LongArray() {
        this(64);
    }

    public LongArray(int initialCapacity) {
        this.data = new long[Math.max(4, initialCapacity)];
    }

    public void add(long value) {
        if (size == data.length) {
            data = Arrays.copyOf(data, data.length + (data.length >> 1) + 8);
        }
        data[size++] = value;
    }

    public long get(int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException("Index " + index + " out of bounds for range [0, " + size + ")");
        }
        return data[index];
    }

    public int size() {
        return size;
    }

    public long[] rawArray() {
        return data;
    }

    public long[] toArray() {
        return Arrays.copyOf(data, size);
    }
}
