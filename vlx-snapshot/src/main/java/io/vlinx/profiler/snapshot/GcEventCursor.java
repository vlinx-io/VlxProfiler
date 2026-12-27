package io.vlinx.profiler.snapshot;

/** Cursor over garbage collection events. */
public final class GcEventCursor {

    /** Bit 0: Full GC that pauses all application threads. */
    public static final int FLAG_FULL = 1;

    private final StringPool strings;
    private final long[] timeNanos;
    private final long[] durationNanos;
    private final int[] collectorNameIdx;
    private final int[] causeIdx;
    private final long[] heapUsedBefore;
    private final long[] heapUsedAfter;
    private final int[] flags;
    private int index = -1;

    public GcEventCursor(StringPool strings, long[] timeNanos, long[] durationNanos,
                         int[] collectorNameIdx, int[] causeIdx,
                         long[] heapUsedBefore, long[] heapUsedAfter, int[] flags) {
        this.strings = strings;
        this.timeNanos = timeNanos;
        this.durationNanos = durationNanos;
        this.collectorNameIdx = collectorNameIdx;
        this.causeIdx = causeIdx;
        this.heapUsedBefore = heapUsedBefore;
        this.heapUsedAfter = heapUsedAfter;
        this.flags = flags;
    }

    public static GcEventCursor empty(StringPool strings) {
        return new GcEventCursor(strings, new long[0], new long[0], new int[0], new int[0],
                new long[0], new long[0], new int[0]);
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

    public long durationNanos() {
        return durationNanos[index];
    }

    public String collectorName() {
        return strings.get(collectorNameIdx[index]);
    }

    public String cause() {
        return strings.get(causeIdx[index]);
    }

    public long heapUsedBefore() {
        return heapUsedBefore[index];
    }

    public long heapUsedAfter() {
        return heapUsedAfter[index];
    }

    /** Bytes reclaimed during this GC cycle (negative values are normal if concurrent allocations occurred). */
    public long reclaimedBytes() {
        return heapUsedBefore[index] - heapUsedAfter[index];
    }

    public boolean isFullGc() {
        return (flags[index] & FLAG_FULL) != 0;
    }

    /** Sum of pause durations across all GC events in nanoseconds. */
    public long totalPauseNanos() {
        long sum = 0;
        for (long d : durationNanos) {
            sum += d;
        }
        return sum;
    }
}
