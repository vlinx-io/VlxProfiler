package io.vlinx.profiler.agent.trigger;

/**
 * JNI bridge between Java method-invocation triggers and the native agent.
 *
 * <p>Trigger definitions (conditions, actions, max fire counts, cooldowns) live in the native
 * agent, where metric-based triggers such as heap or CPU thresholds are evaluated by the native
 * polling thread. Method-invocation triggers differ only in where the condition is detected:
 * only Java bytecode instrumentation can observe that a target Java method was called.
 *
 * <p>Accordingly, the native agent exposes the configured target method rules, the Java agent
 * instruments matching methods and notifies native code on entry, and the existing native trigger
 * action engine executes the configured actions (saving snapshots, logging, capturing heap dumps).
 */
public final class MethodTriggerNative {

    private static final boolean AVAILABLE = probe();

    private MethodTriggerNative() {
    }

    private static boolean probe() {
        try {
            return nativeMethodTriggerCount() >= 0;
        } catch (Throwable t) {
            // Expected when running without the native agent loaded; method triggers remain disabled.
            return false;
        }
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    /** Returns the number of configured method triggers, or 0 when none are configured. */
    public static int count() {
        if (!AVAILABLE) {
            return 0;
        }
        try {
            return nativeMethodTriggerCount();
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * Returns the target method specification for trigger {@code index} in the form
     * {@code com.example.Foo.bar}. The method name may be {@code *} to match all methods in the class.
     */
    public static String methodOf(int index) {
        if (!AVAILABLE) {
            return "";
        }
        try {
            String spec = nativeMethodTriggerMethod(index);
            return spec == null ? "" : spec;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Returns whether trigger {@code index} requires method arguments to be captured.
     *
     * <p>Only true when the trigger includes a print-method-call action. When false, instrumentation
     * skips allocating and boxing the {@code Object[]} argument array on every call, avoiding
     * unnecessary overhead for triggers that only save snapshots or capture heap dumps.
     */
    public static boolean wantsArgs(int index) {
        if (!AVAILABLE) {
            return false;
        }
        try {
            return nativeMethodTriggerWantsArgs(index);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Returns whether trigger {@code index} should include {@link String} argument contents when formatting arguments. */
    public static boolean wantsArgValues(int index) {
        if (!AVAILABLE) {
            return false;
        }
        try {
            return nativeMethodTriggerWantsArgValues(index);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Reports a method trigger hit to the native action engine. {@code description} contains the
     * preformatted method name, arguments, and thread name assembled on the Java side.
     *
     * <p>Formatting happens in Java where arguments are directly accessible, avoiding per-argument
     * JNI reflection calls from native code.
     */
    public static void fire(int index, String description) {
        if (!AVAILABLE) {
            return;
        }
        try {
            nativeFireMethodTrigger(index, description);
        } catch (Throwable t) {
            // Never propagate trigger failures into application code; exceptions thrown from
            // injected advice would surface on the application call stack.
        }
    }

    private static native int nativeMethodTriggerCount();

    private static native String nativeMethodTriggerMethod(int index);

    private static native boolean nativeMethodTriggerWantsArgs(int index);

    private static native boolean nativeMethodTriggerWantsArgValues(int index);

    private static native void nativeFireMethodTrigger(int index, String description);
}
