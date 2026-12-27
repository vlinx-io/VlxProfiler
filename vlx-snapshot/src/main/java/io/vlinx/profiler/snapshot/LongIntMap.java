package io.vlinx.profiler.snapshot;

/**
 * Open-addressed primitive map from 64-bit heap dump object addresses to contiguous 0-based
 * vlx object indices, shared by the HPROF and PHD heap importers.
 *
 * <p>Avoids {@code HashMap<Long, Integer>}, which boxes keys and values plus {@code Node}
 * wrappers and would consume hundreds of megabytes on a ten-million-object dump. Uses linear
 * probing over flat {@code long[]} and {@code int[]} arrays at a 0.5 load factor (12 bytes per
 * slot, ~24 bytes per live object).
 *
 * <p>Key {@code 0} is reserved as the empty-slot sentinel because both dump formats represent
 * null object references as {@code 0}.
 */
public final class LongIntMap {

    private static final int ABSENT = -1;

    private long[] keys;
    private int[] values;
    private int mask;
    private int size;
    private int threshold;

    public LongIntMap(int expected) {
        int capacity = 16;
        while (capacity < expected * 2) {
            capacity <<= 1;
        }
        allocate(capacity);
    }

    private void allocate(int capacity) {
        keys = new long[capacity];
        values = new int[capacity];
        mask = capacity - 1;
        threshold = capacity / 2;
    }

    public int size() {
        return size;
    }

    /**
     * Inserts {@code (key, value)} if absent, returning {@code -1}; if {@code key} already exists,
     * preserves and returns its existing value so duplicate dump records keep their initial ID.
     */
    public int putIfAbsent(long key, int value) {
        int slot = slotOf(key);
        if (keys[slot] != 0) {
            return values[slot];
        }
        keys[slot] = key;
        values[slot] = value;
        size++;
        if (size > threshold) {
            grow();
        }
        return ABSENT;
    }

    /** Looks up {@code key}, returning {@code -1} if absent. */
    public int get(long key) {
        if (key == 0) {
            return ABSENT;
        }
        int slot = slotOf(key);
        return keys[slot] == 0 ? ABSENT : values[slot];
    }

    private int slotOf(long key) {
        int slot = hash(key) & mask;
        while (keys[slot] != 0 && keys[slot] != key) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }

    private void grow() {
        long[] oldKeys = keys;
        int[] oldValues = values;
        allocate(keys.length * 2);
        size = 0;
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldKeys[i] != 0) {
                int slot = slotOf(oldKeys[i]);
                keys[slot] = oldKeys[i];
                values[slot] = oldValues[i];
                size++;
            }
        }
    }

    /**
     * Applies the MurmurHash3 64-bit finalizer so 8-byte-aligned heap addresses with repetitive
     * upper bits distribute evenly across slots.
     */
    private static int hash(long key) {
        long h = key;
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return (int) h;
    }
}
