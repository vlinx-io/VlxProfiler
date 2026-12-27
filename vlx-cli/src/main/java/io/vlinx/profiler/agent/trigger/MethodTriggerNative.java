package io.vlinx.profiler.agent.trigger;

/**
 * Companion copy of the native agent JNI bridge, packaged solely for {@code vlx control}
 * to inject into a target JVM.
 *
 * <p><b>The package name and class name must match the copy in {@code vlx-agent-java}
 * character for character.</b> JNI resolves native methods by mangled symbol name
 * derived from the package and class name:
 * {@code Java_io_vlinx_profiler_agent_trigger_MethodTriggerNative_nativeFireMethodTrigger}.
 * That symbol lives in {@code libvlxagent}; changing the package name breaks symbol
 * resolution and fails immediately with {@link UnsatisfiedLinkError}.
 *
 * <p><b>Why keep a separate copy:</b> A target process may have loaded only the native
 * agent ({@code -agentpath}) without the Java agent ({@code -javaagent}). Such a process
 * does not have this class loaded, leaving injected control code with nothing to call.
 * Bundling this class in the injected JAR allows control commands to work under both
 * attachment modes.
 *
 * <p><b>No class conflict when both copies exist:</b> If the target JVM already loaded
 * {@code vlx-agent}, the class loader resolves the existing class first and this copy
 * remains unused. Public method signatures must therefore stay identical; only the three
 * methods required by {@code vlx control} are included here with matching signatures.
 *
 * <p>This package does not belong to {@code vlx-cli} itself; it exists here only so the
 * compiler produces a class file to bundle into the injected JAR. Remove this file if
 * {@code vlx-cli} ever depends directly on {@code vlx-agent-java} to avoid duplicate
 * classes on the classpath.
 */
public final class MethodTriggerNative {

    private MethodTriggerNative() {
    }

    /**
     * Checks whether the native agent is loaded in this JVM.
     *
     * <p><b>Queries the native symbol on every call rather than caching the result like
     * {@code vlx-agent}.</b> The agent copy runs on instrumented hot paths tens of thousands
     * of times per second, whereas this copy runs once per control command where an uncached
     * call is negligible.
     *
     * <p>Caching here would also latch stale failures: once {@code vlx control} injects this
     * class into a target JVM, it stays loaded for the lifetime of that process. If a control
     * command runs before the native agent is attached and caches "not available", subsequent
     * commands after attaching the agent would permanently report that no vlx agent is present.
     */
    public static boolean isAvailable() {
        try {
            return nativeMethodTriggerCount() >= 0;
        } catch (Throwable t) {
            // Native agent is not loaded in the target process.
            return false;
        }
    }

    /** Returns the number of configured method triggers. */
    public static int count() {
        try {
            return nativeMethodTriggerCount();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Returns the target method specification for trigger {@code index}, e.g. {@code com.example.Foo.bar}. */
    public static String methodOf(int index) {
        try {
            String spec = nativeMethodTriggerMethod(index);
            return spec == null ? "" : spec;
        } catch (Throwable t) {
            return "";
        }
    }

    /** Fires a method trigger; {@code description} is logged verbatim in the target process. */
    public static void fire(int index, String description) {
        try {
            nativeFireMethodTrigger(index, description);
        } catch (Throwable t) {
            // Trigger failures must never disrupt the profiled application.
        }
    }

    private static native int nativeMethodTriggerCount();

    private static native String nativeMethodTriggerMethod(int index);

    private static native void nativeFireMethodTrigger(int index, String description);
}
