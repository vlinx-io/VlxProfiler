package io.vlinx.profiler.boot;

/**
 * Bootstrap-visible entry points invoked by bytecode injected into JDK classes.
 *
 * <p>This class is loaded by the <b>bootstrap class loader</b>. Because JDK classes
 * (such as {@code java.io.FileInputStream}) are also loaded by the bootstrap class loader,
 * injected static calls to this class resolve cleanly; referencing the agent-side
 * {@code ProbeRuntime} directly would fail with {@link NoClassDefFoundError} at runtime.
 *
 * <h2>Minimal Responsibility</h2>
 *
 * <p>This class checks only whether recording is active and whether a sink is installed,
 * then forwards calls unchanged to {@link BootProbeSink}. Nesting depth tracking,
 * rate limiting, payload normalization, and event emission are all handled by the
 * single implementation on the agent side.
 *
 * <p>Keeping all state and throttling on the agent side avoids duplicating logic in a
 * JAR that cannot reference agent classes -- avoiding silent divergence at the cost of
 * one virtual interface dispatch on the hot path.
 *
 * <h2>Forbidden Instrumentation Targets</h2>
 *
 * <p>Instrumenting methods used by the re-entrancy guard itself ({@code ThreadLocal.get},
 * {@code AtomicLong.incrementAndGet}) causes infinite recursion that pins a CPU core
 * indefinitely without producing any log output.
 *
 * <p>The agent-side {@code BootstrapWhitelist} enforces a hardcoded method-level allowlist
 * along with an immutable denylist verified during static initialization.
 *
 * <h2>Hot-Path Invariants</h2>
 *
 * <p>Like the agent-side {@code ProbeRuntime}: never throw exceptions, never allocate
 * objects on the fast path, and never acquire locks. Instrumented methods such as
 * {@code FileInputStream.read} may execute hundreds of thousands of times per second.
 */
public final class BootProbeRuntime {

    /**
     * Master recording switch.
     *
     * <p>When disabled, every probe hook reduces to a volatile boolean check and return
     * that the JIT compiler can fold away. Bootstrap instrumentation is irreversible
     * ({@code appendToBootstrapClassLoaderSearch} cannot be unloaded), so stopping
     * collection relies on clearing this flag.
     */
    private static volatile boolean recording;

    /**
     * Target sink registered reflectively during agent startup; {@code null} until then.
     *
     * <p>Calls return immediately when {@code sink} is {@code null}. Core JDK classes are
     * loaded before {@code premain} runs, so instrumented methods can execute briefly
     * between bytecode transformation and sink registration.
     */
    private static volatile BootProbeSink sink;

    private static volatile boolean classLoadingRecording;
    private static final ThreadLocal<boolean[]> CLASS_LOAD_GUARD =
            ThreadLocal.withInitial(() -> new boolean[1]);

    public static void setClassLoadingRecording(boolean on) {
        // Eagerly initialize the guard and its ThreadLocal backing slot before ClassLoader bytecode is transformed.
        CLASS_LOAD_GUARD.get();
        classLoadingRecording = on;
    }

    public static boolean isClassLoadingRecording() { return classLoadingRecording; }

    public static long onClassLoadEnter(Object loader, String name, boolean cached) {
        if (!classLoadingRecording || sink == null || name == null
                || name.startsWith("io.vlinx.profiler.")) return 0;
        boolean[] guard = null;
        boolean entered = false;
        try {
            guard = CLASS_LOAD_GUARD.get();
            if (guard[0]) return 0;
            guard[0] = true;
            entered = true;
            return sink.onClassLoadEnter(loader, name, cached);
        } catch (Throwable ignored) {
            return 0;
        } finally {
            if (entered) guard[0] = false;
        }
    }

    public static void onClassLoadExit(long token, Class<?> result, Throwable error) {
        // Always pair exit events when token != 0 even if classLoadingRecording was turned off mid-load, preventing leaked active stacks.
        if (token == 0 || sink == null) return;
        boolean[] guard = null;
        boolean entered = false;
        try {
            guard = CLASS_LOAD_GUARD.get();
            if (guard[0]) return;
            guard[0] = true;
            entered = true;
            sink.onClassLoadExit(token, result, error);
        } catch (Throwable ignored) {
            // Probe failures must never interfere with class definition or mask the original exception.
        } finally {
            if (entered) guard[0] = false;
        }
    }

    private BootProbeRuntime() {
    }

    /** Installs the agent-side sink. Uses an interface defined in this JAR so the bootstrap loader can resolve the signature. */
    public static void setSink(BootProbeSink replacement) {
        sink = replacement;
    }

    public static void setRecording(boolean on) {
        recording = on;
    }

    public static boolean isRecording() {
        return recording;
    }

    /** Returns whether a sink has been registered; used by agent self-checks outside the hot path. */
    public static boolean hasSink() {
        return sink != null;
    }

    /** Returns the defining class loader ({@code null} confirms placement on the bootstrap class loader). */
    public static ClassLoader loadedBy() {
        return BootProbeRuntime.class.getClassLoader();
    }

    public static long onEnter(int probeId, int eventType, String payload) {
        if (!recording) {
            return 0L;
        }
        BootProbeSink s = sink;
        if (s == null) {
            return 0L;
        }
        try {
            return s.onEnter(probeId, eventType, payload);
        } catch (Throwable ignored) {
            // Swallow all throwables so profiler bugs never propagate into application call stacks such as FileInputStream.read.
            return 0L;
        }
    }

    public static long onEnterObject(int probeId, int eventType, Object source) {
        if (!recording) {
            return 0L;
        }
        BootProbeSink s = sink;
        if (s == null) {
            return 0L;
        }
        try {
            return s.onEnterObject(probeId, eventType, source);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public static long onEnterAttached(int probeId, int eventType, Object receiver) {
        if (!recording) {
            return 0L;
        }
        BootProbeSink s = sink;
        if (s == null) {
            return 0L;
        }
        try {
            return s.onEnterAttached(probeId, eventType, receiver);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /**
     * Method exit hook.
     *
     * <p>Forwards to the sink even when {@code token == 0}: {@code onEnter} still increments
     * the per-thread nesting depth when an event is sampled out, so {@code onExit} must allow
     * the agent side to decrement it; otherwise depth would grow monotonically and drop all
     * subsequent probe events as apparent re-entrancy.
     */
    public static void onExit(int probeId, int eventType, long token, boolean threw) {
        if (!recording) {
            return;
        }
        BootProbeSink s = sink;
        if (s == null) {
            return;
        }
        try {
            s.onExit(probeId, eventType, token, threw);
        } catch (Throwable ignored) {
            // Never propagate exceptions into instrumented JDK callers.
        }
    }

    public static void onAttachPayload(int probeId, Object target, String payload) {
        if (!recording) {
            return;
        }
        BootProbeSink s = sink;
        if (s == null) {
            return;
        }
        try {
            s.onAttachPayload(probeId, target, payload);
        } catch (Throwable ignored) {
            // Never propagate exceptions into instrumented JDK callers.
        }
    }

    public static void onAttachPayloadObject(int probeId, Object target, Object first,
                                             Object second) {
        if (!recording) {
            return;
        }
        BootProbeSink s = sink;
        if (s == null) {
            return;
        }
        try {
            s.onAttachPayloadObject(probeId, target, first, second);
        } catch (Throwable ignored) {
            // Never propagate exceptions into instrumented JDK callers.
        }
    }

    // Constants referenced by the agent-side bytecode instrumenter; keep synchronized when renaming.
    // Method descriptors match ProbeRuntime on the agent side so the same instrumentation emitter can target either owner.
    public static final String INTERNAL_NAME = "io/vlinx/profiler/boot/BootProbeRuntime";
    public static final String CLASS_NAME = "io.vlinx.profiler.boot.BootProbeRuntime";
    public static final String SINK_CLASS_NAME = "io.vlinx.profiler.boot.BootProbeSink";
}
