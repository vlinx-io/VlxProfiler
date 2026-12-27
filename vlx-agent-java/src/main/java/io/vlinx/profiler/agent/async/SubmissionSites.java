package io.vlinx.profiler.agent.async;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Registry of method call signatures recognized as cross-thread task submission sites.
 *
 * <p>Defines the exact coverage boundary for {@link AsyncMode#CALLSITE}: submission methods
 * not listed here are not intercepted. Each entry is curated manually to ensure wrapping or
 * capturing the task argument preserves target API semantics.
 *
 * <h2>Matching by Method Name and Descriptor</h2>
 *
 * <p>{@code INVOKEINTERFACE} / {@code INVOKEVIRTUAL} instructions encode the static declared
 * type of the receiver variable (e.g., {@code Executor}, {@code ExecutorService}, or
 * {@code ThreadPoolExecutor}). Matching by {@code name + descriptor} handles all subtypes
 * uniformly, while {@link #isKnownOwner(String)} restricts receivers to known concurrency
 * and UI scheduling packages so application-defined methods with names like
 * {@code execute(Runnable)} are not wrapped unexpectedly.
 */
final class SubmissionSites {

    /** Wrapping strategy applied to the target argument at a matched call site. */
    enum Wrap {
        RUNNABLE("wrapRunnable", "(Ljava/lang/Runnable;)Ljava/lang/Runnable;"),
        CALLABLE("wrapCallable",
                "(Ljava/util/concurrent/Callable;)Ljava/util/concurrent/Callable;"),
        SUPPLIER("wrapSupplier",
                "(Ljava/util/function/Supplier;)Ljava/util/function/Supplier;"),
        EXECUTOR("wrapExecutor",
                "(Ljava/util/concurrent/Executor;)Ljava/util/concurrent/Executor;"),
        /**
         * Wraps dispatched coroutine blocks to carry submission context while leaving
         * actual suspension duration measurement to continuation lifecycle hooks.
         */
        COROUTINE("wrapCoroutineTask", "(Ljava/lang/Runnable;)Ljava/lang/Runnable;"),
        /**
         * Records context on the task instance via {@code remember} without replacing the
         * argument reference on the stack.
         *
         * <p>Required for {@code java.util.Timer}, which accepts the abstract class
         * {@code TimerTask}: replacing the instance with a wrapper subclass would break
         * {@code TimerTask.cancel()} invoked by application code on the original reference.
         * Context restoration is paired in {@link AsyncTaskTransformer#forTimerTasks()}.
         */
        CAPTURE("remember", "(Ljava/lang/Object;)V");

        final String method;
        final String descriptor;

        Wrap(String method, String descriptor) {
            this.method = method;
            this.descriptor = descriptor;
        }
    }

    /** Matched call-site specification: 0-based parameter index and wrapping strategy. */
    static final class Site {
        final int argIndex;
        final Wrap wrap;

        Site(int argIndex, Wrap wrap) {
            this.argIndex = argIndex;
            this.wrap = wrap;
        }
    }

    private static final Map<String, Site> SITES = build();

    private SubmissionSites() {
    }

    private static Map<String, Site> build() {
        Map<String, Site> m = new LinkedHashMap<>();

        // ---- Executor / ExecutorService ----
        put(m, "execute", "(Ljava/lang/Runnable;)V", 0, Wrap.RUNNABLE);
        put(m, "submit", "(Ljava/lang/Runnable;)Ljava/util/concurrent/Future;",
                0, Wrap.RUNNABLE);
        put(m, "submit", "(Ljava/util/concurrent/Callable;)Ljava/util/concurrent/Future;",
                0, Wrap.CALLABLE);
        // Second parameter is the result value; task is at index 0 (spilled via local slots).
        put(m, "submit", "(Ljava/lang/Runnable;Ljava/lang/Object;)Ljava/util/concurrent/Future;",
                0, Wrap.RUNNABLE);

        // ---- ScheduledExecutorService ----
        // Wide long delay arguments occupy two stack slots and are spilled to locals before wrapping.
        put(m, "schedule",
                "(Ljava/lang/Runnable;JLjava/util/concurrent/TimeUnit;)"
                        + "Ljava/util/concurrent/ScheduledFuture;", 0, Wrap.RUNNABLE);
        put(m, "schedule",
                "(Ljava/util/concurrent/Callable;JLjava/util/concurrent/TimeUnit;)"
                        + "Ljava/util/concurrent/ScheduledFuture;", 0, Wrap.CALLABLE);
        put(m, "scheduleAtFixedRate",
                "(Ljava/lang/Runnable;JJLjava/util/concurrent/TimeUnit;)"
                        + "Ljava/util/concurrent/ScheduledFuture;", 0, Wrap.RUNNABLE);
        put(m, "scheduleWithFixedDelay",
                "(Ljava/lang/Runnable;JJLjava/util/concurrent/TimeUnit;)"
                        + "Ljava/util/concurrent/ScheduledFuture;", 0, Wrap.RUNNABLE);

        // ---- CompletableFuture entry points without explicit Executor ----
        put(m, "runAsync", "(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;",
                0, Wrap.RUNNABLE);
        put(m, "supplyAsync",
                "(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;",
                0, Wrap.SUPPLIER);

        // ---- Thread & Virtual Thread builders ----
        put(m, "<init>", "(Ljava/lang/Runnable;)V", 0, Wrap.RUNNABLE);
        put(m, "<init>", "(Ljava/lang/Runnable;Ljava/lang/String;)V", 0, Wrap.RUNNABLE);
        put(m, "<init>", "(Ljava/lang/ThreadGroup;Ljava/lang/Runnable;)V", 1, Wrap.RUNNABLE);
        put(m, "<init>", "(Ljava/lang/ThreadGroup;Ljava/lang/Runnable;Ljava/lang/String;)V",
                1, Wrap.RUNNABLE);
        // Virtual threads: Thread.ofVirtual().start(task) / unstarted(task)
        put(m, "start", "(Ljava/lang/Runnable;)Ljava/lang/Thread;", 0, Wrap.RUNNABLE);
        put(m, "unstarted", "(Ljava/lang/Runnable;)Ljava/lang/Thread;", 0, Wrap.RUNNABLE);

        // ---- GUI event dispatch queues (AWT, Swing, SWT) ----
        put(m, "invokeLater", "(Ljava/lang/Runnable;)V", 0, Wrap.RUNNABLE);
        put(m, "invokeAndWait", "(Ljava/lang/Runnable;)V", 0, Wrap.RUNNABLE);
        put(m, "asyncExec", "(Ljava/lang/Runnable;)V", 0, Wrap.RUNNABLE);
        put(m, "syncExec", "(Ljava/lang/Runnable;)V", 0, Wrap.RUNNABLE);

        // ---- java.util.Timer (capture context without replacing TimerTask reference) ----
        put(m, "schedule", "(Ljava/util/TimerTask;J)V", 0, Wrap.CAPTURE);
        put(m, "schedule", "(Ljava/util/TimerTask;JJ)V", 0, Wrap.CAPTURE);
        put(m, "schedule", "(Ljava/util/TimerTask;Ljava/util/Date;)V", 0, Wrap.CAPTURE);
        put(m, "schedule", "(Ljava/util/TimerTask;Ljava/util/Date;J)V", 0, Wrap.CAPTURE);
        put(m, "scheduleAtFixedRate", "(Ljava/util/TimerTask;JJ)V", 0, Wrap.CAPTURE);
        put(m, "scheduleAtFixedRate", "(Ljava/util/TimerTask;Ljava/util/Date;J)V",
                0, Wrap.CAPTURE);

        // ---- Kotlin CoroutineDispatcher ----
        // Rewritten inside kotlinx-coroutines classes on the application classpath; carries
        // active submission context, while CoroutineLifecycleTransformer restores continuation
        // context across suspension resumptions from context-free timer threads.
        put(m, "dispatch", "(Lkotlin/coroutines/CoroutineContext;Ljava/lang/Runnable;)V",
                1, Wrap.COROUTINE);
        put(m, "dispatchYield", "(Lkotlin/coroutines/CoroutineContext;Ljava/lang/Runnable;)V",
                1, Wrap.COROUTINE);

        return m;
    }

    private static void put(Map<String, Site> m, String name, String descriptor,
                            int argIndex, Wrap wrap) {
        m.put(name + descriptor, new Site(argIndex, wrap));
    }

    /**
     * Matches a method invocation against known submission sites.
     *
     * @return the matching {@link Site}, or {@code null} if not a recognized submission call
     */
    static Site match(String owner, String name, String descriptor) {
        if (!isKnownOwner(owner)) {
            return null;
        }
        Site site = SITES.get(name + descriptor);
        if (site != null) {
            return site;
        }
        // Fallback rule: wrap any trailing Executor parameter on java.util.concurrent methods,
        // covering CompletableFuture.*Async(fn, executor) overloads uniformly.
        if (owner.startsWith("java/util/concurrent/") && lastParamIsExecutor(descriptor)) {
            return new Site(countArgs(descriptor) - 1, Wrap.EXECUTOR);
        }
        return null;
    }

    private static final String EXECUTOR_PARAM = "Ljava/util/concurrent/Executor;";

    /** Checks whether the last parameter in a method descriptor is {@code java.util.concurrent.Executor}. */
    static boolean lastParamIsExecutor(String descriptor) {
        int end = descriptor.indexOf(')');
        return end >= EXECUTOR_PARAM.length()
                && descriptor.startsWith(EXECUTOR_PARAM, end - EXECUTOR_PARAM.length());
    }

    /** Checks whether the invocation owner belongs to a recognized scheduling or concurrency package. */
    private static boolean isKnownOwner(String owner) {
        return owner.startsWith("java/util/concurrent/")
                || owner.startsWith("java/lang/Thread")
                // Exact match for Timer so java/util/* collection classes are never matched
                || "java/util/Timer".equals(owner)
                // Spring TaskExecutor and Jakarta/Java EE ManagedExecutorService
                || owner.startsWith("org/springframework/core/task/")
                || owner.startsWith("org/springframework/scheduling/")
                || owner.startsWith("jakarta/enterprise/concurrent/")
                || owner.startsWith("javax/enterprise/concurrent/")
                // GUI event queues (both AWT EventQueue and SwingUtilities must be listed
                // because application call sites invoke SwingUtilities directly)
                || owner.startsWith("java/awt/EventQueue")
                || owner.startsWith("javax/swing/SwingUtilities")
                || owner.startsWith("org/eclipse/swt/widgets/Display")
                // Kotlin coroutines dispatchers
                || owner.startsWith("kotlinx/coroutines/");
    }

    /** Counts the number of parameters in a JVM method descriptor. */
    static int countArgs(String descriptor) {
        int end = descriptor.indexOf(')');
        int count = 0;
        int i = 1;
        while (i < end) {
            char c = descriptor.charAt(i);
            if (c == 'L') {
                i = descriptor.indexOf(';', i) + 1;
            } else if (c == '[') {
                i++;
                continue;
            } else {
                i++;
            }
            count++;
        }
        return count;
    }

    /**
     * Coarse constant-pool byte pre-filter to skip ASM class parsing when no submission
     * method name literal appears anywhere in {@code classfile}.
     *
     * <p>Substrings are deduplicated (e.g., {@code syncExec} also matches {@code asyncExec}).
     */
    static boolean mayContainSubmission(byte[] classfile) {
        return contains(classfile, "execute") || contains(classfile, "submit")
                || contains(classfile, "runAsync") || contains(classfile, "supplyAsync")
                || contains(classfile, "schedule") || contains(classfile, "Async")
                || contains(classfile, "java/lang/Thread")
                || contains(classfile, "invokeLater") || contains(classfile, "invokeAndWait")
                || contains(classfile, "syncExec") || contains(classfile, "dispatch");
    }

    private static boolean contains(byte[] haystack, String needle) {
        int n = needle.length();
        int limit = haystack.length - n;
        outer:
        for (int i = 0; i <= limit; i++) {
            for (int j = 0; j < n; j++) {
                if (haystack[i + j] != (byte) needle.charAt(j)) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
