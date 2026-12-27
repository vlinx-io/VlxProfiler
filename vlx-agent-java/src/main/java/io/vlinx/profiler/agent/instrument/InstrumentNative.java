package io.vlinx.profiler.agent.instrument;

/**
 * JNI bridge from full method instrumentation mode to the native agent
 * ({@code vlx-agent-native/src/instrument_bridge.cpp}).
 *
 * <p>Intentionally separate from {@code ProbeNative}: probe events record timestamped entries
 * with optional 32-frame native stack traces and per-second rate limiting, whereas method
 * instrumentation aggregates exact call counts and durations directly into a convergent
 * Call Tree without per-event stack walking.
 *
 * <p>When {@code -javaagent} is loaded without {@code -agentpath}, native symbols are absent
 * and {@link UnsatisfiedLinkError} is caught once at class initialization; all bridge calls
 * then short-circuit cleanly.
 */
public final class InstrumentNative {

    /** {@code true} when the native agent is loaded and {@code mode=instrument} is active. */
    private static final boolean AVAILABLE = probe();

    private InstrumentNative() {
    }

    private static boolean probe() {
        try {
            return nativeInstrumentEnabled();
        } catch (Throwable t) {
            // Expected UnsatisfiedLinkError when the native agent is not attached
            return false;
        }
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    /**
     * Reads the {@code instrfilter} rule text configured on the native agent so {@code mode=instrument}
     * and its filter stay configured in a single place.
     */
    public static String filterText() {
        if (!AVAILABLE) {
            return "";
        }
        try {
            String text = nativeInstrumentFilter();
            return text == null ? "" : text;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Interns a method in the native method dictionary at transform time (cold path) and
     * returns the ID baked directly into instrumented bytecode.
     */
    public static int internMethod(String className, String methodName, String signature) {
        if (!AVAILABLE) {
            return -1;
        }
        try {
            return nativeInternMethod(className, methodName, signature);
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Finds or creates a child node in the native shared Call Tree during snapshot drain
     * ({@code parentNodeId == -1} denotes a root frame).
     */
    static int internNode(int parentNodeId, int methodId) {
        if (!AVAILABLE) {
            return -1;
        }
        try {
            return nativeInternNode(parentNodeId, methodId);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Adds aggregated invocation count and total nanoseconds for a thread at a Call Tree node during drain. */
    static void addCall(int nodeId, int threadId, long invocations, long totalNanos) {
        if (!AVAILABLE || nodeId < 0) {
            return;
        }
        try {
            nativeAddCall(nodeId, threadId, invocations, totalNanos);
        } catch (Throwable t) {
            // Isolate per-node drain failures so other threads' data is unaffected
        }
    }

    /** Looks up the current thread's ID in the native thread registry (called once per thread state creation). */
    static int currentThreadId() {
        if (!AVAILABLE) {
            return -1;
        }
        try {
            return nativeCurrentThreadId();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Records an instrumentation diagnostic property under {@code instrument.<key>} in snapshot META. */
    public static void noteStat(String key, String value) {
        if (!AVAILABLE || key == null || value == null) {
            return;
        }
        try {
            nativeNoteStat(key, value);
        } catch (Throwable t) {
            // Non-fatal diagnostic stat loss
        }
    }

    /**
     * Registers a drain callback with the native agent at startup so accumulated Java-side
     * Call Trees are flushed into the snapshot before serialization.
     */
    public static void armDrain() {
        if (!AVAILABLE) {
            return;
        }
        try {
            nativeArmDrain();
        } catch (Throwable t) {
            // Never disrupt the target application if native callback registration fails
        }
    }

    private static native boolean nativeInstrumentEnabled();

    private static native String nativeInstrumentFilter();

    private static native int nativeInternMethod(String className, String methodName,
                                                 String signature);

    private static native int nativeInternNode(int parentNodeId, int methodId);

    private static native void nativeAddCall(int nodeId, int threadId, long invocations,
                                             long totalNanos);

    private static native int nativeCurrentThreadId();

    private static native void nativeNoteStat(String key, String value);

    private static native void nativeArmDrain();
}
