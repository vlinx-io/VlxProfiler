package io.vlinx.profiler.snapshot;

/**
 * Thread dictionary. Thread IDs are dense 0-based indices assigned inside the snapshot rather than
 * raw JVM thread IDs.
 *
 * <p>Dense renumbering avoids sparse array waste when hundreds of thousands of virtual threads
 * produce large sparse JVM thread IDs.
 */
public final class ThreadTable {

    /** Bit 0: daemon thread. */
    public static final int FLAG_DAEMON = 1;
    /** Bit 1: virtual thread. */
    public static final int FLAG_VIRTUAL = 1 << 1;
    /** Bit 2: thread already existed before recording started, so its start timestamp is approximate. */
    public static final int FLAG_PRE_EXISTING = 1 << 2;
    /**
     * Bit 3: virtual thread overflow aggregation bucket.
     *
     * <p>Virtual thread registration is capped ({@code limits.maxVirtualThreads}, 100,000 by
     * default). Beyond that limit, the agent stops creating individual thread rows and folds all
     * subsequent virtual threads into a single synthetic bucket entry (at most one per snapshot).
     * The number of folded virtual threads is recorded in metadata key
     * {@code threads.virtualOverflowCount}.
     *
     * <p><b>Not a real thread</b>: its start time reflects when the overflow bucket was created
     * rather than any individual thread's lifetime, and its state timeline is not meaningful. UI
     * views must recognize this flag and render the bucket separately instead of treating it as a
     * single long-running thread.
     */
    public static final int FLAG_VIRTUAL_BUCKET = 1 << 3;

    private final StringPool strings;
    private final int[] nameIdx;
    private final int[] groupIdx;
    private final long[] osThreadId;
    private final long[] startTimeNanos;
    private final int[] flags;

    public ThreadTable(StringPool strings, int[] nameIdx, int[] groupIdx,
                       long[] osThreadId, long[] startTimeNanos, int[] flags) {
        this.strings = strings;
        this.nameIdx = nameIdx;
        this.groupIdx = groupIdx;
        this.osThreadId = osThreadId;
        this.startTimeNanos = startTimeNanos;
        this.flags = flags;
    }

    public static ThreadTable empty(StringPool strings) {
        return new ThreadTable(strings, new int[0], new int[0], new long[0], new long[0], new int[0]);
    }

    public int size() {
        return nameIdx.length;
    }

    public String name(int threadId) {
        return strings.get(nameIdx[threadId]);
    }

    public String group(int threadId) {
        return strings.get(groupIdx[threadId]);
    }

    /** OS thread ID, or -1 for virtual threads which are not bound to a dedicated OS thread. */
    public long osThreadId(int threadId) {
        return osThreadId[threadId];
    }

    public long startTimeNanos(int threadId) {
        return startTimeNanos[threadId];
    }

    public int flags(int threadId) {
        return flags[threadId];
    }

    public boolean isDaemon(int threadId) {
        return (flags[threadId] & FLAG_DAEMON) != 0;
    }

    public boolean isVirtual(int threadId) {
        return (flags[threadId] & FLAG_VIRTUAL) != 0;
    }

    /** Returns true if the thread already existed before recording started. */
    public boolean isPreExisting(int threadId) {
        return (flags[threadId] & FLAG_PRE_EXISTING) != 0;
    }

    /** Returns true if this entry is the virtual thread overflow bucket; see {@link #FLAG_VIRTUAL_BUCKET}. */
    public boolean isVirtualBucket(int threadId) {
        return (flags[threadId] & FLAG_VIRTUAL_BUCKET) != 0;
    }

    /** Table index of the virtual thread overflow bucket, or -1 if none exists. */
    public int virtualBucketId() {
        for (int i = 0; i < flags.length; i++) {
            if ((flags[i] & FLAG_VIRTUAL_BUCKET) != 0) {
                return i;
            }
        }
        return -1;
    }

    /** Finds the first thread with {@code name}, or returns -1 if not found. */
    public int findByName(String name) {
        for (int i = 0; i < nameIdx.length; i++) {
            if (name(i).equals(name)) {
                return i;
            }
        }
        return -1;
    }
}
