package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;

/**
 * Cursor over Request Tracing spans supporting both sequential iteration and random access by index.
 *
 * <p>Backed by parallel primitive arrays like other snapshot cursors so scanning tens of thousands
 * of spans allocates zero per-record objects.
 *
 * <p>128-bit trace IDs are stored across two {@code long} arrays ({@code traceHi} and
 * {@code traceLo}). {@link #traceIdAt(int)} formats them as 32 lowercase hexadecimal characters
 * matching the W3C Trace Context {@code traceparent} trace-id field used by OpenTelemetry.
 */
public final class TraceSpanCursor {

    private final long[] timestamp;
    private final long[] traceHi;
    private final long[] traceLo;
    private final long[] spanId;
    private final long[] parentSpanId;
    private final long[] durationNanos;
    private final long[] waitNanos;
    private final int[] threadId;
    private final int[] nameIdx;
    private final int[] kind;
    private final int[] flags;
    private final StringPool strings;

    private int cursor = -1;

    public TraceSpanCursor(long[] timestamp, long[] traceHi, long[] traceLo, long[] spanId,
                           long[] parentSpanId, long[] durationNanos, long[] waitNanos,
                           int[] threadId, int[] nameIdx, int[] kind, int[] flags,
                           StringPool strings) {
        this.timestamp = timestamp;
        this.traceHi = traceHi;
        this.traceLo = traceLo;
        this.spanId = spanId;
        this.parentSpanId = parentSpanId;
        this.durationNanos = durationNanos;
        this.waitNanos = waitNanos;
        this.threadId = threadId;
        this.nameIdx = nameIdx;
        this.kind = kind;
        this.flags = flags;
        this.strings = strings;
    }

    /** Empty cursor returned when the trace section is absent (normal when Request Tracing is disabled). */
    public static TraceSpanCursor empty() {
        return new TraceSpanCursor(new long[0], new long[0], new long[0], new long[0],
                new long[0], new long[0], new long[0], new int[0], new int[0], new int[0],
                new int[0], null);
    }

    public int size() {
        return timestamp.length;
    }

    public boolean isEmpty() {
        return timestamp.length == 0;
    }

    public boolean next() {
        return ++cursor < timestamp.length;
    }

    public void reset() {
        cursor = -1;
    }

    public void seek(int index) {
        cursor = index;
    }

    public int index() {
        return cursor;
    }

    public long timestamp() {
        return timestamp[cursor];
    }

    public long durationNanos() {
        return durationNanos[cursor];
    }

    /** Recorded suspension/wait duration in nanoseconds; check measured/incomplete flags for completeness. */
    public long waitNanos() {
        return waitNanos[cursor];
    }

    /** Compatibility numeric alias: span wall-clock duration minus recorded wait time (not actual CPU time). */
    public long busyNanos() {
        return durationNanos[cursor] - waitNanos[cursor];
    }

    public String traceId() {
        return traceIdAt(cursor);
    }

    public String spanIdHex() {
        return hex16(spanId[cursor]);
    }

    public String parentSpanIdHex() {
        return hex16(parentSpanId[cursor]);
    }

    public int kind() {
        return kind[cursor];
    }

    public int threadId() {
        return threadId[cursor];
    }

    public String name() {
        return nameAt(cursor);
    }

    // ---- Random access by index ----

    public long timestampAt(int i) {
        return timestamp[i];
    }

    public long durationNanosAt(int i) {
        return durationNanos[i];
    }

    /**
     * Time spent waiting/suspended rather than executing during span {@code i}, in nanoseconds.
     *
     * <p>Check {@link #waitMeasuredAt(int)} and {@link #waitCompleteAt(int)} via flags; a value of
     * 0 alone does not distinguish unmeasured spans from measured spans with zero wait time.
     */
    public long waitNanosAt(int i) {
        return waitNanos[i];
    }

    /** Compatibility numeric alias: span wall-clock duration minus recorded wait time (not actual CPU time). */
    public long busyNanosAt(int i) {
        return durationNanos[i] - waitNanos[i];
    }

    /** Number of spans in this snapshot with non-zero recorded wait time. */
    public int waitingSpanCount() {
        int n = 0;
        for (int i = 0; i < waitNanos.length; i++) {
            if (waitNanos[i] > 0) {
                n++;
            }
        }
        return n;
    }

    /** Aggregates wait metrics according to explicit measurement flags while preserving busy/wait numeric semantics. */
    public WaitSummary waitSummary(Iterable<Integer> indexes) {
        int missing=0,incomplete=0,measured=0;long wait=0,uncovered=0;
        for(int i:indexes) {
            if(!waitMeasuredAt(i)){missing++;continue;}
            measured++;wait+=waitNanos[i];
            if(!waitCompleteAt(i))incomplete++;else uncovered+=busyNanosAt(i);
        }
        return new WaitSummary(missing,incomplete,measured,wait,uncovered);
    }
    public static final class WaitSummary {
        public final int unmeasuredSpans,incompleteSpans,measuredSpans;
        public final long measuredWaitNanos,uncoveredWallNanos;
        private WaitSummary(int missing,int incomplete,int measured,long wait,long uncovered) {
            unmeasuredSpans=missing;incompleteSpans=incomplete;measuredSpans=measured;measuredWaitNanos=wait;uncoveredWallNanos=uncovered;
        }
        public boolean complete(){return unmeasuredSpans==0 && incompleteSpans==0;}
    }

    public long traceHiAt(int i) {
        return traceHi[i];
    }

    public long traceLoAt(int i) {
        return traceLo[i];
    }

    public long spanIdAt(int i) {
        return spanId[i];
    }

    public long parentSpanIdAt(int i) {
        return parentSpanId[i];
    }

    public int threadIdAt(int i) {
        return threadId[i];
    }

    public int nameIdxAt(int i) {
        return nameIdx[i];
    }

    public int kindAt(int i) {
        return kind[i];
    }

    public boolean waitMeasuredAt(int i) {
        return (flags[i] & io.vlinx.profiler.protocol.VlxFormat.TRACE_FLAG_WAIT_MEASURED) != 0;
    }
    public boolean waitCompleteAt(int i) {
        return waitMeasuredAt(i) && (flags[i] & io.vlinx.profiler.protocol.VlxFormat.TRACE_FLAG_WAIT_INCOMPLETE) == 0;
    }
    public int flagsAt(int i) {
        return flags[i];
    }

    /** Formats the 128-bit trace ID as 32 lowercase hex characters matching W3C {@code traceparent}. */
    public String traceIdAt(int i) {
        return hex16(traceHi[i]) + hex16(traceLo[i]);
    }

    public String spanIdHexAt(int i) {
        return hex16(spanId[i]);
    }

    public String parentSpanIdHexAt(int i) {
        return hex16(parentSpanId[i]);
    }

    /** Span name, or an empty string if no string pool is attached (empty cursor). */
    public String nameAt(int i) {
        if (strings == null) {
            return "";
        }
        return strings.get(nameIdx[i]);
    }

    public String kindNameAt(int i) {
        switch (kind[i]) {
            case VlxFormat.TRACE_KIND_SERVER: return "server";
            case VlxFormat.TRACE_KIND_CLIENT: return "client";
            default: return "internal";
        }
    }

    /** Number of distinct trace IDs recorded in this snapshot. */
    public int traceCount() {
        java.util.HashSet<String> ids = new java.util.HashSet<>();
        for (int i = 0; i < timestamp.length; i++) {
            ids.add(traceIdAt(i));
        }
        return ids.size();
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static String hex16(long value) {
        char[] out = new char[16];
        for (int i = 0; i < 16; i++) {
            out[15 - i] = HEX[(int) ((value >>> (i * 4)) & 0x0F)];
        }
        return new String(out);
    }
}
