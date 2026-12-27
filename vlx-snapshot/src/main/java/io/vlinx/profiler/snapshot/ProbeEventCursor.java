package io.vlinx.profiler.snapshot;

/**
 * Cursor over Probe Events, stored in columnar primitive arrays for zero-allocation iteration
 * (see {@link MonitorEventCursor}).
 *
 * <p>Each event represents an intercepted high-level operation such as a JDBC SQL execution or
 * an HTTP request. Payloads (for example, SQL text) are stored as string-pool indices and
 * resolved on demand.
 */
public final class ProbeEventCursor {

    /** Low 8 bits of {@code flags} encode the probe-specific event subtype (see {@code docs/snapshot-format.md} section 3.16). */
    public static final int EVENT_TYPE_MASK = 0xFF;
    /** Bit 8: the intercepted call exited by throwing an exception. */
    public static final int FLAG_THREW = 1 << 8;
    /** Bit 9: no stack trace was recorded for this event. */
    public static final int FLAG_NO_STACK = 1 << 9;

    private final StringPool strings;
    private final long[] timeNanos;
    private final int[] probeId;
    private final int[] threadId;
    private final int[] stackId;
    private final long[] durationNanos;
    private final int[] payloadStrIdx;
    private final long[] controlObjectId;
    private final int[] flags;
    /**
     * String-pool index of the split context (such as an HTTP route template) enclosing each event;
     * 0 indicates no split context.
     *
     * <p>Stored separately in section 19 ({@code SECTION_PROBE_SPLITS}) as a parallel array.
     * Legacy snapshots lacking section 19 populate an all-zero array so events simply appear
     * unsplit rather than failing to parse.
     */
    private final int[] splitStrIdx;
    private int index = -1;

    public ProbeEventCursor(StringPool strings, long[] timeNanos, int[] probeId, int[] threadId,
                            int[] stackId, long[] durationNanos, int[] payloadStrIdx,
                            long[] controlObjectId, int[] flags) {
        this(strings, timeNanos, probeId, threadId, stackId, durationNanos, payloadStrIdx,
                controlObjectId, flags, new int[timeNanos.length]);
    }

    public ProbeEventCursor(StringPool strings, long[] timeNanos, int[] probeId, int[] threadId,
                            int[] stackId, long[] durationNanos, int[] payloadStrIdx,
                            long[] controlObjectId, int[] flags, int[] splitStrIdx) {
        this.splitStrIdx = splitStrIdx;
        this.strings = strings;
        this.timeNanos = timeNanos;
        this.probeId = probeId;
        this.threadId = threadId;
        this.stackId = stackId;
        this.durationNanos = durationNanos;
        this.payloadStrIdx = payloadStrIdx;
        this.controlObjectId = controlObjectId;
        this.flags = flags;
    }

    public static ProbeEventCursor empty(StringPool strings) {
        return new ProbeEventCursor(strings, new long[0], new int[0], new int[0], new int[0],
                new long[0], new int[0], new long[0], new int[0]);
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

    public int probeId() {
        return probeId[index];
    }

    public int threadId() {
        return threadId[index];
    }

    /** Stack tree node ID, or -1 if no stack trace was recorded. */
    public int stackId() {
        return hasStackAt(index) ? stackId[index] : -1;
    }

    public long durationNanos() {
        return durationNanos[index];
    }

    /** Probe payload description (such as a SQL statement), or empty string if none. */
    public String payload() {
        return strings.get(payloadStrIdx[index]);
    }

    /** Associated Control Object ID, or -1 if none. */
    public long controlObjectId() {
        return controlObjectId[index];
    }

    public int flags() {
        return flags[index];
    }

    /** Enclosing split context (for example, HTTP endpoint template), or empty string if unsplit. */
    public String split() {
        return strings.get(splitStrIdx[index]);
    }

    /** Probe-internal event subtype (for JDBC: 0 = query, 1 = update, 2 = batch). */
    public int eventType() {
        return flags[index] & EVENT_TYPE_MASK;
    }

    public boolean threw() {
        return (flags[index] & FLAG_THREW) != 0;
    }

    // ---- Random access for sorting by duration and grouping by payload ----

    public long timeAt(int i) {
        return timeNanos[i];
    }

    public int probeIdAt(int i) {
        return probeId[i];
    }

    public int threadIdAt(int i) {
        return threadId[i];
    }

    public int stackIdAt(int i) {
        return hasStackAt(i) ? stackId[i] : -1;
    }

    public long durationAt(int i) {
        return durationNanos[i];
    }

    public int payloadIdxAt(int i) {
        return payloadStrIdx[i];
    }

    public String payloadAt(int i) {
        return strings.get(payloadStrIdx[i]);
    }

    public long controlObjectIdAt(int i) {
        return controlObjectId[i];
    }

    public int flagsAt(int i) {
        return flags[i];
    }

    public int splitIdxAt(int i) {
        return splitStrIdx[i];
    }

    public String splitAt(int i) {
        return strings.get(splitStrIdx[i]);
    }

    /** Returns true if at least one event in this snapshot carries a non-zero split context. */
    public boolean hasSplits() {
        for (int idx : splitStrIdx) {
            if (idx != 0) {
                return true;
            }
        }
        return false;
    }

    public int eventTypeAt(int i) {
        return flags[i] & EVENT_TYPE_MASK;
    }

    public boolean threwAt(int i) {
        return (flags[i] & FLAG_THREW) != 0;
    }

    /**
     * Returns whether a stack trace was recorded for event {@code i}.
     *
     * <p>Checked explicitly via {@link #FLAG_NO_STACK} because {@code stackId == 0} is a valid
     * stack tree node rather than a missing-stack sentinel.
     */
    public boolean hasStackAt(int i) {
        return (flags[i] & FLAG_NO_STACK) == 0;
    }

    public long totalDurationNanos() {
        long sum = 0;
        for (long d : durationNanos) {
            sum += d;
        }
        return sum;
    }
}
