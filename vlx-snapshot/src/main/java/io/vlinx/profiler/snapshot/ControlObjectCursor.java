package io.vlinx.profiler.snapshot;

/**
 * Cursor over probe Control Objects: long-lived resources such as JDBC connections or sockets
 * that have explicit open and close lifecycles.
 *
 * <p>Control objects track resource leaks: entries where {@link #isLeakedAt(int)} is true
 * remained unclosed when recording ended.
 *
 * <p>Unlike Probe Events, which measure individual call durations, Control Objects track
 * resource lifecycle state (when an object was opened and whether it was closed), which cannot
 * be inferred from call events alone.
 */
public final class ControlObjectCursor {

    private final StringPool strings;
    private final long[] id;
    private final int[] probeId;
    private final int[] nameStrIdx;
    private final long[] openNanos;
    private final long[] closeNanos;
    private final int[] openStackId;
    private final int[] threadId;
    private int index = -1;

    public ControlObjectCursor(StringPool strings, long[] id, int[] probeId, int[] nameStrIdx,
                               long[] openNanos, long[] closeNanos, int[] openStackId,
                               int[] threadId) {
        this.strings = strings;
        this.id = id;
        this.probeId = probeId;
        this.nameStrIdx = nameStrIdx;
        this.openNanos = openNanos;
        this.closeNanos = closeNanos;
        this.openStackId = openStackId;
        this.threadId = threadId;
    }

    public static ControlObjectCursor empty(StringPool strings) {
        return new ControlObjectCursor(strings, new long[0], new int[0], new int[0],
                new long[0], new long[0], new int[0], new int[0]);
    }

    public int count() {
        return id.length;
    }

    public boolean next() {
        return ++index < id.length;
    }

    public void reset() {
        index = -1;
    }

    public long id() {
        return id[index];
    }

    public int probeId() {
        return probeId[index];
    }

    /** Resource description string, such as a JDBC connection URL. */
    public String name() {
        return strings.get(nameStrIdx[index]);
    }

    public long openNanos() {
        return openNanos[index];
    }

    /** Timestamp when closed, or -1 if still open when recording ended. */
    public long closeNanos() {
        return closeNanosAt(index);
    }

    public boolean isLeaked() {
        return isLeakedAt(index);
    }

    // ---- Random access ----

    public long idAt(int i) {
        return id[i];
    }

    public int probeIdAt(int i) {
        return probeId[i];
    }

    public String nameAt(int i) {
        return strings.get(nameStrIdx[i]);
    }

    public long openNanosAt(int i) {
        return openNanos[i];
    }

    public long closeNanosAt(int i) {
        return closeNanos[i] == 0 ? -1 : closeNanos[i];
    }

    /**
     * Returns true if this control object remained open when recording ended.
     *
     * <p>The wire format encodes "unclosed" as {@code closeNanos == 0} rather than a separate flag.
     * If an object actually closed at exactly 0 ns, the writer clamps its close timestamp to 1 ns
     * so 0 unambiguously means unclosed.
     */
    public boolean isLeakedAt(int i) {
        return closeNanos[i] == 0;
    }

    /** Stack trace ID captured when the object was opened (-1 if unavailable), used to pinpoint leak sites. */
    public int openStackIdAt(int i) {
        return openStackId[i];
    }

    public int threadIdAt(int i) {
        return threadId[i];
    }

    /** Lifetime in nanoseconds; unclosed objects are measured up to {@code untilNanos}. */
    public long aliveNanosAt(int i, long untilNanos) {
        long end = closeNanos[i] == 0 ? untilNanos : closeNanos[i];
        return Math.max(0, end - openNanos[i]);
    }

    public int leakedCount() {
        int leaked = 0;
        for (int i = 0; i < id.length; i++) {
            if (isLeakedAt(i)) {
                leaked++;
            }
        }
        return leaked;
    }
}
