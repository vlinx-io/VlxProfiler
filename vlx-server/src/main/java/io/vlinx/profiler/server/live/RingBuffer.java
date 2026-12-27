package io.vlinx.profiler.server.live;

/**
 * Fixed-capacity ring buffer that evicts the oldest entries once full.
 *
 * <p>Live profiling sessions have no predetermined end time, so bounding in-memory event streams
 * prevents the analysis server from running out of heap during long sessions while retaining the
 * most recent activity.
 *
 * <p><b>Evictions are explicitly counted.</b> Because a truncated window of samples looks
 * structurally identical to a complete recording, {@link #dropped()} is surfaced all the way to the
 * UI and persisted into snapshot metadata.
 */
public final class RingBuffer<T> {

    private final Object[] items;
    private int head;        // Index of the next slot to write.
    private int size;
    private long dropped;
    private long accepted;

    public RingBuffer(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive, got " + capacity);
        }
        this.items = new Object[capacity];
    }

    public synchronized void add(T item) {
        if (size == items.length) {
            dropped++;      // Overwriting the oldest element in this slot.
        } else {
            size++;
        }
        items[head] = item;
        head = (head + 1) % items.length;
        accepted++;
    }

    /** Copies buffered elements in chronological order (oldest to newest) under lock. */
    @SuppressWarnings("unchecked")
    public synchronized T[] toArray(T[] template) {
        Object[] out = java.util.Arrays.copyOf(template, size);
        int start = (head - size + items.length) % items.length;
        for (int i = 0; i < size; i++) {
            out[i] = items[(start + i) % items.length];
        }
        return (T[]) out;
    }

    public synchronized int size() {
        return size;
    }

    public int capacity() {
        return items.length;
    }

    /** Number of older entries overwritten after reaching capacity; surfaced in the UI. */
    public synchronized long dropped() {
        return dropped;
    }

    /** Total number of entries ever added, including entries later overwritten. */
    public synchronized long accepted() {
        return accepted;
    }

    /** Current fill ratio in permyriad (parts per 10,000). */
    public synchronized int fillPermyriad() {
        return (int) ((long) size * 10_000 / items.length);
    }

    public synchronized void clear() {
        java.util.Arrays.fill(items, null);
        head = 0;
        size = 0;
        // Retain dropped and accepted counters across clears as cumulative session totals.
    }
}
