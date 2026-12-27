package io.vlinx.profiler.agent.async;

/**
 * Strategies for cross-thread request and trace context propagation.
 *
 * <p>Direct instrumentation of {@code ThreadPoolExecutor.execute} is disallowed by
 * {@code BootstrapWhitelist.NEVER} ({@code java/util/concurrent/}) because the agent's own
 * rate limiters and re-entrancy guards rely on {@code AtomicLong}. The alternative modes
 * below trade off coverage against implementation constraints (evaluated against
 * {@code examples/AsyncTraceDemo.java}).
 */
public enum AsyncMode {

    /** Disabled (default). No transformers are registered. */
    OFF("off"),

    /**
     * Rewrites task submission call sites in application classes (e.g.,
     * {@code executor.submit(task)}) to wrap the task with the submitting thread's context.
     *
     * <p>Limitation: only recognizes submission signatures listed in {@link SubmissionSites}.
     */
    CALLSITE("callsite"),

    /**
     * Instruments application {@code Runnable} and {@code Callable} implementation classes
     * directly, capturing context on construction and restoring it around {@code run()} / {@code call()}.
     *
     * <p>Limitation: misses runtime-generated lambda classes ({@code () -> doWork()}) and
     * records construction-time rather than submission-time context.
     */
    TASK("task"),

    /**
     * Propagates context only when a new {@code Thread} inherits from its creator thread.
     *
     * <p>Limitation: broken for thread pools because pooled worker threads retain the context
     * of whichever request first spawned them, misattributing subsequent tasks. Kept only for
     * comparative baseline testing.
     */
    INHERIT("inherit");

    private final String option;

    AsyncMode(String option) {
        this.option = option;
    }

    public String option() {
        return option;
    }

    /** Returns {@code null} for unrecognized values so callers can log an explicit warning. */
    public static AsyncMode parse(String value) {
        if (value == null) {
            return OFF;
        }
        String v = value.trim().toLowerCase(java.util.Locale.ROOT);
        if (v.isEmpty() || "false".equals(v) || "off".equals(v)) {
            return OFF;
        }
        if ("true".equals(v) || "on".equals(v)) {
            return CALLSITE;
        }
        for (AsyncMode mode : values()) {
            if (mode.option.equals(v)) {
                return mode;
            }
        }
        return null;
    }

    /** Formatted list of valid option strings for diagnostic messages. */
    public static String options() {
        StringBuilder sb = new StringBuilder();
        for (AsyncMode mode : values()) {
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(mode.option);
        }
        return sb.toString();
    }
}
