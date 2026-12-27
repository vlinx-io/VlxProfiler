package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.snapshot.MonitorEventCursor;

/**
 * Columnar in-memory view of monitor contention events together with field-presence flags.
 *
 * <p>{@link MonitorEventCursor} only supports forward sequential iteration without random access,
 * whereas monitor statistics, contention graphs, and deadlock detection require multiple passes
 * and indexed lookups. Materializing columns once per session keeps random access fast within the
 * bounded event cap (10M events by default).
 *
 * <p>The {@code has*} flags indicate which optional fields were actually populated by the collector.
 * Although the binary event record has a fixed layout, some capture modes omit owner thread IDs,
 * monitor identities, or wait durations. Exposing field availability lets the UI hide unrecorded
 * columns instead of displaying misleading zeros or unknown placeholders.
 */
public final class MonitorEvents {

    private final long[] timeNanos;
    private final int[] eventType;
    private final int[] threadId;
    private final int[] ownerThreadId;
    private final int[] monitorClassId;
    private final long[] monitorIdentity;
    private final long[] durationNanos;
    private final int[] stackId;

    private final boolean hasOwner;
    private final boolean hasIdentity;
    private final boolean hasDuration;
    private final int blockedCount;
    private final int waitedCount;
    private final long totalDurationNanos;

    private MonitorEvents(long[] timeNanos, int[] eventType, int[] threadId, int[] ownerThreadId,
                          int[] monitorClassId, long[] monitorIdentity, long[] durationNanos,
                          int[] stackId) {
        this.timeNanos = timeNanos;
        this.eventType = eventType;
        this.threadId = threadId;
        this.ownerThreadId = ownerThreadId;
        this.monitorClassId = monitorClassId;
        this.monitorIdentity = monitorIdentity;
        this.durationNanos = durationNanos;
        this.stackId = stackId;

        boolean owner = false;
        boolean identity = false;
        boolean duration = false;
        int blocked = 0;
        int waited = 0;
        long total = 0;
        for (int i = 0; i < timeNanos.length; i++) {
            owner |= ownerThreadId[i] >= 0;
            identity |= monitorIdentity[i] != 0;
            duration |= durationNanos[i] > 0;
            total += durationNanos[i];
            if (eventType[i] == VlxFormat.MONITOR_EVENT_WAITED) {
                waited++;
            } else {
                blocked++;
            }
        }
        this.hasOwner = owner;
        this.hasIdentity = identity;
        this.hasDuration = duration;
        this.blockedCount = blocked;
        this.waitedCount = waited;
        this.totalDurationNanos = total;
    }

    /** Constructs an instance directly from columnar arrays for unit tests without writing a snapshot file. */
    static MonitorEvents of(long[] timeNanos, int[] eventType, int[] threadId, int[] ownerThreadId,
                            int[] monitorClassId, long[] monitorIdentity, long[] durationNanos,
                            int[] stackId) {
        return new MonitorEvents(timeNanos, eventType, threadId, ownerThreadId,
                monitorClassId, monitorIdentity, durationNanos, stackId);
    }

    public static MonitorEvents of(Session session) {
        return session.cached("monitors.events", () -> {
            MonitorEventCursor cursor = session.reader().monitorEvents();
            int n = cursor.count();
            long[] time = new long[n];
            int[] type = new int[n];
            int[] thread = new int[n];
            int[] owner = new int[n];
            int[] monClass = new int[n];
            long[] monIdentity = new long[n];
            long[] duration = new long[n];
            int[] stack = new int[n];
            cursor.reset();
            int i = 0;
            while (cursor.next() && i < n) {
                time[i] = cursor.timeNanos();
                type[i] = cursor.eventType();
                thread[i] = cursor.threadId();
                owner[i] = cursor.ownerThreadId();
                monClass[i] = cursor.monitorClassId();
                // Stored as monitorObjectId in the binary section, this value is an identity hash rather than
                // a heap object ID; expose it consistently as monitorIdentity above the snapshot layer.
                monIdentity[i] = cursor.monitorObjectId();
                duration[i] = cursor.durationNanos();
                stack[i] = cursor.stackId();
                i++;
            }
            cursor.reset();
            return new MonitorEvents(time, type, thread, owner, monClass, monIdentity, duration, stack);
        });
    }

    public int count() {
        return timeNanos.length;
    }

    public long timeAt(int i) {
        return timeNanos[i];
    }

    public int eventTypeAt(int i) {
        return eventType[i];
    }

    public boolean isBlockedAt(int i) {
        return eventType[i] != VlxFormat.MONITOR_EVENT_WAITED;
    }

    public int threadIdAt(int i) {
        return threadId[i];
    }

    /** Returns the lock owner thread ID, or {@code -1} if not recorded in the snapshot. */
    public int ownerThreadIdAt(int i) {
        return ownerThreadId[i];
    }

    public int monitorClassIdAt(int i) {
        return monitorClassId[i];
    }

    /**
     * Returns the monitor's runtime identity token, or {@code 0} if not recorded (in which case
     * distinct monitor instances of the same class cannot be distinguished).
     *
     * <p>Within a single recording, events on the same monitor instance share the same non-zero token
     * and distinct monitors almost always have distinct tokens, which suffices to group contention
     * events by monitor instance and verify whether two deadlock wait edges target the same lock.
     *
     * <p>This value is <b>not</b> a heap snapshot object ID and cannot be used to look up the object
     * in the Heap Walker. The agent records the object's identity hash (as returned by the default
     * {@code Object.hashCode}): heap object IDs are assigned sequentially only during a heap dump
     * (if one is taken at all), whereas retaining global JNI references to every contended monitor
     * until shutdown would leak memory in the profiled application.
     */
    public long monitorIdentityAt(int i) {
        return monitorIdentity[i];
    }

    public long durationAt(int i) {
        return durationNanos[i];
    }

    public int stackIdAt(int i) {
        return stackId[i];
    }

    public boolean hasOwner() {
        return hasOwner;
    }

    /** Whether monitor instance identities were recorded; if false, monitors can only be grouped by class. */
    public boolean hasMonitorIdentity() {
        return hasIdentity;
    }

    public boolean hasDuration() {
        return hasDuration;
    }

    public int blockedCount() {
        return blockedCount;
    }

    public int waitedCount() {
        return waitedCount;
    }

    public long totalDurationNanos() {
        return totalDurationNanos;
    }
}
