package io.vlinx.profiler.server.live;

import java.util.List;

/**
 * Immutable event value objects received over the live stream and stored in ring buffers.
 *
 * <p>Keeping events immutable lets the frame-ingestion thread and the snapshot-materialization
 * thread safely copy and inspect arrays without per-element locking.
 */
public final class LiveEvents {

    private LiveEvents() {
    }

    /** A single telemetry data point. */
    public static final class Telemetry {
        public final int channel;
        public final long timeNanos;
        public final long value;

        public Telemetry(int channel, long timeNanos, long value) {
            this.channel = channel;
            this.timeNanos = timeNanos;
            this.value = value;
        }
    }

    /** A single CPU sample, matching the field semantics of the snapshot {@code CPU_SAMPLES} section. */
    public static final class CpuSample {
        public final long timeNanos;
        public final int threadId;
        public final int stackId;
        public final int threadState;
        public final long weightNanos;

        public CpuSample(long timeNanos, int threadId, int stackId,
                         int threadState, long weightNanos) {
            this.timeNanos = timeNanos;
            this.threadId = threadId;
            this.stackId = stackId;
            this.threadState = threadState;
            this.weightNanos = weightNanos;
        }
    }

    /**
     * A single allocation sample.
     *
     * <p>{@code scale} indicates how many actual allocations this sample represents under
     * byte-interval sampling; total estimated bytes equal {@code bytes * scale}.
     */
    public static final class AllocSample {
        public final long timeNanos;
        public final int threadId;
        public final int stackId;
        public final int classId;
        public final long bytes;
        public final long scale;
        /** Bit 0: allocated outside TLAB. */
        public final int flags;

        public AllocSample(long timeNanos, int threadId, int stackId, int classId,
                           long bytes, long scale, int flags) {
            this.timeNanos = timeNanos;
            this.threadId = threadId;
            this.stackId = stackId;
            this.classId = classId;
            this.bytes = bytes;
            this.scale = scale;
            this.flags = flags;
        }
    }

    /** A garbage collection pause event. */
    public static final class GcEvent {
        public final long timeNanos;
        public final long durationNanos;
        public final String collectorName;
        public final String cause;
        public final long heapUsedBefore;
        public final long heapUsedAfter;
        public final int flags;

        public GcEvent(long timeNanos, long durationNanos, String collectorName, String cause,
                       long heapUsedBefore, long heapUsedAfter, int flags) {
            this.timeNanos = timeNanos;
            this.durationNanos = durationNanos;
            this.collectorName = collectorName;
            this.cause = cause;
            this.heapUsedBefore = heapUsedBefore;
            this.heapUsedAfter = heapUsedAfter;
            this.flags = flags;
        }
    }

    /** A monitor contention or wait event. */
    public static final class MonitorEvent {
        public final long timeNanos;
        /** 0: blocked entering monitor; 1: waiting on monitor. */
        public final int eventType;
        public final int threadId;
        /** Thread holding the monitor, or -1 if unknown. */
        public final int ownerThreadId;
        public final int monitorClassId;
        /**
         * Monitor identity token, or 0 if not recorded.
         *
         * <p><b>Not a heap snapshot object ID</b>; named to match the snapshot section field.
         */
        public final long monitorObjectId;
        public final long durationNanos;
        public final int stackId;

        public MonitorEvent(long timeNanos, int eventType, int threadId, int ownerThreadId,
                            int monitorClassId, long monitorObjectId, long durationNanos,
                            int stackId) {
            this.timeNanos = timeNanos;
            this.eventType = eventType;
            this.threadId = threadId;
            this.ownerThreadId = ownerThreadId;
            this.monitorClassId = monitorClassId;
            this.monitorObjectId = monitorObjectId;
            this.durationNanos = durationNanos;
            this.stackId = stackId;
        }
    }

    /**
     * A probe event such as a SQL query or HTTP request.
     *
     * <p>{@code payload} carries the literal description string (e.g. normalized SQL) rather than
     * a string-pool index because agent and server string pools are independent.
     */
    public static final class ProbeEvent {
        public final long timeNanos;
        public final int probeId;
        public final int threadId;
        public final int stackId;
        public final long durationNanos;
        public final String payload;
        /** Split context key (e.g. endpoint template), or empty string if none. */
        public final String split;
        public final long controlObjectId;
        public final int flags;

        public ProbeEvent(long timeNanos, int probeId, int threadId, int stackId,
                          long durationNanos, String payload, String split,
                          long controlObjectId, int flags) {
            this.timeNanos = timeNanos;
            this.probeId = probeId;
            this.threadId = threadId;
            this.stackId = stackId;
            this.durationNanos = durationNanos;
            this.payload = payload;
            this.split = split;
            this.controlObjectId = controlObjectId;
            this.flags = flags;
        }
    }

    /** A thread state transition recorded on change rather than periodic polling. */
    public static final class ThreadStateChange {
        public final long timeNanos;
        public final int threadId;
        public final int newState;

        public ThreadStateChange(long timeNanos, int threadId, int newState) {
            this.timeNanos = timeNanos;
            this.threadId = threadId;
            this.newState = newState;
        }
    }

    /**
     * A point-in-time thread dump capturing where every platform thread is parked or blocked.
     *
     * <p>Complements statistical CPU sampling by capturing exact lock ownership and blocked
     * threads at a specific instant, including full deadlocks where zero CPU samples fire.
     */
    public static final class ThreadDump {
        public final long timeNanos;
        /** User-visible label identifying this thread dump. */
        public final String label;
        /** Bit 0: lock ownership details included. */
        public final int flags;
        /**
         * Number of live virtual threads at the time of the dump.
         *
         * <p>Virtual threads are omitted from {@link #entries} because JVMTI
         * {@code GetAllStackTraces} only enumerates platform threads; reporting the count avoids
         * making a virtual-thread-heavy process appear to have only a few dozen threads.
         */
        public final long liveVirtualThreads;
        public final List<ThreadDumpEntry> entries;

        public ThreadDump(long timeNanos, String label, int flags, long liveVirtualThreads,
                          List<ThreadDumpEntry> entries) {
            this.timeNanos = timeNanos;
            this.label = label;
            this.flags = flags;
            this.liveVirtualThreads = liveVirtualThreads;
            this.entries = entries;
        }
    }

    /** A single thread entry within a thread dump. */
    public static final class ThreadDumpEntry {
        public final int threadId;
        public final int stackId;
        public final int state;
        /** Bit 0: daemon thread; bit 1: virtual thread. */
        public final int flags;
        /** Monitor identity being waited on, or 0 if not waiting on a lock. */
        public final long waitObjectId;
        public final int waitClassId;
        /** Owner thread ID of the contended monitor, or -1 if unknown. */
        public final int waitOwnerThreadId;
        /** Monitors currently held by this thread; parallel object-ID and class-ID arrays. */
        public final long[] heldObjectIds;
        public final int[] heldClassIds;

        public ThreadDumpEntry(int threadId, int stackId, int state, int flags,
                               long waitObjectId, int waitClassId, int waitOwnerThreadId,
                               long[] heldObjectIds, int[] heldClassIds) {
            this.threadId = threadId;
            this.stackId = stackId;
            this.state = state;
            this.flags = flags;
            this.waitObjectId = waitObjectId;
            this.waitClassId = waitClassId;
            this.waitOwnerThreadId = waitOwnerThreadId;
            this.heldObjectIds = heldObjectIds;
            this.heldClassIds = heldClassIds;
        }
    }

    /**
     * Asynchronous Java-side GC notification details (collector name, cause, before/after heap).
     *
     * <p>Paired by timestamp with JVMTI {@link GcEvent} pause records, which arrive immediately
     * when a stop-the-world pause ends before Java GC notifications are delivered.
     */
    public static final class GcDetail {
        public final long startNanos;
        public final long durationNanos;
        public final String collectorName;
        public final String cause;
        public final long heapUsedBefore;
        public final long heapUsedAfter;
        public final boolean full;

        public GcDetail(long startNanos, long durationNanos, String collectorName, String cause,
                        long heapUsedBefore, long heapUsedAfter, boolean full) {
            this.startNanos = startNanos;
            this.durationNanos = durationNanos;
            this.collectorName = collectorName;
            this.cause = cause;
            this.heapUsedBefore = heapUsedBefore;
            this.heapUsedAfter = heapUsedAfter;
            this.full = full;
        }
    }

    /** A timeline bookmark. */
    public static final class Bookmark {
        public final long timeNanos;
        public final String name;
        public final int color;
        public final int flags;

        public Bookmark(long timeNanos, String name, int color, int flags) {
            this.timeNanos = timeNanos;
            this.name = name;
            this.color = color;
            this.flags = flags;
        }
    }

    /** A log line forwarded from the agent. */
    public static final class LogLine {
        public final int level;
        public final long timeNanos;
        public final String text;

        public LogLine(int level, long timeNanos, String text) {
            this.level = level;
            this.timeNanos = timeNanos;
            this.text = text;
        }
    }
}
