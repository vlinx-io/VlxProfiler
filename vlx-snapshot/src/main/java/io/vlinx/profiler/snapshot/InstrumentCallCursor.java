package io.vlinx.profiler.snapshot;

/**
 * Cursor over Call Tree nodes recorded in bytecode instrumentation mode.
 *
 * <p>Unlike CPU sampling, where each sample records an instant stack snapshot weighted by the
 * sampling interval (estimating time and missing methods shorter than the interval), bytecode
 * instrumentation counts exact method entries/exits and cumulative elapsed nanoseconds along
 * each call path, capturing short methods with exact invocation counts.
 *
 * <p>Both modes reference node IDs in the shared {@code SECTION_STACKS} tree, allowing the
 * analysis engine to render instrumented calls in the same Call Tree view with an exact
 * invocation count column. Sampled weights and instrumented durations must not be summed
 * together because they measure fundamentally different quantities.
 *
 * <p>Backed by parallel primitive arrays for zero-allocation iteration. Sequential cursor state
 * is not thread-safe; use the indexed {@code *At(int)} accessors for concurrent reads.
 */
public final class InstrumentCallCursor {

    private final int[] stackId;
    /** Thread table index, or -1 if the thread ID was not recorded. */
    private final int[] threadId;
    private final long[] invocations;
    private final long[] totalNanos;
    private int index = -1;

    public InstrumentCallCursor(int[] stackId, int[] threadId, long[] invocations,
                                long[] totalNanos) {
        this.stackId = stackId;
        this.threadId = threadId;
        this.invocations = invocations;
        this.totalNanos = totalNanos;
    }

    public static InstrumentCallCursor empty() {
        return new InstrumentCallCursor(new int[0], new int[0], new long[0], new long[0]);
    }

    public int size() {
        return stackId.length;
    }

    /** Advances to the next record; returns false when exhausted. */
    public boolean next() {
        return ++index < stackId.length;
    }

    public void reset() {
        index = -1;
    }

    public void seek(int position) {
        this.index = position;
    }

    public int stackId() {
        return stackId[index];
    }

    public int threadId() {
        return threadId[index];
    }

    public long invocations() {
        return invocations[index];
    }

    public long totalNanos() {
        return totalNanos[index];
    }

    public int stackIdAt(int i) {
        return stackId[i];
    }

    public int threadIdAt(int i) {
        return threadId[i];
    }

    public long invocationsAt(int i) {
        return invocations[i];
    }

    public long totalNanosAt(int i) {
        return totalNanos[i];
    }

    /** Sum of invocation counts across all recorded call-path nodes. */
    public long totalInvocations() {
        long total = 0;
        for (int i = 0; i < invocations.length; i++) {
            total += invocations[i];
        }
        return total;
    }

    /** Sum of cumulative durations across all nodes (double-counts nested calls; not wall-clock elapsed time). */
    public long totalNanosSum() {
        long total = 0;
        for (int i = 0; i < totalNanos.length; i++) {
            total += totalNanos[i];
        }
        return total;
    }
}
