package io.vlinx.profiler.snapshot;

/**
 * Cursor over allocation samples, following the same columnar zero-allocation design as
 * {@link CpuSampleCursor}.
 *
 * <p>Allocations are sampled at byte intervals (512 KB by default), so each sample carries a
 * {@link #scale()} factor indicating how many actual allocations it represents. Use
 * {@link #scaledBytes()} to estimate total allocated bytes; summing raw {@link #size()} alone
 * reflects only the sampled subset.
 */
public final class AllocSampleCursor {

    /** Bit 0: allocation occurred outside a TLAB. */
    public static final int FLAG_OUTSIDE_TLAB = 1;

    private final long[] timeNanos;
    private final int[] threadId;
    private final int[] stackId;
    private final int[] classId;
    private final long[] size;
    private final long[] scale;
    private final int[] flags;
    private int index = -1;

    public AllocSampleCursor(long[] timeNanos, int[] threadId, int[] stackId, int[] classId,
                             long[] size, long[] scale, int[] flags) {
        this.timeNanos = timeNanos;
        this.threadId = threadId;
        this.stackId = stackId;
        this.classId = classId;
        this.size = size;
        this.scale = scale;
        this.flags = flags;
    }

    public static AllocSampleCursor empty() {
        return new AllocSampleCursor(new long[0], new int[0], new int[0], new int[0],
                new long[0], new long[0], new int[0]);
    }

    /** Number of allocation samples. */
    public int count() {
        return timeNanos.length;
    }

    public boolean next() {
        return ++index < timeNanos.length;
    }

    public void reset() {
        index = -1;
    }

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

    public int classId() {
        return classId[index];
    }

    /** Size in bytes of this sampled allocation. */
    public long size() {
        return size[index];
    }

    /** Estimated number of actual allocations represented by this sample. */
    public long scale() {
        return scale[index];
    }

    public int flags() {
        return flags[index];
    }

    public boolean outsideTlab() {
        return (flags[index] & FLAG_OUTSIDE_TLAB) != 0;
    }

    /** Estimated allocated bytes represented by this sample ({@code size * scale}). */
    public long scaledBytes() {
        return size[index] * scale[index];
    }

    // ---- Random access ----

    public long timeAt(int i) {
        return timeNanos[i];
    }

    public int threadIdAt(int i) {
        return threadId[i];
    }

    public int stackIdAt(int i) {
        return stackId[i];
    }

    public int classIdAt(int i) {
        return classId[i];
    }

    public long sizeAt(int i) {
        return size[i];
    }

    public long scaleAt(int i) {
        return scale[i];
    }

    public long scaledBytesAt(int i) {
        return size[i] * scale[i];
    }

    /** Sum of scaled allocated bytes across all samples. */
    public long totalScaledBytes() {
        long sum = 0;
        for (int i = 0; i < size.length; i++) {
            sum += size[i] * scale[i];
        }
        return sum;
    }
}
