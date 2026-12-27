package io.vlinx.profiler.snapshot;

/**
 * Virtual thread mount ledger: cumulative mounted duration, unmounted duration, and mount count
 * across each virtual thread's lifetime.
 *
 * <p>A virtual thread is <b>mounted</b> while running on a carrier platform thread (occupying CPU)
 * and <b>unmounted</b> while parked on the Java heap waiting to be woken ({@code Thread.sleep},
 * {@code LockSupport.park}, {@code java.util.concurrent} locks, or blocking I/O).
 *
 * <p>This section is present only when the agent ran with {@code vthreadmount=true}. When disabled,
 * the section is absent and {@link #isPresent()} returns {@code false}, which UI views must
 * distinguish from a measured value of 0 ("not measured" vs. "never unmounted").
 *
 * <p>Only individually registered virtual threads have ledger entries. Virtual threads folded into
 * the overflow aggregation bucket have no entry because carrier time cannot be attributed back to
 * an individual virtual thread.
 */
public final class VirtualThreadLedger {

    private final int[] threadId;
    private final long[] mountedNanos;
    private final long[] unmountedNanos;
    private final int[] mountCount;
    /** Maps {@link ThreadTable} index to ledger row index, or -1 if the thread has no ledger row. */
    private final int[] rowByThread;

    private VirtualThreadLedger(int[] threadId, long[] mountedNanos, long[] unmountedNanos,
                                int[] mountCount, int threadCount) {
        this.threadId = threadId;
        this.mountedNanos = mountedNanos;
        this.unmountedNanos = unmountedNanos;
        this.mountCount = mountCount;
        this.rowByThread = new int[threadCount];
        java.util.Arrays.fill(this.rowByThread, -1);
        for (int i = 0; i < threadId.length; i++) {
            int id = threadId[i];
            if (id >= 0 && id < threadCount) {
                rowByThread[id] = i;
            }
        }
    }

    public static VirtualThreadLedger of(int[] threadId, long[] mountedNanos,
                                         long[] unmountedNanos, int[] mountCount,
                                         int threadCount) {
        return new VirtualThreadLedger(threadId, mountedNanos, unmountedNanos, mountCount,
                threadCount);
    }

    /** Returned when the snapshot has no virtual thread ledger section ({@code size() == 0}, lookups return -1). */
    public static VirtualThreadLedger empty() {
        return new VirtualThreadLedger(new int[0], new long[0], new long[0], new int[0], 0);
    }

    /** Returns true if mount tracking data is present in this snapshot. */
    public boolean isPresent() {
        return threadId.length > 0;
    }

    public int size() {
        return threadId.length;
    }

    /** {@link ThreadTable} index for ledger {@code row}. */
    public int threadIdAt(int row) {
        return threadId[row];
    }

    public long mountedNanosAt(int row) {
        return mountedNanos[row];
    }

    public long unmountedNanosAt(int row) {
        return unmountedNanos[row];
    }

    public int mountCountAt(int row) {
        return mountCount[row];
    }

    /** Ledger row index for {@code threadTableId}, or -1 if unrecorded. */
    public int rowOf(int threadTableId) {
        if (threadTableId < 0 || threadTableId >= rowByThread.length) {
            return -1;
        }
        return rowByThread[threadTableId];
    }

    /** Cumulative mounted time in nanoseconds, or -1 if not measured for {@code threadTableId}. */
    public long mountedNanosOf(int threadTableId) {
        int row = rowOf(threadTableId);
        return row < 0 ? -1 : mountedNanos[row];
    }

    /** Cumulative unmounted (parked) time in nanoseconds, or -1 if not measured for {@code threadTableId}. */
    public long unmountedNanosOf(int threadTableId) {
        int row = rowOf(threadTableId);
        return row < 0 ? -1 : unmountedNanos[row];
    }

    /** Total mount count, or -1 if not measured for {@code threadTableId}. */
    public int mountCountOf(int threadTableId) {
        int row = rowOf(threadTableId);
        return row < 0 ? -1 : mountCount[row];
    }
}
