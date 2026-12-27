package io.vlinx.profiler.agent.async;

import io.vlinx.profiler.agent.probe.ProbeRuntime;
import io.vlinx.profiler.agent.trace.TraceContext;

import java.util.concurrent.Callable;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Propagates active request split and Request Tracing span context from a submitting
 * thread to the worker thread executing an asynchronous task.
 *
 * <h2>Propagated State</h2>
 *
 * <p>Carries two thread-local values: the probe split context ({@code ProbeRuntime} split ID
 * identifying the active endpoint) and the current trace span ({@code TraceContext} trace/span
 * IDs). Without propagation, work executed on background pools appears unattributed to the
 * originating endpoint.
 *
 * <h2>Overhead</h2>
 *
 * <p>Each task submission adds one static call (and one wrapper allocation when a context is
 * active); each execution adds two thread-local reads/writes. Disabled by default so
 * micro-task-heavy workloads pay zero overhead; when off, no bytecode transformers are
 * registered.
 */
public final class AsyncContext {

    private static volatile AsyncMode mode = AsyncMode.OFF;

    /** Total number of submission sites evaluated for wrapping. */
    private static final AtomicLong wrapped = new AtomicLong();
    /** Number of wrapped tasks that actually carried an active request/trace context. */
    private static final AtomicLong carried = new AtomicLong();
    /** Number of task executions that restored a carried context on the worker thread. */
    private static final AtomicLong restored = new AtomicLong();

    private AsyncContext() {
    }

    public static AsyncMode mode() {
        return mode;
    }

    public static void setMode(AsyncMode value) {
        mode = value == null ? AsyncMode.OFF : value;
    }

    public static boolean isOn() {
        return mode != AsyncMode.OFF;
    }

    public static long wrappedCount() {
        return wrapped.get();
    }

    public static long carriedCount() {
        return carried.get();
    }

    public static long restoredCount() {
        return restored.get();
    }

    /** Number of coroutine suspension intervals recorded into span wait time. */
    public static long coroutineWaitCount() {
        return CoroutineLifecycle.waitCount();
    }

    /** Cumulative duration in nanoseconds of recorded coroutine suspension intervals. */
    public static long coroutineWaitNanos() {
        return CoroutineLifecycle.waitNanos();
    }

    public static void reset() {
        wrapped.set(0);
        carried.set(0);
        restored.set(0);
        CoroutineLifecycle.reset();
        TASKS.reset();
    }

    // ---- Entry points invoked by instrumented bytecode (keep synchronized with transformers) ----

    public static final String INTERNAL_NAME = "io/vlinx/profiler/agent/async/AsyncContext";
    public static final String REMEMBER_DESC = "(Ljava/lang/Object;)V";
    public static final String RESUME_DESC = "(Ljava/lang/Object;)J";
    public static final String FINISH_DESC = "(J)V";

    /**
     * Wraps a {@code Runnable} at a submission site, returning the original task without
     * allocating when no request or trace context is active on the current thread.
     */
    public static Runnable wrapRunnable(Runnable task) {
        if (task == null || mode != AsyncMode.CALLSITE) {
            return task;
        }
        if (alreadyWrapped(task) || poolPlumbing(task)) {
            return task;
        }
        try {
            wrapped.incrementAndGet();
            Snapshot snap = Snapshot.capture();
            if (snap == null) {
                return task;
            }
            carried.incrementAndGet();
            return new CarriedRunnable(task, snap);
        } catch (Throwable ignored) {
            return task;
        }
    }

    /** Wraps a {@code Callable} at a submission site. */
    public static Callable<?> wrapCallable(Callable<?> task) {
        if (task == null || mode != AsyncMode.CALLSITE) {
            return task;
        }
        try {
            wrapped.incrementAndGet();
            Snapshot snap = Snapshot.capture();
            if (snap == null) {
                return task;
            }
            carried.incrementAndGet();
            return new CarriedCallable<>(task, snap);
        } catch (Throwable ignored) {
            return task;
        }
    }

    /**
     * Wraps a dynamically typed task argument by dispatching on its runtime type,
     * returning unrecognized objects unchanged.
     */
    public static Object wrapAny(Object task) {
        if (task == null || mode != AsyncMode.CALLSITE) {
            return task;
        }
        if (task instanceof Runnable) {
            return wrapRunnable((Runnable) task);
        }
        if (task instanceof Callable) {
            return wrapCallable((Callable<?>) task);
        }
        return task;
    }

    /**
     * Wraps a {@code Supplier} at a submission site (e.g., {@code CompletableFuture.supplyAsync}).
     */
    public static Supplier<?> wrapSupplier(Supplier<?> task) {
        if (task == null || mode != AsyncMode.CALLSITE) {
            return task;
        }
        try {
            wrapped.incrementAndGet();
            Snapshot snap = Snapshot.capture();
            if (snap == null) {
                return task;
            }
            carried.incrementAndGet();
            return new CarriedSupplier<>(task, snap);
        } catch (Throwable ignored) {
            return task;
        }
    }

    /**
     * Wraps an {@code Executor} at a submission site so every command dispatched through it
     * carries the current context (covering {@code CompletableFuture.*Async(fn, executor)}
     * overloads without needing per-functional-interface wrappers).
     */
    public static java.util.concurrent.Executor wrapExecutor(
            java.util.concurrent.Executor executor) {
        if (executor == null || mode != AsyncMode.CALLSITE) {
            return executor;
        }
        try {
            wrapped.incrementAndGet();
            Snapshot snap = Snapshot.capture();
            if (snap == null) {
                return executor;
            }
            carried.incrementAndGet();
            return new CarriedExecutor(executor, snap);
        } catch (Throwable ignored) {
            return executor;
        }
    }

    /**
     * Checks whether a task has already been wrapped along a chained submission path
     * (e.g., {@code ExecutorCoroutineDispatcher.dispatch} delegating to {@code executor.execute}),
     * avoiding redundant wrapper allocations and nested span stack frames.
     */
    private static boolean alreadyWrapped(Runnable task) {
        return task instanceof CarriedRunnable || task instanceof CoroutineRunnable;
    }

    /**
     * Checks whether a {@code Runnable} is internal {@code java.util.concurrent} pool machinery
     * (such as a lazily spawned thread-pool worker loop).
     *
     * <p>Thread pool workers are created lazily on initial task submission via
     * {@code new Thread(worker)}. Wrapping the worker loop itself would permanently attach the
     * first request's context to that pooled thread for its entire lifetime, contaminating
     * later context-free tasks scheduled on that worker.
     */
    private static boolean poolPlumbing(Runnable task) {
        return task.getClass().getName().startsWith("java.util.concurrent.");
    }

    /**
     * Carries current submission context across a coroutine dispatcher call; actual suspension
     * and resumption intervals are measured by continuation lifecycle hooks.
     */
    public static Runnable wrapCoroutineTask(Runnable block) {
        if (block == null || mode != AsyncMode.CALLSITE) {
            return block;
        }
        if (alreadyWrapped(block) || poolPlumbing(block)) {
            return block;
        }
        try {
            Snapshot snap = Snapshot.capture();
            if (snap == null && !TraceContext.isEnabled()) {
                return block;
            }
            wrapped.incrementAndGet();
            if (snap != null) {
                carried.incrementAndGet();
            }
            return new CoroutineRunnable(block, snap);
        } catch (Throwable ignored) {
            return block;
        }
    }

    /**
     * Associates the current context with a task instance in {@link #TASKS}.
     *
     * <ul>
     *   <li>{@link AsyncMode#TASK}: invoked at the end of application {@code Runnable}/{@code Callable}
     *       constructors to record creation-time context.</li>
     *   <li>{@link AsyncMode#CALLSITE}: invoked at {@code Timer.schedule(task, ...)} call sites
     *       to record submission-time context without replacing the {@code TimerTask} reference.</li>
     * </ul>
     */
    public static void remember(Object task) {
        if (task == null || mode == AsyncMode.OFF || mode == AsyncMode.INHERIT) {
            return;
        }
        try {
            Snapshot snap = Snapshot.capture();
            if (snap == null) {
                return;
            }
            wrapped.incrementAndGet();
            carried.incrementAndGet();
            TASKS.put(task, snap);
        } catch (Throwable ignored) {
            // Never disrupt target application execution
        }
    }

    /**
     * Restores any context previously recorded on {@code task} via {@link #remember(Object)}.
     *
     * <p>Invoked on entry to {@code run()} / {@code call()}. Returns an opaque token to pass
     * to {@link #finish(long)} on exit, or {@code 0} when no context was recorded.
     */
    public static long resume(Object task) {
        if (task == null || mode == AsyncMode.OFF || mode == AsyncMode.INHERIT) {
            return 0;
        }
        try {
            Snapshot snap = TASKS.get(task);
            if (snap == null) {
                return 0;
            }
            return enter(snap);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Restores the previous thread context saved by {@link #resume(Object)} on normal or exceptional exit. */
    public static void finish(long token) {
        if (token == 0) {
            return;
        }
        try {
            leave(token);
        } catch (Throwable ignored) {
            // Never disrupt target application execution
        }
    }

    /**
     * Captured context at task submission time. Holds only primitives and internal profiler
     * wait state so task wrappers never retain application object references.
     */
    static final class Snapshot {
        final int split;
        final long traceHi;
        final long traceLo;
        final long spanId;
        final int traceFlags;
        final TraceContext.WaitState waitState;

        private Snapshot(int split, long traceHi, long traceLo, long spanId, int traceFlags) {
            this.split = split;
            this.traceHi = traceHi;
            this.traceLo = traceLo;
            this.spanId = spanId;
            this.traceFlags = traceFlags;
            this.waitState = TraceContext.currentWaitState();
        }

        /** Returns {@code null} when neither split nor trace context is active on the current thread. */
        static Snapshot capture() {
            int split = ProbeRuntime.captureSplit();
            long hi = TraceContext.currentTraceHi();
            long lo = TraceContext.currentTraceLo();
            if (split == 0 && hi == 0 && lo == 0) {
                return null;
            }
            return new Snapshot(split, hi, lo, TraceContext.currentSpanId(),
                    TraceContext.currentFlags());
        }
    }

    /** Applies {@code snap} to the current thread and packs the prior context into a restore token. */
    static long enter(Snapshot snap) {
        int previous = ProbeRuntime.captureSplit();
        ProbeRuntime.restoreSplit(snap.split);
        boolean pushed = TraceContext.adopt(snap.traceHi, snap.traceLo, snap.spanId,
                snap.traceFlags, snap.waitState);
        restored.incrementAndGet();
        // Bits 0..31 hold the previous split ID; bit 32 indicates whether a trace frame was pushed;
        // bit 33 marks a valid active token.
        return ((long) previous & 0xFFFFFFFFL) | (pushed ? (1L << 32) : 0L) | (1L << 33);
    }

    static void leave(long token) {
        if ((token & (1L << 33)) == 0) {
            return;
        }
        if ((token & (1L << 32)) != 0) {
            TraceContext.abandon();
        }
        ProbeRuntime.restoreSplit((int) (token & 0xFFFFFFFFL));
    }

    /** Context-carrying {@code Runnable} wrapper. */
    static final class CarriedRunnable implements Runnable {
        private final Runnable delegate;
        private final Snapshot snap;

        CarriedRunnable(Runnable delegate, Snapshot snap) {
            this.delegate = delegate;
            this.snap = snap;
        }

        @Override
        public void run() {
            long token = 0;
            try {
                token = enter(snap);
            } catch (Throwable ignored) {
                // Run the delegate even if context restoration fails
            }
            try {
                delegate.run();
            } finally {
                try {
                    leave(token);
                } catch (Throwable ignored) {
                    // Never disrupt target application execution
                }
            }
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    /** Context-carrying wrapper for dispatched coroutine blocks without inferring suspension from thread idle gaps. */
    static final class CoroutineRunnable implements Runnable {
        private final Runnable delegate;
        private final Snapshot snap;

        CoroutineRunnable(Runnable delegate, Snapshot snap) {
            this.delegate = delegate;
            this.snap = snap;
        }

        @Override
        public void run() {
            long token = 0;
            try {
                if (snap != null) {
                    token = enter(snap);
                }
            } catch (Throwable ignored) {
                // Run the coroutine block even if context restoration fails
            }
            try {
                delegate.run();
            } finally {
                try {
                    leave(token);
                } catch (Throwable ignored) {
                    // Never disrupt target application execution
                }
            }
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    /** Context-carrying {@code Callable} wrapper. */
    static final class CarriedCallable<T> implements Callable<T> {
        private final Callable<T> delegate;
        private final Snapshot snap;

        CarriedCallable(Callable<T> delegate, Snapshot snap) {
            this.delegate = delegate;
            this.snap = snap;
        }

        @Override
        public T call() throws Exception {
            long token = 0;
            try {
                token = enter(snap);
            } catch (Throwable ignored) {
                // Run the delegate even if context restoration fails
            }
            try {
                return delegate.call();
            } finally {
                try {
                    leave(token);
                } catch (Throwable ignored) {
                    // Never disrupt target application execution
                }
            }
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    /** Context-carrying {@code Supplier} wrapper. */
    static final class CarriedSupplier<T> implements Supplier<T> {
        private final Supplier<T> delegate;
        private final Snapshot snap;

        CarriedSupplier(Supplier<T> delegate, Snapshot snap) {
            this.delegate = delegate;
            this.snap = snap;
        }

        @Override
        public T get() {
            long token = 0;
            try {
                token = enter(snap);
            } catch (Throwable ignored) {
                // Run the delegate even if context restoration fails
            }
            try {
                return delegate.get();
            } finally {
                try {
                    leave(token);
                } catch (Throwable ignored) {
                    // Never disrupt target application execution
                }
            }
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    /** Context-carrying {@code Executor} wrapper that attaches the captured context to all dispatched commands. */
    static final class CarriedExecutor implements java.util.concurrent.Executor {
        private final java.util.concurrent.Executor delegate;
        private final Snapshot snap;

        CarriedExecutor(java.util.concurrent.Executor delegate, Snapshot snap) {
            this.delegate = delegate;
            this.snap = snap;
        }

        @Override
        public void execute(Runnable command) {
            if (command == null) {
                delegate.execute(command);
                return;
            }
            delegate.execute(new CarriedRunnable(command, snap));
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    /**
     * Weak-identity table mapping task objects to their captured context so application tasks
     * are never retained past garbage collection.
     */
    private static final TaskContextTable TASKS = new TaskContextTable();

    /** Number of tasks dropped because {@link #TASKS} reached capacity. */
    public static long taskTableOverflow() {
        return TASKS.overflowCount();
    }
}
