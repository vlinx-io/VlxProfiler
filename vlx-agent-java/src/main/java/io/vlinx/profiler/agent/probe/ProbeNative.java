package io.vlinx.profiler.agent.probe;

/**
 * JNI bridge to the native profiler agent ({@code vlx-agent-native/src/probe_bridge.cpp}).
 *
 * <p>The native library {@code libvlxagent} is loaded via {@code -agentpath} rather than
 * {@code System.loadLibrary}; the JVM searches attached JVMTI agent libraries when resolving
 * {@code native} methods (the same mechanism used by async-profiler).
 *
 * <p>Because {@code -javaagent} may be attached without {@code -agentpath}, class initialization
 * probes availability once and sets {@link #AVAILABLE} to {@code false} on
 * {@link UnsatisfiedLinkError}, allowing the target process to run normally without a native sink.
 */
public final class ProbeNative {

    /** Whether the native agent is loaded and its probe recording subsystem is active. */
    private static final boolean AVAILABLE = probe();

    /** Configured probe event stack capture depth (for diagnostic logging; enforced on the native side). */
    private static final int STACK_DEPTH = AVAILABLE ? safeStackDepth() : 0;

    private ProbeNative() {
    }

    private static boolean probe() {
        try {
            return nativeAvailable();
        } catch (Throwable t) {
            // UnsatisfiedLinkError is expected when running with -javaagent alone.
            return false;
        }
    }

    private static int safeStackDepth() {
        try {
            return nativeStackDepth();
        } catch (Throwable t) {
            return 0;
        }
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static int stackDepth() {
        return STACK_DEPTH;
    }

    /**
     * Registers a probe's Java-assigned numeric ID and metadata with the native agent.
     *
     * <p>Java's {@link ProbeRegistry} is the sole source of truth for probe IDs so event records
     * and {@code META} probe headers never drift out of sync.
     */
    public static void registerProbe(int probeId, String name, String displayName,
                                     boolean isSplit) {
        if (!AVAILABLE) {
            return;
        }
        try {
            nativeRegisterProbe(probeId, name, displayName, isSplit);
        } catch (Throwable ignored) {
            // Registration failure only affects UI labels and must never disrupt the target app.
        }
    }

    /**
     * Interns a normalized payload string in the native string pool and returns its ID
     * (deduplicated on the native side).
     *
     * <p>Cold path: invoked only once per distinct template and cached in {@link ProbePayloadCache},
     * since crossing JNI with a string costs ~90 ns compared to ~6 ns for recording an event.
     */
    static int internPayload(String payload) {
        if (!AVAILABLE || payload == null) {
            return 0;
        }
        try {
            return nativeInternPayload(payload);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Attaches one raw unnormalized example string to a normalized template ID (only the first
     * sample per template is retained on the native side).
     *
     * <p>Templates group slow operations (e.g. {@code where id = ?}), while the sample preserves
     * one concrete example without flooding the snapshot with hundreds of thousands of raw strings.
     */
    static void noteTemplateSample(int templateId, String rawExample) {
        if (!AVAILABLE || rawExample == null) {
            return;
        }
        try {
            nativeNoteTemplateSample(templateId, rawExample);
        } catch (Throwable ignored) {
            // Sample capture is best-effort and does not affect template aggregation.
        }
    }

    /**
     * Registers an opened Control Object, returning the native tracking ID (or 0 if unavailable,
     * not recording, or at capacity).
     */
    static long controlOpen(int probeId, String description) {
        if (!AVAILABLE) {
            return 0;
        }
        try {
            return nativeControlOpen(probeId, description);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Marks a tracked Control Object as closed (no-op if {@code id <= 0}). */
    static void controlClose(long id) {
        if (!AVAILABLE || id <= 0) {
            return;
        }
        try {
            nativeControlClose(id);
        } catch (Throwable ignored) {
            // Failure only affects leak detection accounting and must never affect application code.
        }
    }

    /**
     * Hot path: records a single probe event passing primitive arguments only.
     *
     * <p>Intentionally omits a {@code try-catch} wrapper here to avoid hindering JIT inlining;
     * exception containment lives in {@link ProbeRuntime} at the instrumentation entry points.
     */
    static void record(int probeId, int flags, int payloadIdx, int splitIdx, long durationNanos) {
        nativeRecord(probeId, flags, payloadIdx, splitIdx, durationNanos);
    }

    private static native boolean nativeAvailable();

    private static native int nativeStackDepth();

    private static native void nativeRegisterProbe(int probeId, String name, String displayName,
                                                   boolean isSplit);

    private static native int nativeInternPayload(String payload);

    private static native void nativeNoteTemplateSample(int templateId, String rawExample);

    /** Reports the number of events dropped by rate-limiting for {@code probeId} into snapshot {@code META}. */
    public static void noteThrottled(int probeId, long count) {
        if (!AVAILABLE || count <= 0) {
            return;
        }
        try {
            nativeNoteThrottled(probeId, count);
        } catch (Throwable ignored) {
            // Best-effort counter update.
        }
    }

    private static native void nativeNoteThrottled(int probeId, long count);

    /**
     * Records a custom statistic entry under {@code probe.<probeId>.<key>} in snapshot {@code META}
     * (such as custom-probe markers and measured payload resolution overhead).
     */
    public static void noteProbeStat(int probeId, String key, String value) {
        if (!AVAILABLE || key == null || value == null) {
            return;
        }
        try {
            nativeNoteProbeStat(probeId, key, value);
        } catch (Throwable ignored) {
            // Best-effort diagnostic metadata.
        }
    }

    private static native void nativeNoteProbeStat(int probeId, String key, String value);

    private static native long nativeControlOpen(int probeId, String description);

    private static native void nativeControlClose(long id);

    private static native void nativeRecord(int probeId, int flags, int payloadIdx, int splitIdx,
                                            long durationNanos);
}
