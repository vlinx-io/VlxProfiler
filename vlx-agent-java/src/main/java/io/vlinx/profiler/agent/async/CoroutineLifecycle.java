package io.vlinx.profiler.agent.async;

import io.vlinx.profiler.agent.probe.ProbeRuntime;
import io.vlinx.profiler.agent.trace.TraceContext;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicLong;

/** Binds request/trace context to Kotlin continuations across suspension and releases immediately on completion. */
public final class CoroutineLifecycle {
    public static final String INTERNAL_NAME = "io/vlinx/profiler/agent/async/CoroutineLifecycle";
    private static final int LIMIT = 100_000;
    private static final ReferenceQueue<Object> COLLECTED = new ReferenceQueue<>();
    private static final Map<Key, State> STATES = new HashMap<>();
    private static final ReferenceQueue<Object> JOBS_COLLECTED = new ReferenceQueue<>();
    private static final Map<Key, Set<Key>> JOBS = new HashMap<>();
    private static final AtomicLong OVERFLOW = new AtomicLong();
    private static final AtomicLong COMPLETED = new AtomicLong();
    private static final AtomicLong WAITS = new AtomicLong();
    private static final AtomicLong WAIT_NANOS = new AtomicLong();

    private CoroutineLifecycle() { }

    private static final class State {
        int split;
        TraceContext.Context context;
        long suspendedAt;
        final Key key;
        Key job;
        State(Object continuation) { key = new Key(continuation, COLLECTED); capture(); }
        void capture() {
            split = ProbeRuntime.captureSplit();
            context = TraceContext.captureContext();
        }
    }

    private static final class Key extends WeakReference<Object> {
        private final int hash;
        Key(Object value, ReferenceQueue<Object> queue) {
            super(value, queue);
            hash = System.identityHashCode(value);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return this == other || (other instanceof Key && get() != null
                    && get() == ((Key) other).get());
        }
    }

    private static synchronized State state(Object continuation, boolean create) {
        purgeCollected();
        Key lookup = new Key(continuation, null);
        State found = STATES.get(lookup);
        if (found == null && create) {
            if (STATES.size() >= LIMIT) { OVERFLOW.incrementAndGet(); return null; }
            found = new State(continuation);
            STATES.put(found.key, found);
        }
        return found;
    }

    public static void created(Object continuation, Object completion) {
        if (AsyncContext.mode() != AsyncMode.CALLSITE || continuation == null || completion == null) { return; }
        try {
            State state = state(continuation, true);
            if (state != null) { rememberJob(state, completion); }
        } catch (Throwable ignored) { }
    }

    /** Stores only weak identity keys in the Job index so application Jobs and continuations are never retained. */
    private static void rememberJob(State state, Object completion) throws Exception {
        Object job = null;
        for (Class<?> type = completion.getClass(); type != null; type = type.getSuperclass()) {
            if ("kotlinx.coroutines.AbstractCoroutine".equals(type.getName())) {
                job = completion;
                break;
            }
        }
        if (job == null) { return; }
        // Invoke isCompleted outside the index lock to avoid lock-order dependencies with reflection or Job internals.
        java.lang.reflect.Method completed = job.getClass().getMethod("isCompleted");
        boolean alreadyCompleted = Boolean.TRUE.equals(completed.invoke(job));
        synchronized (CoroutineLifecycle.class) {
            if (alreadyCompleted) {
                if (removeState(state.key) != null) { COMPLETED.incrementAndGet(); }
                return;
            }
            if (STATES.get(state.key) != state) { return; }
            Key lookup = new Key(job, null);
            Set<Key> continuations = JOBS.get(lookup);
            if (continuations == null) {
                lookup = new Key(job, JOBS_COLLECTED);
                continuations = new HashSet<>();
                JOBS.put(lookup, continuations);
            }
            state.job = lookup;
            continuations.add(state.key);
        }
        // Re-check completion after registration to close the race where the Job finished concurrently.
        if (Boolean.TRUE.equals(completed.invoke(job))) { jobEnded(job); }
    }

    private static State removeState(Key key) {
        State removed = STATES.remove(key);
        if (removed != null && removed.job != null) {
            Set<Key> continuations = JOBS.get(removed.job);
            if (continuations != null) {
                continuations.remove(removed.key);
                if (continuations.isEmpty()) { JOBS.remove(removed.job); }
            }
        }
        return removed;
    }

    private static void purgeCollected() {
        Key stale;
        while ((stale = (Key) COLLECTED.poll()) != null) { removeState(stale); }
        while ((stale = (Key) JOBS_COLLECTED.poll()) != null) { JOBS.remove(stale); }
    }

    /** Cleans up associated continuations (including lazy/cancelled ones that never entered invokeSuspend) when a Job terminates. */
    public static void jobEnded(Object job) {
        if (job == null) { return; }
        try {
            synchronized (CoroutineLifecycle.class) {
                Set<Key> continuations = JOBS.remove(new Key(job, null));
                if (continuations != null) {
                    for (Key key : continuations) {
                        if (STATES.remove(key) != null) { COMPLETED.incrementAndGet(); }
                    }
                }
                purgeCollected();
            }
        } catch (Throwable ignored) { }
    }

    private static final class Scope {
        final int previousSplit;
        final TraceContext.Context previousContext;
        final State state;
        Scope(State state) {
            this.state = state;
            previousSplit = ProbeRuntime.captureSplit();
            previousContext = TraceContext.exchangeContext(state.context);
            ProbeRuntime.restoreSplit(state.split);
        }
    }

    public static Object begin(Object continuation) {
        if (AsyncContext.mode() != AsyncMode.CALLSITE) { return null; }
        try {
            State state = state(continuation, true);
            if (state == null) { return null; }
            synchronized (state) {
                if (state.suspendedAt != 0) {
                    TraceContext.WaitState wait = state.context.waitState();
                    if (wait != null) {
                        long added = wait.interval(state.suspendedAt, System.nanoTime());
                        if (added > 0) { WAITS.incrementAndGet(); WAIT_NANOS.addAndGet(added); }
                    }
                    state.suspendedAt = 0;
                }
                return new Scope(state);
            }
        } catch (Throwable ignored) { return null; }
    }

    /** Compiler suspension callback that also covers direct initial calls to named suspend functions. */
    public static void suspended(Object continuation) {
        if (AsyncContext.mode() != AsyncMode.CALLSITE) { return; }
        try {
            State state = state(continuation, true);
            if (state != null) {
                synchronized (state) {
                    state.capture();
                    state.suspendedAt = System.nanoTime();
                }
            }
        } catch (Throwable ignored) { }
    }

    public static void end(Object continuation, Object token, Object result) {
        boolean suspended = result instanceof Enum<?>
                && "kotlin.coroutines.intrinsics.CoroutineSingletons".equals(result.getClass().getName())
                && "COROUTINE_SUSPENDED".equals(((Enum<?>) result).name());
        finish(continuation, token, suspended);
    }

    public static void failed(Object continuation, Object token) {
        finish(continuation, token, false);
    }

    private static void finish(Object continuation, Object token, boolean suspended) {
        if (!(token instanceof Scope)) { return; }
        Scope scope = (Scope) token;
        try {
            if (suspended) {
                synchronized (scope.state) {
                    scope.state.capture();
                    if (scope.state.suspendedAt == 0) {
                        scope.state.suspendedAt = System.nanoTime();
                    }
                }
            } else {
                synchronized (CoroutineLifecycle.class) {
                    if (removeState(new Key(continuation, null)) != null) { COMPLETED.incrementAndGet(); }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            TraceContext.restoreContext(scope.previousContext);
            ProbeRuntime.restoreSplit(scope.previousSplit);
        }
    }

    public static synchronized int activeAssociations() {
        purgeCollected();
        return STATES.size();
    }
    public static synchronized int activeJobAssociations() { purgeCollected(); return JOBS.size(); }
    public static long completedCount() { return COMPLETED.get(); }
    public static long waitCount() { return WAITS.get(); }
    public static long waitNanos() { return WAIT_NANOS.get(); }
    static synchronized void reset() {
        STATES.clear(); JOBS.clear();
        while (COLLECTED.poll() != null) { }
        while (JOBS_COLLECTED.poll() != null) { }
        OVERFLOW.set(0); COMPLETED.set(0); WAITS.set(0); WAIT_NANOS.set(0);
    }
    public static long overflowCount() { return OVERFLOW.get(); }
}
