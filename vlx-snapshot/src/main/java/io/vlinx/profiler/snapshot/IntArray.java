package io.vlinx.profiler.snapshot;

import java.util.Arrays;

/**
 * Growable primitive {@code int} array.
 *
 * <p>Avoids {@link Integer} boxing when incrementally building method tables and stack trees
 * that can contain millions of entries during snapshot creation.
 */
public final class IntArray {

    private int[] data;
    private int size;

    public IntArray() {
        this(64);
    }

    public IntArray(int initialCapacity) {
        this.data = new int[Math.max(4, initialCapacity)];
    }

    public void add(int value) {
        if (size == data.length) {
            data = Arrays.copyOf(data, data.length + (data.length >> 1) + 8);
        }
        data[size++] = value;
    }

    public int get(int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException("Index " + index + " out of bounds for range [0, " + size + ")");
        }
        return data[index];
    }

    public void set(int index, int value) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException("Index " + index + " out of bounds for range [0, " + size + ")");
        }
        data[index] = value;
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    /** Returns the backing array without copying; only the first {@link #size()} elements are valid. */
    public int[] rawArray() {
        return data;
    }

    public int[] toArray() {
        return Arrays.copyOf(data, size);
    }
}
