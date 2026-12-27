package io.vlinx.profiler.agent.trace;

/**
 * JNI bridge to the native agent for recording request-tracing spans and metadata statistics.
 *
 * <p>Following the same contract as {@code ProbeNative}: when the JVM runs with {@code -javaagent}
 * alone (without {@code -agentpath}), native methods cannot be linked and would throw
 * {@link UnsatisfiedLinkError}. Class initialization probes availability once and degrades
 * cleanly to a no-op when the native library is absent or incompatible.
 */
public final class TraceNative {

    /**
     * Span record ABI layout version; must match the corresponding C++ constant or all span
     * recording is disabled.
     *
     * <p>Guards against mismatched {@code vlx-agent.jar} and native library builds (for example,
     * when {@code waitNanos} was added as a 9th JNI parameter: JNI resolves symbols by method
     * name without checking parameter arity, which previously read uninitialized stack garbage).
     *
     * <p>Increment on both Java and C++ sides whenever the native span signature changes.
     */
    private static final int SPAN_LAYOUT_VERSION = 2;

    private static final boolean AVAILABLE;
    /** Diagnostic reason when the native bridge is unavailable, or empty when available. */
    private static final String UNAVAILABLE_REASON;

    static {
        String reason = "";
        boolean ok = false;
        try {
            if (!nativeTraceAvailable()) {
                reason = "native agent not loaded (-javaagent attached without -agentpath)";
            } else {
                int nativeVersion = nativeSpanLayoutVersion();
                if (nativeVersion != SPAN_LAYOUT_VERSION) {
                    reason = "agent jar and native library build mismatch: jar span layout version is "
                            + SPAN_LAYOUT_VERSION + ", native span layout version is " + nativeVersion
                            + "; replace both with artifacts from the same build";
                } else {
                    ok = true;
                }
            }
        } catch (Throwable t) {
            // Older native libraries lack nativeSpanLayoutVersion (or native agent is not loaded).
            reason = "agent jar and native library build mismatch: native library is missing "
                    + "span layout version symbol (older than agent jar or not loaded); "
                    + "replace both with artifacts from the same build";
        }
        AVAILABLE = ok;
        UNAVAILABLE_REASON = reason;
    }

    private TraceNative() {
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    /**
     * Returns the diagnostic reason why the native trace sink is unavailable, or {@code ""} when linked.
     *
     * <p>Surfacing ABI version mismatches explains why {@code trace=true} produced zero persisted
     * spans when mismatched build artifacts were deployed together.
     */
    public static String unavailableReason() {
        return UNAVAILABLE_REASON;
    }

    /**
     * Forwards a completed span to the native recorder.
     *
     * <p>Timestamps and native thread IDs are captured on the C++ side against its monotonic clock
     * base and thread registry.
     */
    public static void recordSpan(long traceHi, long traceLo, long spanId, long parentSpanId,
                                  int flags, int kind, int nameIdx, long durationNanos,
                                  long waitNanos) {
        if (!AVAILABLE) {
            return;
        }
        try {
            nativeRecordSpan(traceHi, traceLo, spanId, parentSpanId, flags, kind, nameIdx,
                    durationNanos, waitNanos);
        } catch (Throwable ignored) {
            // Never propagate errors onto application threads.
        }
    }

    /**
     * Writes a trace diagnostic statistic into snapshot META as {@code trace.<key>}.
     *
     * <p>Invoked during shutdown rather than on the hot path.
     */
    public static void noteStat(String key, String value) {
        if (!AVAILABLE || key == null) {
            return;
        }
        try {
            nativeNoteTraceStat(key, value);
        } catch (Throwable ignored) {
            // Swallow unexpected errors.
        }
    }

    private static native void nativeNoteTraceStat(String key, String value);

    private static native boolean nativeTraceAvailable();

    /** Native span ABI layout version; must match {@link #SPAN_LAYOUT_VERSION}. */
    private static native int nativeSpanLayoutVersion();

    private static native void nativeRecordSpan(long traceHi, long traceLo, long spanId,
                                                long parentSpanId, int flags, int kind,
                                                int nameIdx, long durationNanos,
                                                long waitNanos);
}
