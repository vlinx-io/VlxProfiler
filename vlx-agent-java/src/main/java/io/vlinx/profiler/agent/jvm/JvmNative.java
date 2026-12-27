package io.vlinx.profiler.agent.jvm;

/**
 * JNI bridge for forwarding JVM-level runtime details (such as JMX GC collector metadata) to
 * {@code libvlxagent}.
 *
 * <p>JVMTI GC start/finish callbacks execute inside restricted VM contexts where only
 * safe-for-GC-callback JVMTI functions are permitted, preventing direct queries for collector
 * names, GC causes, and heap pool occupancy. Java-side {@code GarbageCollectorMXBean}
 * notifications report those details through this bridge.
 *
 * <p>When {@code -javaagent} is loaded without {@code -agentpath}, the native symbols are absent
 * and all methods degrade cleanly to no-ops.
 */
public final class JvmNative {

    private static final boolean AVAILABLE = probe();

    private JvmNative() {
    }

    private static boolean probe() {
        try {
            nativeNowNanos();
            return true;
        } catch (Throwable t) {
            // UnsatisfiedLinkError is expected when running without the native agent loaded.
            return false;
        }
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    /**
     * Returns the current timestamp on the native agent's monotonic snapshot timeline, used to
     * align JMX {@code RuntimeMXBean} uptime timestamps with native GC pause events.
     */
    public static long nowNanos() {
        if (!AVAILABLE) {
            return 0;
        }
        try {
            return nativeNowNanos();
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * Reports metadata for a completed GC cycle to be paired by timestamp with the native JVMTI
     * pause record when writing a snapshot.
     *
     * @param startNanos    GC start timestamp converted onto the native timeline
     * @param durationNanos collector-reported GC duration in nanoseconds
     * @param full          whether this collection was a major/full GC
     */
    public static void recordGcDetail(String collectorName, String cause, long startNanos,
                                      long durationNanos, long heapUsedBefore,
                                      long heapUsedAfter, boolean full) {
        if (!AVAILABLE) {
            return;
        }
        try {
            nativeRecordGcDetail(collectorName, cause, startNanos, durationNanos,
                    heapUsedBefore, heapUsedAfter, full);
        } catch (Throwable ignored) {
            // Never let missing GC metadata disrupt the profiled application.
        }
    }

    private static native long nativeNowNanos();

    private static native void nativeRecordGcDetail(String collectorName, String cause,
                                                    long startNanos, long durationNanos,
                                                    long heapUsedBefore, long heapUsedAfter,
                                                    boolean full);
}
