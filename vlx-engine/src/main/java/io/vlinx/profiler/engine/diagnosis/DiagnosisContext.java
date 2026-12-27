package io.vlinx.profiler.engine.diagnosis;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.GcEventCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.MonitorEventCursor;
import io.vlinx.profiler.snapshot.ProbeEventCursor;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.ThreadDumps;
import io.vlinx.profiler.snapshot.ThreadTable;
import io.vlinx.profiler.snapshot.TraceSpanCursor;

import java.util.Map;
import java.util.function.IntPredicate;

/**
 * Shared input context for timeline diagnostic analyzers: event streams, symbol tables, recording
 * duration, and threshold options.
 *
 * <p>Grouping these into a single context serves two purposes. First, {@link MonitorEventCursor}
 * is forward-only whereas lock diagnosis needs random access across columns, so monitor events are
 * copied once and shared across analyzers. Second, split-probe metadata lives in snapshot
 * {@code META} entries and is decoded centrally here rather than coupling analyzers to session
 * storage.
 *
 * <p><b>This class neither opens nor closes snapshot files.</b> It copies what it needs from the
 * supplied {@link SnapshotReader}, remaining usable even after the reader is closed so servers can
 * cache it per session and CLI commands can discard it after one run.
 */
public final class DiagnosisContext {

    /** Upper bound on recognized probe IDs; built-in plus custom probes number in the dozens. */
    private static final int MAX_PROBE_ID = 4095;

    /**
     * Columnar in-memory copy of monitor contention/wait events.
     *
     * <p>{@link MonitorEventCursor} exposes sequential iteration plus limited random access, while
     * grouping by monitor requires inspecting timestamp, type, thread, owner, monitor identity,
     * and duration simultaneously. Event counts are bounded by the agent cap (10M by default), so
     * materializing columns once is practical.
     *
     * <p>{@link #hasDuration} records whether any event carries a non-zero blocked duration. Some
     * recording sources only log contention occurrences with zero durations; analyzers must detect
     * that case rather than treating all-zero durations as zero wait time.
     */
    public static final class Locks {
        private final long[] timeNanos;
        private final int[] eventType;
        private final int[] threadId;
        private final int[] ownerThreadId;
        private final int[] monitorClassId;
        private final long[] monitorIdentity;
        private final long[] durationNanos;
        private final int[] stackId;
        private final boolean hasDuration;
        private final boolean hasIdentity;

        private Locks(MonitorEventCursor cursor) {
            int n = cursor.count();
            timeNanos = new long[n];
            eventType = new int[n];
            threadId = new int[n];
            ownerThreadId = new int[n];
            monitorClassId = new int[n];
            monitorIdentity = new long[n];
            durationNanos = new long[n];
            stackId = new int[n];
            cursor.reset();
            int i = 0;
            while (cursor.next() && i < n) {
                timeNanos[i] = cursor.timeNanos();
                eventType[i] = cursor.eventType();
                threadId[i] = cursor.threadId();
                ownerThreadId[i] = cursor.ownerThreadId();
                monitorClassId[i] = cursor.monitorClassId();
                // Named monitorObjectId in the binary section, this stores monitor identity rather than a heap object ID.
                monitorIdentity[i] = cursor.monitorObjectId();
                durationNanos[i] = cursor.durationNanos();
                stackId[i] = cursor.stackId();
                i++;
            }
            cursor.reset();
            boolean duration = false;
            boolean identity = false;
            for (int k = 0; k < n; k++) {
                duration |= durationNanos[k] > 0;
                identity |= monitorIdentity[k] != 0;
            }
            hasDuration = duration;
            hasIdentity = identity;
        }

        /** Builds a columnar lock view directly from arrays for unit tests without writing a snapshot file. */
        public static Locks of(long[] timeNanos, int[] eventType, int[] threadId,
                               int[] ownerThreadId, int[] monitorClassId, long[] monitorIdentity,
                               long[] durationNanos, int[] stackId) {
            return new Locks(new MonitorEventCursor(timeNanos, eventType, threadId, ownerThreadId,
                    monitorClassId, monitorIdentity, durationNanos, stackId));
        }

        public int count() {
            return timeNanos.length;
        }

        public long timeAt(int i) {
            return timeNanos[i];
        }

        /** Returns true for contended monitor-enter blocks, false for voluntary {@code Object.wait()} waits. */
        public boolean isBlockedAt(int i) {
            return eventType[i] != VlxFormat.MONITOR_EVENT_WAITED;
        }

        public int threadIdAt(int i) {
            return threadId[i];
        }

        public int ownerThreadIdAt(int i) {
            return ownerThreadId[i];
        }

        public int monitorClassIdAt(int i) {
            return monitorClassId[i];
        }

        public long monitorIdentityAt(int i) {
            return monitorIdentity[i];
        }

        public long durationAt(int i) {
            return durationNanos[i];
        }

        public int stackIdAt(int i) {
            return stackId[i];
        }

        public boolean hasDuration() {
            return hasDuration;
        }

        public boolean hasIdentity() {
            return hasIdentity;
        }
    }

    private final Locks locks;
    private final GcEventCursor gcEvents;
    private final ProbeEventCursor probeEvents;
    private final ThreadDumps threadDumps;
    private final TraceSpanCursor traceSpans;
    private final ThreadTable threads;
    private final ClassTable classes;
    private final MethodTable methods;
    private final StackTree stacks;
    private final boolean[] splitProbes;
    private final long durationNanos;
    private final DiagnosisOptions options;

    private DiagnosisContext(Locks locks, GcEventCursor gcEvents, ProbeEventCursor probeEvents,
                             ThreadDumps threadDumps, TraceSpanCursor traceSpans,
                             ThreadTable threads, ClassTable classes, MethodTable methods,
                             StackTree stacks, boolean[] splitProbes, long durationNanos,
                             DiagnosisOptions options) {
        this.locks = locks;
        this.gcEvents = gcEvents;
        this.probeEvents = probeEvents;
        this.threadDumps = threadDumps;
        this.traceSpans = traceSpans;
        this.threads = threads;
        this.classes = classes;
        this.methods = methods;
        this.stacks = stacks;
        this.splitProbes = splitProbes;
        this.durationNanos = durationNanos;
        this.options = options;
    }

    /**
     * Builds a diagnostic context from an open {@link SnapshotReader}.
     *
     * @param durationNanos recording duration in nanoseconds; when {@code <= 0}, falls back to
     *                      snapshot metadata and then to the latest recorded event timestamp
     */
    public static DiagnosisContext of(SnapshotReader reader, long durationNanos,
                                      DiagnosisOptions options) {
        Locks locks = new Locks(reader.monitorEvents());
        GcEventCursor gc = reader.gcEvents();
        ProbeEventCursor probes = reader.probeEvents();
        long duration = durationNanos > 0 ? durationNanos : reader.meta().durationNanos();
        if (duration <= 0) {
            duration = latestEventNanos(locks, gc, probes);
        }
        return new DiagnosisContext(locks, gc, probes, reader.threadDumps(), reader.traceSpans(),
                reader.threads(), reader.classes(), reader.methods(), reader.stacks(),
                splitProbesOf(reader.meta().entries()), duration, options);
    }

    /** Builds a diagnostic context directly from components for unit tests without writing a snapshot file. */
    public static DiagnosisContext of(Locks locks, GcEventCursor gcEvents,
                                      ProbeEventCursor probeEvents, ThreadDumps threadDumps,
                                      TraceSpanCursor traceSpans, ThreadTable threads,
                                      ClassTable classes, MethodTable methods, StackTree stacks,
                                      boolean[] splitProbes, long durationNanos,
                                      DiagnosisOptions options) {
        return new DiagnosisContext(locks, gcEvents, probeEvents, threadDumps, traceSpans,
                threads, classes, methods, stacks,
                splitProbes == null ? new boolean[0] : splitProbes, durationNanos, options);
    }

    /**
     * Extracts split-probe flags from snapshot metadata.
     *
     * <p>A split probe (such as the HTTP server probe) marks request-level boundaries under which
     * nested JDBC queries execute. N+1 detection relies on split probes when trace spans are absent.
     *
     * <p>Stored in {@code META} under {@code probe.<id>.split}, matching {@code ProbeApi}.
     */
    static boolean[] splitProbesOf(Map<String, String> meta) {
        int max = -1;
        for (String key : meta.keySet()) {
            int id = probeIdOf(key);
            if (id > max) {
                max = id;
            }
        }
        // Probe IDs come from untrusted snapshot metadata: an entry like probe.2000000000.split
        // would otherwise allocate 2 GB, and probe.2147483647.name would overflow max + 1 to a
        // negative array size. Cap at MAX_PROBE_ID (4095) and ignore out-of-range IDs.
        max = Math.min(max, MAX_PROBE_ID);
        boolean[] splits = new boolean[max + 1];
        for (int i = 0; i <= max; i++) {
            splits[i] = "true".equals(meta.get("probe." + i + ".split"));
        }
        return splits;
    }

    /** Parses {@code <id>} from {@code probe.<id>.<field>}, or returns -1 if unmatched. */
    private static int probeIdOf(String key) {
        if (!key.startsWith("probe.")) {
            return -1;
        }
        int dot = key.indexOf('.', "probe.".length());
        if (dot < 0) {
            return -1;
        }
        try {
            return Integer.parseInt(key.substring("probe.".length(), dot));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Fallback when metadata omits recording duration: latest end timestamp across event streams. */
    private static long latestEventNanos(Locks locks, GcEventCursor gc, ProbeEventCursor probes) {
        long latest = 0;
        for (int i = 0; i < locks.count(); i++) {
            latest = Math.max(latest, locks.timeAt(i) + locks.durationAt(i));
        }
        gc.reset();
        while (gc.next()) {
            latest = Math.max(latest, gc.timeNanos() + gc.durationNanos());
        }
        gc.reset();
        for (int i = 0; i < probes.count(); i++) {
            latest = Math.max(latest, probes.timeAt(i) + probes.durationAt(i));
        }
        return latest;
    }

    public Locks locks() {
        return locks;
    }

    public GcEventCursor gcEvents() {
        return gcEvents;
    }

    public ProbeEventCursor probeEvents() {
        return probeEvents;
    }

    public ThreadDumps threadDumps() {
        return threadDumps;
    }

    public TraceSpanCursor traceSpans() {
        return traceSpans;
    }

    public ThreadTable threads() {
        return threads;
    }

    public StackTree stacks() {
        return stacks;
    }

    public MethodTable methods() {
        return methods;
    }

    public DiagnosisOptions options() {
        return options;
    }

    /** Total recording duration in nanoseconds. */
    public long durationNanos() {
        return durationNanos;
    }

    /** Predicate returning whether a probe ID is configured as a request-splitting probe. */
    public IntPredicate splitProbe() {
        boolean[] splits = splitProbes;
        return id -> id >= 0 && id < splits.length && splits[id];
    }

    /** Returns whether at least one split probe is present; without one (or traces), N+1 cannot be bounded. */
    public boolean hasSplitProbe() {
        for (boolean split : splitProbes) {
            if (split) {
                return true;
            }
        }
        return false;
    }

    /** Resolves a displayable thread name, never returning null. */
    public String threadName(int threadId) {
        if (threadId < 0 || threadId >= threads.size()) {
            return "Thread#" + threadId;
        }
        String name = threads.name(threadId);
        return name == null || name.isEmpty() ? "Thread#" + threadId : name;
    }

    /** Resolves a human-readable Java class name (e.g. {@code java.lang.Object}). */
    public String className(int classId) {
        if (classes == null || classId < 0 || classId >= classes.size()) {
            return "UnknownClass#" + classId;
        }
        String name = classes.name(classId);
        if (name == null || name.isEmpty()) {
            return "UnknownClass#" + classId;
        }
        return io.vlinx.profiler.engine.objectset.ClassNames.pretty(name);
    }

    /** Returns the top-of-stack method display name (e.g. {@code com.example.Foo.bar()}), or empty if absent. */
    public String stackTop(int stackId) {
        if (stacks == null || stackId < 0 || stackId >= stacks.nodeCount()) {
            return "";
        }
        int method = stacks.topMethod(stackId);
        if (method < 0 || methods == null || method >= methods.size()) {
            return "";
        }
        return methods.displayName(method);
    }

    /**
     * Finds a method ID in the method table, or returns -1 if absent.
     *
     * @param jvmClassName JVM internal class name, e.g. {@code java/util/concurrent/ThreadPoolExecutor}
     */
    public int findMethod(String jvmClassName, String methodName) {
        if (methods == null) {
            return -1;
        }
        for (int i = 0, n = methods.size(); i < n; i++) {
            if (methodName.equals(methods.methodName(i))
                    && jvmClassName.equals(methods.className(i))) {
                return i;
            }
        }
        return -1;
    }

    /** Returns true if the stack rooted at {@code stackId} contains {@code methodId} (false when {@code methodId < 0}). */
    public boolean stackContains(int stackId, int methodId) {
        if (methodId < 0 || stacks == null || stackId < 0 || stackId >= stacks.nodeCount()) {
            return false;
        }
        return stacks.containsMethod(stackId, methodId);
    }
}
