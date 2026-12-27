package io.vlinx.profiler.snapshot;

import java.util.List;

/**
 * Thread Dumps section. Each dump captures a point-in-time snapshot of where every platform thread
 * was stopped and which monitors were held or contended.
 *
 * <p>Thread dumps complement CPU sampling: sampling statistically measures where CPU time was spent
 * over an interval, whereas a thread dump captures the exact state during a stall or deadlock when
 * blocked threads consume no CPU and therefore produce no CPU samples.
 *
 * <p>Entries store compact dictionary IDs rather than formatted text: stacks reference
 * {@link StackTree} node IDs, threads reference {@link ThreadTable} indices, and locks store class
 * IDs plus monitor identity tags, enabling direct correlation with Call Trees, thread lists, and
 * monitor contention events in the same snapshot.
 *
 * <p><b>Platform threads only.</b> JVMTI {@code GetAllStackTraces} does not include virtual
 * threads, so each dump records {@link Dump#liveVirtualThreads()} to report how many live virtual
 * threads were omitted at capture time.
 */
public final class ThreadDumps {

    /** Bit 0: dump includes held and contended monitor details (omitted if JVMTI monitor capabilities are unavailable). */
    public static final int DUMP_FLAG_HAS_LOCKS = 1;

    /** Entry bit 0: daemon thread. */
    public static final int ENTRY_FLAG_DAEMON = 1;
    /** Entry bit 1: virtual thread. */
    public static final int ENTRY_FLAG_VIRTUAL = 1 << 1;

    /**
     * A monitor currently held by a thread.
     *
     * @param objectId monitor identity tag matching {@link MonitorEventCursor#monitorObjectId()}
     *                 within the same recording (not a heap object table index)
     * @param classId  class ID of the monitor object, or -1 if unknown
     */
    public record HeldLock(long objectId, int classId) {
    }

    /**
     * A single thread entry in a thread dump.
     *
     * @param threadId           index in {@link ThreadTable}, or -1 if unregistered (e.g. a
     *                           pre-existing thread without a {@code ThreadStart} event)
     * @param stackId            {@link StackTree} node ID, or -1 if the thread had no Java frames
     * @param state              thread state constant matching {@code THREAD_STATES}
     * @param waitObjectId       monitor identity tag the thread is waiting to enter/acquire, or 0 if none
     * @param waitOwnerThreadId  thread table ID currently holding {@code waitObjectId}, or -1 if unknown
     */
    public record Entry(int threadId, int stackId, int state, int flags,
                        long waitObjectId, int waitClassId, int waitOwnerThreadId,
                        List<HeldLock> held) {

        public boolean isDaemon() {
            return (flags & ENTRY_FLAG_DAEMON) != 0;
        }

        public boolean isVirtual() {
            return (flags & ENTRY_FLAG_VIRTUAL) != 0;
        }
    }

    /**
     * A single point-in-time thread dump.
     *
     * @param labelStrIdx        string pool index of the dump label (such as the trigger name)
     * @param liveVirtualThreads number of live virtual threads at capture time not present in {@code entries}
     */
    public record Dump(long timeNanos, int labelStrIdx, int flags, long liveVirtualThreads,
                       List<Entry> entries) {

        public boolean hasLocks() {
            return (flags & DUMP_FLAG_HAS_LOCKS) != 0;
        }
    }

    private final StringPool strings;
    private final List<Dump> dumps;

    public ThreadDumps(StringPool strings, List<Dump> dumps) {
        this.strings = strings;
        this.dumps = dumps;
    }

    public static ThreadDumps empty(StringPool strings) {
        return new ThreadDumps(strings, List.of());
    }

    public int count() {
        return dumps.size();
    }

    public Dump get(int index) {
        return dumps.get(index);
    }

    public List<Dump> all() {
        return dumps;
    }

    /** Label of the dump at {@code index}, or an empty string if unlabeled. */
    public String label(int index) {
        return strings.get(dumps.get(index).labelStrIdx());
    }
}
