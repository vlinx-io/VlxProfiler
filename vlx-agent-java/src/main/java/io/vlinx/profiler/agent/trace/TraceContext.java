package io.vlinx.profiler.agent.trace;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks the active request trace and span stack for each thread.
 *
 * <p>A <b>trace</b> represents an end-to-end request across all participating processes under
 * a single 128-bit trace ID. A <b>span</b> represents one unit of work within a process; an
 * inbound server span acts as the parent of outbound client spans issued while handling it.
 *
 * <p>This class maintains the per-thread span stack and forwards completed spans to the native
 * agent for snapshot recording.
 *
 * <h2>Disabled by default</h2>
 *
 * <p>Request tracing is activated only when {@code trace=true} is passed in agent options.
 * When disabled, every entry point returns immediately after a single volatile boolean check
 * that JIT compilation can fold away, avoiding per-request header parsing, formatting, and
 * injection overhead when tracing is not requested.
 *
 * <h2>Request-boundary scope</h2>
 *
 * <p>Invoked only at coarse request boundaries (such as HTTP/RPC server entry and client sends),
 * never on high-frequency probe paths like JDBC statements. Even so, the per-thread span stack
 * uses preallocated primitive arrays rather than per-span wrapper objects to avoid perturbing
 * the target application's allocation profile under high concurrency.
 */
public final class TraceContext {

    /** Span kind: inbound request handled by this process (server). */
    public static final int KIND_SERVER = 1;
    /** Span kind: outbound call issued by this process (client). */
    public static final int KIND_CLIENT = 2;

    /**
     * Maximum nested span depth per thread.
     *
     * <p>Nested outbound calls within a request rarely exceed a few levels. Spans beyond this
     * depth are not pushed onto the stack and are counted via {@link #overflowCount()}.
     */
    private static final int MAX_DEPTH = 16;

    private static volatile boolean enabled = false;

    /** Destination for completed span records (native JNI sink in production, stub in unit tests). */
    public interface SpanSink {
        /**
         * @param durationNanos total wall-clock duration of the span in nanoseconds
         * @param waitNanos     portion spent waiting (suspension, blocking, monitor wait);
         *                      {@code 0} when no wait measurement was recorded
         */
        void record(long traceHi, long traceLo, long spanId, long parentSpanId,
                    int flags, int kind, int nameIdx, long durationNanos, long waitNanos);
    }

    private static volatile SpanSink sink = TraceNative::recordSpan;

    /** Replaces the span sink (intended for unit tests). */
    public static void setSink(SpanSink replacement) {
        sink = replacement == null ? (SpanSink) TraceNative::recordSpan : replacement;
    }

    // ---- Diagnostic counters ----

    /** Total number of spans opened. */
    private static final AtomicLong spanCount = new AtomicLong();
    /** Number of spans that continued an upstream trace ID parsed from an inbound header. */
    private static final AtomicLong continuedCount = new AtomicLong();
    /** Number of outbound header injections that succeeded. */
    private static final AtomicLong injectedCount = new AtomicLong();
    /** Number of outbound header injections skipped because the client request object was immutable/unsupported. */
    private static final AtomicLong injectFailedCount = new AtomicLong();
    /** Number of non-null inbound headers that failed W3C {@code traceparent} validation. */
    private static final AtomicLong malformedCount = new AtomicLong();
    /** Number of spans dropped because nesting depth reached {@link #MAX_DEPTH}. */
    private static final AtomicLong overflowCount = new AtomicLong();
    /** Number of completed spans carrying a positive wait duration. */
    private static final AtomicLong waitingSpanCount = new AtomicLong();
    /** Cumulative wait duration across all completed spans, in nanoseconds. */
    private static final AtomicLong waitTotalNanos = new AtomicLong();
    /**
     * Number of spans sharing a single batch receive duration with another trace.
     *
     * <p>A single Kafka {@code poll} can return messages from several traces. Each trace gets
     * its own server span carrying the poll's elapsed time, and every additional span beyond
     * the first increments this counter so consumers know those durations overlap rather than
     * summing independently.
     */
    private static final AtomicLong batchSharedCount = new AtomicLong();

    private TraceContext() {
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean on) {
        enabled = on;
    }

    public static long spanCount() {
        return spanCount.get();
    }

    public static long continuedCount() {
        return continuedCount.get();
    }

    public static long injectedCount() {
        return injectedCount.get();
    }

    public static long injectFailedCount() {
        return injectFailedCount.get();
    }

    public static long malformedCount() {
        return malformedCount.get();
    }

    public static long overflowCount() {
        return overflowCount.get();
    }

    /** Returns the number of completed spans with non-zero wait time. */
    public static long waitingSpanCount() {
        return waitingSpanCount.get();
    }

    /** Returns the total wait time accumulated across all completed spans, in nanoseconds. */
    public static long waitTotalNanos() {
        return waitTotalNanos.get();
    }

    /** Returns the number of spans sharing their duration with another trace in the same batch poll. */
    public static long batchSharedCount() {
        return batchSharedCount.get();
    }

    /**
     * Records that a retroactive batch span shares its elapsed duration with earlier spans
     * emitted from the same inbound batch receive.
     */
    public static void noteBatchShared() {
        batchSharedCount.incrementAndGet();
    }

    /** Resets all counters and clears the current thread's span stack (for unit tests). */
    public static void reset() {
        spanCount.set(0);
        continuedCount.set(0);
        injectedCount.set(0);
        injectFailedCount.set(0);
        malformedCount.set(0);
        overflowCount.set(0);
        waitingSpanCount.set(0);
        waitTotalNanos.set(0);
        batchSharedCount.set(0);
        LOCAL.remove();
    }

    /** Per-thread span stack storing primitive IDs plus shared cross-thread wait state. */
    static final class Local {
        final long[] traceHi = new long[MAX_DEPTH];
        final long[] traceLo = new long[MAX_DEPTH];
        final long[] spanId = new long[MAX_DEPTH];
        final long[] parentId = new long[MAX_DEPTH];
        final int[] flags = new int[MAX_DEPTH];
        final int[] kind = new int[MAX_DEPTH];
        final int[] nameIdx = new int[MAX_DEPTH];
        final long[] startNanos = new long[MAX_DEPTH];
        /** Fallback cumulative wait time for this slot; reset on push and incremented by {@link #noteWait}. */
        final long[] waitNanos = new long[MAX_DEPTH];
        final WaitState[] waits = new WaitState[MAX_DEPTH];
        int depth;
    }

    private static final ThreadLocal<Local> LOCAL = ThreadLocal.withInitial(Local::new);

    /**
     * Opens an inbound server span.
     *
     * @param traceparent inbound {@code traceparent} header value, or {@code null} if absent
     * @param nameIdx     string-pool index of the span name / payload
     * @return {@code true} if pushed onto the thread stack (caller must pair with {@link #exit()})
     */
    public static boolean enterServer(String traceparent, int nameIdx) {
        if (!enabled) {
            return false;
        }
        try {
            Local local = LOCAL.get();
            if (local.depth >= MAX_DEPTH) {
                overflowCount.incrementAndGet();
                return false;
            }
            long[] parsed = SCRATCH.get();
            long hi;
            long lo;
            long parent;
            int flags;
            if (traceparent != null && Traceparent.parse(traceparent, parsed)) {
                // Continue the upstream trace and use the upstream span ID as our parent.
                hi = parsed[0];
                lo = parsed[1];
                parent = parsed[2];
                flags = (int) parsed[3];
                continuedCount.incrementAndGet();
            } else {
                if (traceparent != null) {
                    malformedCount.incrementAndGet();
                }
                // No valid upstream context; start a new root trace.
                hi = randomNonZero();
                lo = ThreadLocalRandom.current().nextLong();
                parent = 0;
                flags = Traceparent.FLAG_SAMPLED;
            }
            push(local, hi, lo, randomNonZero(), parent, flags, KIND_SERVER, nameIdx);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Opens an outbound client span.
     *
     * <p>Uses the current top-of-stack span as parent, or starts a new root trace when no span
     * is active on the current thread (for example, an outbound call triggered by a timer job).
     */
    public static boolean enterClient(int nameIdx) {
        if (!enabled) {
            return false;
        }
        try {
            Local local = LOCAL.get();
            if (local.depth >= MAX_DEPTH) {
                overflowCount.incrementAndGet();
                return false;
            }
            long hi;
            long lo;
            long parent;
            int flags;
            if (local.depth > 0) {
                int top = local.depth - 1;
                hi = local.traceHi[top];
                lo = local.traceLo[top];
                parent = local.spanId[top];
                flags = local.flags[top];
            } else {
                hi = randomNonZero();
                lo = ThreadLocalRandom.current().nextLong();
                parent = 0;
                flags = Traceparent.FLAG_SAMPLED;
            }
            push(local, hi, lo, randomNonZero(), parent, flags, KIND_CLIENT, nameIdx);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void push(Local local, long hi, long lo, long span, long parent,
                             int flags, int kind, int nameIdx) {
        int d = local.depth;
        local.traceHi[d] = hi;
        local.traceLo[d] = lo;
        local.spanId[d] = span;
        local.parentId[d] = parent;
        local.flags[d] = flags;
        local.kind[d] = kind;
        local.nameIdx[d] = nameIdx;
        local.startNanos[d] = System.nanoTime();
        local.waitNanos[d] = 0;
        local.waits[d] = new WaitState();
        local.depth = d + 1;
        spanCount.incrementAndGet();
    }

    /**
     * Closes the current top-of-stack span and emits it to the sink.
     *
     * <p>Must be invoked on exception paths as well; leaking an unpopped span corrupts parent
     * linkage for subsequent spans on the thread and eventually exhausts {@link #MAX_DEPTH}.
     */
    public static void exit() {
        if (!enabled) {
            return;
        }
        try {
            Local local = LOCAL.get();
            if (local.depth <= 0) {
                return;
            }
            int d = --local.depth;
            long elapsed = System.nanoTime() - local.startNanos[d];
            WaitState state = local.waits[d];
            local.waits[d] = null;
            if (state != null && !closeWait(state)) {
                return;
            }
            WaitTotals settled = state == null ? null : state.settled;
            long waited = settled == null ? local.waitNanos[d] : settled.nanos;
            // Clamp wait time to [0, elapsed] so inconsistent measurements never enter the snapshot.
            if (waited < 0) {
                waited = 0;
            } else if (waited > elapsed) {
                waited = elapsed;
            }
            if (waited > 0) {
                waitingSpanCount.incrementAndGet();
                waitTotalNanos.addAndGet(waited);
            }
            sink.record(local.traceHi[d], local.traceLo[d], local.spanId[d],
                    local.parentId[d], (local.flags[d] & 0xff)
                            | (settled != null && settled.measured ? io.vlinx.profiler.protocol.VlxFormat.TRACE_FLAG_WAIT_MEASURED : 0)
                            | (state != null && state.settledIncomplete ? io.vlinx.profiler.protocol.VlxFormat.TRACE_FLAG_WAIT_INCOMPLETE : 0),
                    local.kind[d], local.nameIdx[d],
                    elapsed, waited);
        } catch (Throwable ignored) {
            // Never propagate profiler errors onto application threads.
        }
    }

    /**
     * Records a completed server span retroactively without pushing onto the thread stack.
     *
     * <p>Used for pull-based messaging consumers ({@code receive()} / {@code poll()}), where the
     * message carrying the trace header is returned on method exit and is unavailable at entry.
     *
     * <p>This span covers the receive/poll call itself rather than downstream message-processing
     * loop logic in application code, recording that the trace reached this consumer process.
     *
     * <p>Does nothing when {@code traceparent} is {@code null} or malformed so untraced consumers
     * do not generate thousands of disconnected single-span traces.
     *
     * @param traceparent header extracted from the received message, or {@code null} if absent
     */
    public static void recordServer(String traceparent, int nameIdx, long durationNanos) {
        if (!enabled || traceparent == null) {
            return;
        }
        try {
            long[] parsed = SCRATCH.get();
            if (!Traceparent.parse(traceparent, parsed)) {
                malformedCount.incrementAndGet();
                return;
            }
            continuedCount.incrementAndGet();
            spanCount.incrementAndGet();
            // Pass 0 for waitNanos (meaning unmeasured) because retroactive recording only sees
            // total method duration on exit.
            sink.record(parsed[0], parsed[1], randomNonZero(), parsed[2], (int) parsed[3],
                    KIND_SERVER, nameIdx, durationNanos, 0);
        } catch (Throwable ignored) {
            // Never propagate profiler errors onto application threads.
        }
    }

    /**
     * Formats the active span as a W3C {@code traceparent} header for outbound propagation.
     *
     * @return formatted {@code traceparent}, or {@code null} when disabled or no span is active
     */
    public static String currentTraceparent() {
        if (!enabled) {
            return null;
        }
        try {
            Local local = LOCAL.get();
            if (local.depth <= 0) {
                return null;
            }
            int top = local.depth - 1;
            return Traceparent.format(local.traceHi[top], local.traceLo[top],
                    local.spanId[top], local.flags[top] & 0xff);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Adds non-CPU wait duration (coroutine suspension, {@code Future.get} blocking, etc.) to
     * the currently active span.
     *
     * <p>Separating wait time from wall-clock elapsed time distinguishes spans blocked on I/O
     * from spans actively executing on CPU. Silently ignored when no span is active.
     *
     * @param nanos wait duration in nanoseconds; non-positive values are ignored
     */
    public static void noteWait(long nanos) {
        if (!enabled || nanos <= 0) {
            return;
        }
        try {
            Local local = LOCAL.get();
            if (local.depth <= 0) {
                return;
            }
            int top = local.depth - 1;
            if (local.waits[top] != null) {
                local.waits[top].add(nanos);
            } else {
                local.waitNanos[top] = saturatedAdd(local.waitNanos[top], nanos);
            }
        } catch (Throwable ignored) {
            // Never propagate profiler errors onto application threads.
        }
    }

    /**
     * Records wait time elapsed between {@code startNanos} and now on the current span.
     *
     * @param startNanos start timestamp captured via {@link System#nanoTime()}
     */
    public static void noteWaitSince(long startNanos) {
        if (!enabled) {
            return;
        }
        noteWait(System.nanoTime() - startNanos);
    }

    /** Returns cumulative wait nanoseconds on the current top-of-stack span, or {@code 0} if none. */
    public static long currentWaitNanos() {
        if (!enabled) {
            return 0;
        }
        try {
            Local local = LOCAL.get();
            if (local.depth == 0) {
                return 0;
            }
            int top = local.depth - 1;
            return local.waits[top] == null ? local.waitNanos[top] : local.waits[top].total();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Increments the successful outbound header injection counter. */
    public static void noteInjected() {
        injectedCount.incrementAndGet();
    }

    /** Increments the failed outbound header injection counter. */
    public static void noteInjectFailed() {
        injectFailedCount.incrementAndGet();
    }

    // ---- Current span accessors for cross-thread propagation and tests ----

    /** Returns the current span nesting depth on this thread. */
    public static int depth() {
        return enabled ? LOCAL.get().depth : 0;
    }

    /** Returns the upper 64 bits of the active trace ID, or {@code 0} if no span is active. */
    public static long currentTraceHi() {
        Local local = LOCAL.get();
        return local.depth > 0 ? local.traceHi[local.depth - 1] : 0;
    }

    public static long currentTraceLo() {
        Local local = LOCAL.get();
        return local.depth > 0 ? local.traceLo[local.depth - 1] : 0;
    }

    public static long currentSpanId() {
        Local local = LOCAL.get();
        return local.depth > 0 ? local.spanId[local.depth - 1] : 0;
    }

    /**
     * Pushes an existing span context onto the <b>current</b> thread's stack without generating
     * a new span ID or incrementing {@link #spanCount()}.
     *
     * <p>Used for cross-thread propagation so worker threads continue under the submitting
     * thread's span rather than starting an unrelated root trace.
     *
     * @return {@code true} if pushed (caller must pair with {@link #abandon()})
     */
    public static boolean adopt(long traceHi, long traceLo, long spanId, int flags) {
        if (!enabled || (traceHi == 0 && traceLo == 0)) {
            return false;
        }
        try {
            Local local = LOCAL.get();
            if (local.depth >= MAX_DEPTH) {
                overflowCount.incrementAndGet();
                return false;
            }
            int d = local.depth;
            local.traceHi[d] = traceHi;
            local.traceLo[d] = traceLo;
            local.spanId[d] = spanId;
            local.parentId[d] = 0;
            local.flags[d] = flags;
            local.kind[d] = 0;
            local.nameIdx[d] = 0;
            local.startNanos[d] = System.nanoTime();
            local.waitNanos[d] = 0;
            local.waits[d] = null;
            local.depth = d + 1;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Pops a borrowed span frame pushed by {@link #adopt} without emitting a span record. */
    public static void abandon() {
        try {
            Local local = LOCAL.get();
            if (local.depth > 0) {
                local.waits[--local.depth] = null;
            }
        } catch (Throwable ignored) {
            // Swallow unexpected errors.
        }
    }

    public static int currentFlags() {
        Local local = LOCAL.get();
        return local.depth > 0 ? local.flags[local.depth - 1] : 0;
    }

    /** Immutable snapshot of a published wait update read lock-free on span close. */
    private static final class WaitTotals {
        final long nanos;
        final boolean measured;
        final boolean incomplete;
        WaitTotals(long nanos, boolean measured, boolean incomplete) {
            this.nanos = nanos;
            this.measured = measured;
            this.incomplete = incomplete;
        }
    }

    private static final WaitTotals NO_WAIT_MEASUREMENT = new WaitTotals(0, false, false);

    /**
     * Freezes the latest published wait totals without blocking on the update monitor.
     * If a measurement exists and an update is concurrently in progress, marks settlement incomplete.
     */
    private static boolean closeWait(WaitState state) {
        if (state.closeCount.incrementAndGet() != 1) { return false; }
        boolean updating = state.updating;
        WaitTotals totals = state.published;
        state.settledIncomplete = totals.measured && (totals.incomplete || updating);
        state.settled = totals;
        return true;
    }

    /** Shared cross-thread wait accumulator holding only primitive values (never threads or user objects). */
    public static final class WaitState {
        private long[] starts;
        private long[] ends;
        private int count;
        private long explicitNanos;
        private final AtomicLong closeCount = new AtomicLong();
        private volatile boolean updating;
        private volatile WaitTotals published = NO_WAIT_MEASUREMENT;
        private volatile WaitTotals settled;
        private boolean settledIncomplete;

        synchronized void add(long nanos) {
            updating = true;
            try {
                if (closeCount.get() != 0) { return; }
                explicitNanos = saturatedAdd(explicitNanos, nanos);
                recompute();
            } finally { updating = false; }
        }

        /** Merges overlapping suspension intervals by union so parallel subtasks do not double-count wait time. */
        public synchronized long interval(long start, long end) {
            if (end <= start) { return 0; }
            updating = true;
            try {
                if (closeCount.get() != 0) { return 0; }
                long previous = published.nanos;
                if (starts == null) {
                    starts = new long[1024];
                    ends = new long[1024];
                }
                int first = 0;
                while (first < count && ends[first] < start) { first++; }
                int last = first;
                while (last < count && starts[last] <= end) {
                    start = Math.min(start, starts[last]);
                    end = Math.max(end, ends[last]);
                    last++;
                }
                if (first == last && count == starts.length) {
                    published = new WaitTotals(previous, true, true);
                    return 0;
                }
                int tail = count - last;
                System.arraycopy(starts, last, starts, first + 1, tail);
                System.arraycopy(ends, last, ends, first + 1, tail);
                starts[first] = start;
                ends[first] = end;
                count = first + 1 + tail;
                recompute();
                return settled == null ? published.nanos - previous : 0;
            } finally { updating = false; }
        }

        private void recompute() {
            long total = explicitNanos;
            for (int i = 0; i < count; i++) {
                total = saturatedAdd(total, ends[i] - starts[i]);
            }
            published = new WaitTotals(total, true, published.incomplete);
        }

        public boolean incomplete() {
            WaitTotals closed = settled;
            return closed == null ? published.incomplete : settledIncomplete;
        }
        long total() {
            WaitTotals closed = settled;
            return (closed == null ? published : closed).nanos;
        }
        boolean close() { return closeWait(this); }
    }

    private static long saturatedAdd(long a, long b) {
        return b > Long.MAX_VALUE - a ? Long.MAX_VALUE : a + b;
    }

    /** Returns the shared wait accumulator for the current top-of-stack span, or {@code null} if none. */
    public static WaitState currentWaitState() {
        Local local = LOCAL.get();
        return enabled && local.depth > 0 ? local.waits[local.depth - 1] : null;
    }

    /** Adopts an existing span together with its shared wait handle for settlement by the owning span. */
    public static boolean adopt(long hi, long lo, long span, int flags, WaitState wait) {
        if (!adopt(hi, lo, span, flags)) {
            return false;
        }
        Local local = LOCAL.get();
        local.waits[local.depth - 1] = wait;
        return true;
    }

    /** Captured span stack saved across continuation suspension; holds only primitive IDs and wait state. */
    public static final class Context {
        private final Local stack;

        private Context(Local stack) {
            this.stack = stack;
        }

        public WaitState waitState() {
            return stack.depth == 0 ? null : stack.waits[stack.depth - 1];
        }
    }

    private static Local copy(Local source) {
        Local target = new Local();
        int n = source.depth;
        System.arraycopy(source.traceHi, 0, target.traceHi, 0, n);
        System.arraycopy(source.traceLo, 0, target.traceLo, 0, n);
        System.arraycopy(source.spanId, 0, target.spanId, 0, n);
        System.arraycopy(source.parentId, 0, target.parentId, 0, n);
        System.arraycopy(source.flags, 0, target.flags, 0, n);
        System.arraycopy(source.kind, 0, target.kind, 0, n);
        System.arraycopy(source.nameIdx, 0, target.nameIdx, 0, n);
        System.arraycopy(source.startNanos, 0, target.startNanos, 0, n);
        System.arraycopy(source.waitNanos, 0, target.waitNanos, 0, n);
        System.arraycopy(source.waits, 0, target.waits, 0, n);
        target.depth = n;
        return target;
    }

    public static Context captureContext() {
        return new Context(copy(LOCAL.get()));
    }

    /** Installs {@code context} on the current thread and returns the previous stack to restore in {@code finally}. */
    public static Context exchangeContext(Context context) {
        Context previous = new Context(LOCAL.get());
        LOCAL.set(context == null ? new Local() : copy(context.stack));
        return previous;
    }

    public static void restoreContext(Context context) {
        if (context == null) {
            LOCAL.remove();
        } else {
            LOCAL.set(context.stack);
        }
    }

    /** Numeric metadata for a cross-callback span; retains no references to calls, listeners, threads, or class loaders. */
    public static final class DetachedSpan {
        private final long hi, lo, id, parent, start;
        private final int flags, kind, name;
        private final WaitState wait;
        private DetachedSpan(Local local, int d) {
            hi = local.traceHi[d]; lo = local.traceLo[d]; id = local.spanId[d];
            parent = local.parentId[d]; start = local.startNanos[d];
            flags = local.flags[d]; kind = local.kind[d]; name = local.nameIdx[d];
            wait = local.waits[d];
        }
    }

    public static DetachedSpan beginDetachedClient(int nameIdx) {
        return enterClient(nameIdx) ? detachTop() : null;
    }

    public static DetachedSpan beginDetachedServer(String traceparent, int nameIdx) {
        return enterServer(traceparent, nameIdx) ? detachTop() : null;
    }

    private static DetachedSpan detachTop() {
        Local local = LOCAL.get();
        int d = --local.depth;
        DetachedSpan span = new DetachedSpan(local, d);
        local.waits[d] = null;
        return span;
    }

    public static String detachedTraceparent(DetachedSpan span) {
        return span == null ? null : Traceparent.format(span.hi, span.lo, span.id, span.flags & 0xff);
    }

    private static final class DetachedScope {
        final Context previous;
        final long threadId;
        boolean left;
        DetachedScope(Context previous) {
            this.previous = previous;
            threadId = Thread.currentThread().getId();
        }
    }

    /** Activates {@code span} on the current thread for the duration of a callback; must pair with {@link #leaveDetached} on the same thread. */
    public static Object adoptDetached(DetachedSpan span) {
        if (span == null || !enabled) { return null; }
        Context previous = captureContext();
        if (!adopt(span.hi, span.lo, span.id, span.flags, span.wait)) { return null; }
        return new DetachedScope(previous);
    }

    public static void leaveDetached(Object token) {
        if (!(token instanceof DetachedScope)) { return; }
        DetachedScope scope = (DetachedScope) token;
        if (!scope.left && scope.threadId == Thread.currentThread().getId()) {
            scope.left = true;
            restoreContext(scope.previous);
        }
    }

    /** Completes and records {@code span} across normal, error, or cancellation paths; idempotent per span. */
    public static void finishDetached(DetachedSpan span) {
        if (span == null || !enabled || !span.wait.close()) { return; }
        try {
            long wall = Math.max(0, System.nanoTime() - span.start);
            long waited = Math.min(wall, span.wait.total());
            if (waited > 0) {
                waitingSpanCount.incrementAndGet();
                waitTotalNanos.addAndGet(waited);
            }
            sink.record(span.hi, span.lo, span.id, span.parent, (span.flags & 0xff)
                            | (span.wait.settled.measured ? io.vlinx.profiler.protocol.VlxFormat.TRACE_FLAG_WAIT_MEASURED : 0)
                            | (span.wait.settledIncomplete ? io.vlinx.profiler.protocol.VlxFormat.TRACE_FLAG_WAIT_INCOMPLETE : 0), span.kind,
                    span.name, wall, waited);
        } catch (Throwable ignored) { }
    }

    /** Per-thread scratch array for parsing {@code traceparent} headers without allocation. */
    private static final ThreadLocal<long[]> SCRATCH = ThreadLocal.withInitial(() -> new long[4]);

    /** Generates a non-zero random 64-bit ID (all-zero IDs are invalid under the W3C specification). */
    private static long randomNonZero() {
        long v = ThreadLocalRandom.current().nextLong();
        return v == 0 ? 1 : v;
    }
}
