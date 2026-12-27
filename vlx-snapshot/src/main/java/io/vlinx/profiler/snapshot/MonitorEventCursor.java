package io.vlinx.profiler.snapshot;

/**
 * Cursor over monitor contention and wait events, stored in columnar primitive arrays for
 * zero-allocation iteration (see {@link CpuSampleCursor}).
 */
public final class MonitorEventCursor {

    private final long[] timeNanos;
    private final int[] eventType;
    private final int[] threadId;
    private final int[] ownerThreadId;
    private final int[] monitorClassId;
    private final long[] monitorObjectId;
    private final long[] durationNanos;
    private final int[] stackId;
    private int index = -1;

    public MonitorEventCursor(long[] timeNanos, int[] eventType, int[] threadId, int[] ownerThreadId,
                              int[] monitorClassId, long[] monitorObjectId,
                              long[] durationNanos, int[] stackId) {
        this.timeNanos = timeNanos;
        this.eventType = eventType;
        this.threadId = threadId;
        this.ownerThreadId = ownerThreadId;
        this.monitorClassId = monitorClassId;
        this.monitorObjectId = monitorObjectId;
        this.durationNanos = durationNanos;
        this.stackId = stackId;
    }

    public static MonitorEventCursor empty() {
        return new MonitorEventCursor(new long[0], new int[0], new int[0], new int[0],
                new int[0], new long[0], new long[0], new int[0]);
    }

    public int count() {
        return timeNanos.length;
    }

    public boolean next() {
        return ++index < timeNanos.length;
    }

    public void reset() {
        index = -1;
    }

    public long timeNanos() {
        return timeNanos[index];
    }

    /** Event type: 0 = blocked entering monitor, 1 = waiting on monitor. */
    public int eventType() {
        return eventType[index];
    }

    public int threadId() {
        return threadId[index];
    }

    /** Thread holding the monitor, or -1 if unknown. */
    public int ownerThreadId() {
        return ownerThreadId[index];
    }

    public int monitorClassId() {
        return monitorClassId[index];
    }

    /** Heap monitor object identifier used to correlate multiple contentions on the same lock instance. */
    public long monitorObjectId() {
        return monitorObjectId[index];
    }

    public long durationNanos() {
        return durationNanos[index];
    }

    public int stackId() {
        return stackId[index];
    }

    public long durationAt(int i) {
        return durationNanos[i];
    }

    public int threadIdAt(int i) {
        return threadId[i];
    }

    public int stackIdAt(int i) {
        return stackId[i];
    }

    public long totalBlockedNanos() {
        long sum = 0;
        for (long d : durationNanos) {
            sum += d;
        }
        return sum;
    }
}
