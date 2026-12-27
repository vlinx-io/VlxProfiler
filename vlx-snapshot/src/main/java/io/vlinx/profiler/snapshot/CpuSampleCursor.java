package io.vlinx.profiler.snapshot;

/**
 * Cursor over CPU samples.
 *
 * <p>Stored as five columnar primitive arrays instead of {@code List<CpuSample>} because a
 * multi-minute recording can contain tens of millions of samples; per-sample wrapper objects
 * would incur massive allocation and object-header overhead. Iteration advances an integer
 * index with zero heap allocations.
 *
 * <p>The sequential cursor state is not thread-safe. For parallel analysis, use the read-only
 * random-access methods such as {@link #timeAt(int)}.
 */
public final class CpuSampleCursor {

    private final long[] timeNanos;
    private final int[] threadId;
    private final int[] stackId;
    private final byte[] threadState;
    private final long[] weightNanos;
    private int index = -1;

    public CpuSampleCursor(long[] timeNanos, int[] threadId, int[] stackId,
                           byte[] threadState, long[] weightNanos) {
        this.timeNanos = timeNanos;
        this.threadId = threadId;
        this.stackId = stackId;
        this.threadState = threadState;
        this.weightNanos = weightNanos;
    }

    public static CpuSampleCursor empty() {
        return new CpuSampleCursor(new long[0], new int[0], new int[0], new byte[0], new long[0]);
    }

    public int size() {
        return timeNanos.length;
    }

    /** Advances to the next sample; returns false when exhausted. */
    public boolean next() {
        return ++index < timeNanos.length;
    }

    public void reset() {
        index = -1;
    }

    /** Positions the cursor at {@code position} so no-arg accessors read that sample. */
    public void seek(int position) {
        this.index = position;
    }

    public int position() {
        return index;
    }

    public long timeNanos() {
        return timeNanos[index];
    }

    public int threadId() {
        return threadId[index];
    }

    public int stackId() {
        return stackId[index];
    }

    public int threadState() {
        return threadState[index] & 0xFF;
    }

    /** CPU time in nanoseconds represented by this sample; aggregate using weights rather than sample count * nominal interval. */
    public long weightNanos() {
        return weightNanos[index];
    }

    // ---- Random access by index for parallel analysis ----

    public long timeAt(int i) {
        return timeNanos[i];
    }

    public int threadIdAt(int i) {
        return threadId[i];
    }

    public int stackIdAt(int i) {
        return stackId[i];
    }

    public int threadStateAt(int i) {
        return threadState[i] & 0xFF;
    }

    public long weightAt(int i) {
        return weightNanos[i];
    }

    /** Sum of all sample weights, representing total sampled CPU time in nanoseconds. */
    public long totalWeight() {
        long sum = 0;
        for (long w : weightNanos) {
            sum += w;
        }
        return sum;
    }
}
