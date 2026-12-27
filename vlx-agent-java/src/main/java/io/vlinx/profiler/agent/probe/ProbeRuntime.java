package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.trace.TraceContext;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Entry points invoked directly by instrumented bytecode.
 *
 * <p>This is the only class in the entire agent that executes on application hot paths, so every
 * line must be written assuming millions of invocations. Three rules apply unconditionally:
 *
 * <p>First, <b>never throw exceptions</b>. Any exception escaping from here propagates up the
 * application call stack and turns the profiler into the cause of an outage. Every method body is
 * wrapped in a {@code try-catch (Throwable)} guard.
 *
 * <p>Second, <b>do not allocate objects on the hot path</b>. Allocating an event object per call
 * would create hundreds of thousands of allocations per second on busy endpoints, distorting GC
 * behavior and invalidating memory telemetry. Payload string interning goes through
 * {@link ProbePayloadCache}, which allocates zero objects on a cache hit.
 *
 * <p>Third, <b>do not acquire locks on the hot path</b>. Application threads must not contend
 * with one another because of the profiler.
 *
 * <p>Recorded events are handed to {@link ProbeNative} to be stored in the native event table and
 * written into the snapshot's {@code PROBE_EVENTS} section. When the native agent is not attached,
 * events only update in-process counters while instrumentation continues to run normally.
 */
public final class ProbeRuntime {

    /** Global recording switch. When disabled, every hook reduces to a single boolean check that the JIT can eliminate. */
    private static volatile boolean recording = false;

    /**
     * Payload normalization kind indexed by probe ID.
     *
     * <p>An empty array means no normalization. Populated at startup from
     * {@link ProbeRegistry#payloadKinds()}.
     */
    private static volatile int[] payloadKinds = new int[0];

    /**
     * Whether each probe acts as a <b>split</b> probe, indexed by probe ID.
     *
     * <p>When a split probe enters a method, it pushes its normalized payload as the active split
     * context, and every nested probe event carries that context. Because the HTTP server probe is
     * a split probe, every SQL statement executed during a request knows which endpoint triggered
     * it -- answering both "which endpoint is slow" and "which SQL query makes this endpoint slow."
     */
    private static volatile boolean[] splitProbes = new boolean[0];

    /** Upper bound on probe IDs. Active probes number in the low dozens; 64 leaves headroom. */
    private static final int MAX_PROBES = 64;

    /**
     * Maximum events recorded per probe per second (per thread). {@code 0} disables throttling.
     *
     * <p>Probes intercept application methods whose call rate is controlled by the target workload
     * rather than the profiler. Unbounded probe capture (similar to JFR exception probes under
     * tight exception loops) can inflate snapshot size by orders of magnitude and evict useful data.
     *
     * <p>Throttling is enforced per probe rather than globally so a noisy probe cannot starve
     * other probes.
     */
    private static volatile int maxEventsPerSecond = 200_000;

    public static void setMaxEventsPerSecond(int limit) {
        maxEventsPerSecond = Math.max(0, limit);
    }

    /** Number of events dropped due to throttling, tracked per probe ID so drops are reported explicitly. */
    private static final AtomicLong[] throttledCounts = newCounters();

    private static AtomicLong[] newCounters() {
        AtomicLong[] counters = new AtomicLong[MAX_PROBES];
        for (int i = 0; i < MAX_PROBES; i++) {
            counters[i] = new AtomicLong();
        }
        return counters;
    }

    public static long throttledCount(int probeId) {
        return probeId >= 0 && probeId < MAX_PROBES ? throttledCounts[probeId].get() : 0;
    }

    public static long throttledTotal() {
        long total = 0;
        for (AtomicLong counter : throttledCounts) {
            total += counter.get();
        }
        return total;
    }

    /**
     * Fallback event counters maintained only when the native agent is not attached.
     *
     * <p>When the native agent is present, authoritative counts live in the snapshot; skipping
     * these two {@link AtomicLong} updates avoids cache-line contention across concurrent
     * application threads.
     *
     * <p>Because {@link #COUNT_ONLY} is {@code static final}, the JIT dead-code-eliminates the
     * unused branch at zero runtime cost.
     */
    private static final boolean COUNT_ONLY = !ProbeNative.isAvailable();
    private static final AtomicLong eventCount = new AtomicLong();
    private static final AtomicLong totalNanos = new AtomicLong();

    /**
     * Per-thread scratch state. Accessed exclusively by the owning thread, so plain fields suffice.
     *
     * <p>All per-probe arrays are <b>indexed by probe ID</b>. Sharing a single global reentrancy
     * depth counter across probes would cause nested cross-probe calls (such as JDBC queries inside
     * an HTTP {@code service()} frame) to be misclassified as reentrant and silently dropped.
     */
    private static final ThreadLocal<Local> LOCAL = ThreadLocal.withInitial(Local::new);

    private static final class Local {
        /**
         * Per-probe call nesting depth.
         *
         * <p>Used to suppress intra-probe reentrancy: a JDBC driver's {@code execute} method may
         * delegate to another {@code execute} overload internally, and recording both would
         * double-count a single database round trip and its duration. Only the {@code 0 -> 1}
         * transition records an event.
         *
         * <p><b>Must be tracked separately per probe</b> so cross-probe nesting (e.g. SQL inside
         * HTTP) is preserved rather than treated as reentrancy.
         */
        final int[] depth = new int[MAX_PROBES];
        /**
         * Interned payload index for the current outermost call of each probe. The entry hook
         * receives the payload string while the exit hook receives only the 64-bit timestamp token,
         * so the resolved index is stashed here per probe (allowing an outer HTTP payload to remain
         * intact while inner JDBC calls overwrite their own slot repeatedly).
         */
        final int[] payloadIdx = new int[MAX_PROBES];
        /** Split context that was active before entering each probe, restored on exit. */
        final int[] enclosingSplit = new int[MAX_PROBES];
        /** Currently active split context (e.g. the active HTTP endpoint), or {@code 0} if none. */
        int currentSplit;

        Local() {
            // In inherit mode, apply the split context copied when this thread was created.
            // When inherit mode is off, INHERITED_SPLIT is never populated and returns null.
            int[] inherited = INHERITED_SPLIT.get();
            if (inherited != null) {
                currentSplit = inherited[0];
            }
        }

        /**
         * Per-thread, per-probe fixed-window rate-limiting state.
         *
         * <p>Keeping rate-limit counters per thread avoids shared atomic updates and cache-line
         * contention on the hot path. Although this makes the threshold "per thread per second"
         * rather than "per process per second", runaway probes saturate every active thread anyway,
         * so per-thread capping still bounds event floods without atomic overhead.
         */
        final long[] windowStart = new long[MAX_PROBES];
        final int[] windowCount = new int[MAX_PROBES];

        /** Whether the current call of each probe pushed a trace span that must be closed on exit. */
        final boolean[] tracePushed = new boolean[MAX_PROBES];
        /**
         * Per-probe nesting depth on header-injection-only interception points.
         *
         * <p>Overloads often delegate to one another: {@code KafkaProducer.send(record)} calls
         * {@code send(record, null)}, and both match instrumentation. Tracking depth prevents
         * appending duplicate {@code traceparent} headers to the same Kafka record and double-counting
         * injections.
         */
        final int[] injectDepth = new int[MAX_PROBES];
        /**
         * Dynamic event type retrieved from an attached payload entry rather than hardcoded at
         * instrumentation time.
         *
         * <p>Populated only along the {@link Probe.InterceptPlan#ATTACH_LOOKUP_TYPED} path (used by
         * LangChain4j, where chat completions and embeddings both execute through
         * {@code RequestExecutor.execute()}, requiring the event type to be attached alongside the
         * payload when the executor is built).
         */
        final int[] attachedEventType = new int[MAX_PROBES];

        /**
         * Per-probe nesting depth of active streaming initiation scopes.
         *
         * <p>A value greater than {@code 0} indicates that this thread is inside a probe's stream
         * initiation frame and the two scope slots below are valid. Depth is counted rather than
         * stored as a boolean because streaming entry methods can delegate to overloads; only the
         * outermost frame resolves the payload on entry and clears the slots on exit.
         */
        final int[] streamScopeDepth = new int[MAX_PROBES];
        /** Payload index resolved by the enclosing stream initiation frame for downstream bind hooks. */
        final int[] streamScopePayloadIdx = new int[MAX_PROBES];
        /** Event type established by the enclosing stream initiation frame. */
        final int[] streamScopeEventType = new int[MAX_PROBES];
    }

    /**
     * In inherit mode, writes the current thread's split context into the inheritable cell.
     *
     * <p>Returns immediately without doing anything when inherit mode is disabled.
     */
    private static void publishSplit(int split) {
        if (!inheritSplits) {
            return;
        }
        try {
            int[] cell = INHERITED_SPLIT.get();
            if (cell == null) {
                cell = new int[1];
                INHERITED_SPLIT.set(cell);
            }
            cell[0] = split;
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    private ProbeRuntime() {
    }

    public static void setRecording(boolean on) {
        recording = on;
    }

    /** Configures how each probe normalizes its payload strings at startup. */
    public static void setPayloadKinds(int[] kinds) {
        payloadKinds = kinds == null ? new int[0] : kinds;
    }

    /** Configures which probes push a split context at startup. */
    public static void setSplitProbes(boolean[] splits) {
        splitProbes = splits == null ? new boolean[0] : splits;
    }

    /**
     * Trace boundary kind per probe ID; see {@link Probe#TRACE_NONE} and related constants.
     *
     * <p>Trace boundaries mark where a request enters or leaves this process (for example, an HTTP
     * server receiving a request or an HTTP client sending one). Reading and writing the
     * {@code traceparent} header at these boundaries correlates snapshots across processes.
     *
     * <p>Defaults to an empty array (no boundaries) unless {@code trace=true} is passed in agent
     * options, reducing trace checks to a zero-length bounds check when tracing is off.
     */
    private static volatile int[] traceKinds = new int[0];

    /** Configures which probes act as distributed trace boundaries at startup. */
    public static void setTraceKinds(int[] kinds) {
        traceKinds = kinds == null ? new int[0] : kinds;
    }

    /** Captures the current thread's active split context ({@code 0} if none) for cross-thread propagation. */
    public static int captureSplit() {
        try {
            return LOCAL.get().currentSplit;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Replaces the current thread's split context with the specified value.
     *
     * <p>Used for cross-thread propagation: before running a task on a worker thread, install the
     * split captured at submission time, and restore the previous value afterward.
     * <b>Restoring on completion is mandatory</b> -- worker threads in pools are reused, and a
     * leaked split context would misattribute all subsequent tasks to a prior request.
     */
    public static void restoreSplit(int split) {
        try {
            LOCAL.get().currentSplit = split;
            publishSplit(split);
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    /**
     * Whether newly created threads inherit the split context of their parent thread.
     *
     * <p>Enabled only by the experimental {@code asynctrace=inherit} mode. Inheriting at thread
     * creation time is unsound for thread pools (the first request's context sticks to reused
     * worker threads), and is kept solely so that {@code AsyncMode.INHERIT} can reproducibly
     * measure that skew.
     */
    private static volatile boolean inheritSplits = false;

    public static void setInheritSplits(boolean on) {
        inheritSplits = on;
    }

    /**
     * Bridge for inherit mode: {@link InheritableThreadLocal} copies the parent's value to the
     * child thread at thread creation time.
     *
     * <p>Stores a single-element {@code int[]} rather than a boxed {@link Integer} so updates
     * mutate the cell in place without writing to the thread-local map hundreds of thousands of
     * times per second.
     */
    private static final InheritableThreadLocal<int[]> INHERITED_SPLIT =
            new InheritableThreadLocal<int[]>() {
                @Override
                protected int[] childValue(int[] parentValue) {
                    return parentValue == null ? null : new int[]{parentValue[0]};
                }
            };

    /**
     * Destination for recorded probe events ({@link ProbeNative} in production, or an in-memory
     * recorder in unit tests so nesting and split behavior can be verified without the native agent).
     */
    public interface Sink {
        void record(int probeId, int flags, int payloadIdx, int splitIdx, long durationNanos);
    }

    /**
     * Production event sink. Falls back to a no-op when the native library is not loaded so calling
     * {@link ProbeNative#record} never triggers an {@link UnsatisfiedLinkError} on application
     * threads.
     *
     * <p>Declared {@code static final} so the JIT can inline and eliminate the unused branch.
     */
    private static final Sink NATIVE_SINK = ProbeNative.isAvailable()
            ? (Sink) ProbeNative::record
            : (probeId, flags, payloadIdx, splitIdx, durationNanos) -> { };

    private static volatile Sink sink = NATIVE_SINK;

    /** Overrides the event sink; intended for tests only. */
    public static void setSink(Sink replacement) {
        sink = replacement == null ? NATIVE_SINK : replacement;
    }

    public static boolean isRecording() {
        return recording;
    }

    public static long eventCount() {
        return eventCount.get();
    }

    public static long totalNanos() {
        return totalNanos.get();
    }

    /** Resets counters, tables, and the <b>current thread's</b> scratch state; intended for tests. */
    public static void reset() {
        eventCount.set(0);
        totalNanos.set(0);
        Local local = LOCAL.get();
        for (int i = 0; i < MAX_PROBES; i++) {
            local.depth[i] = 0;
            local.payloadIdx[i] = 0;
            local.enclosingSplit[i] = 0;
            // Clear rate-limit windows as well; otherwise quota consumed in a previous test
            // carries over into the same 1-second window and silently drops all events.
            local.windowStart[i] = 0;
            local.windowCount[i] = 0;
            local.tracePushed[i] = false;
            local.injectDepth[i] = 0;
            local.attachedEventType[i] = 0;
            local.streamScopeDepth[i] = 0;
            local.streamScopePayloadIdx[i] = 0;
            local.streamScopeEventType[i] = 0;
            throttledCounts[i].set(0);
            asyncIssuedCounts[i].set(0);
            asyncPairedCounts[i].set(0);
            streamOpenedCounts[i].set(0);
            streamClosedCounts[i].set(0);
            streamFailedCounts[i].set(0);
            streamItemCounts[i].set(0);
            streamFirstItemNanos[i].set(0);
        }
        local.currentSplit = 0;
        CONTROL_OBJECTS.reset();
        ATTACHED_PAYLOADS.reset();
        ASYNC_PENDING.reset();
        STREAMS.reset();
        SplitContext.reset();
        ProbePayloadCache.reset();
    }

    /**
     * Method entry hook. Returns an opaque timestamp token to pass back to {@link #onExit}.
     *
     * <p>Returns {@code 0} when this call should not be recorded (recording disabled, reentrant
     * inner call, or throttled); the exit hook treats {@code 0} as a fast-path no-op (aside from
     * decrementing nesting depth).
     */
    public static long onEnter(int probeId, int eventType, String payload) {
        if (!recording) {
            return 0;
        }
        try {
            if (probeId < 0 || probeId >= MAX_PROBES) {
                return 0;
            }
            Local local = LOCAL.get();
            if (local.depth[probeId]++ > 0) {
                return 0;  // Intra-probe reentrancy; let the outermost call record the event
            }
            // Intern the payload string on entry so we do not have to retain the String reference
            // until exit when only the 64-bit timestamp token is passed back.
            int[] kinds = payloadKinds;
            int kind = probeId < kinds.length ? kinds[probeId] : ProbePayloadCache.KIND_RAW;
            if (throttled(local, probeId)) {
                // Quota exhausted for this probe in the current 1-second window. Depth was already
                // incremented and will be decremented normally on exit; returning 0 skips recording.
                throttledCounts[probeId].incrementAndGet();
                return 0;
            }
            int payloadIdx = ProbePayloadCache.idOf(payload, kind);
            local.payloadIdx[probeId] = payloadIdx;
            // Save the enclosing split context BEFORE updating currentSplit; reversing this order
            // would cause a split event to record itself as its own enclosing split.
            local.enclosingSplit[probeId] = local.currentSplit;
            boolean[] splits = splitProbes;
            if (probeId < splits.length && splits[probeId]) {
                local.currentSplit = SplitContext.enter(local.currentSplit, payloadIdx, payload);
                publishSplit(local.currentSplit);
            }
            return System.nanoTime() | 1L;  // Ensure non-zero token
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Checks whether this probe has exceeded its per-second event budget on the current thread.
     *
     * <p>Uses a coarse 1-second tumbling window that resets the counter when the window rolls over.
     * Coarse fixed-window accounting keeps hot-path overhead down to a few integer operations.
     */
    private static boolean throttled(Local local, int probeId) {
        int limit = maxEventsPerSecond;
        if (limit <= 0) {
            return false;
        }
        long now = System.nanoTime();
        long start = local.windowStart[probeId];
        if (now - start >= 1_000_000_000L) {
            local.windowStart[probeId] = now;
            local.windowCount[probeId] = 1;
            return false;
        }
        return ++local.windowCount[probeId] > limit;
    }

    /**
     * Variant of method entry where the payload must be extracted from a runtime object rather
     * than passed directly as a {@link String} argument (for example, extracting the request URI
     * from a {@code ServletRequest} via {@link Probe#resolvePayload}).
     */
    public static long onEnterObject(int probeId, int eventType, Object source) {
        if (!recording) {
            return 0;
        }
        String payload = null;
        try {
            Probe[] probes = payloadResolvers;
            if (probeId >= 0 && probeId < probes.length && probes[probeId] != null) {
                payload = probes[probeId].resolvePayload(eventType, source);
            }
        } catch (Throwable ignored) {
            // Resolving a payload invokes target application code; swallow any failure and record
            // the event with an empty payload rather than disrupting the application.
        }
        long token = onEnter(probeId, eventType, payload);
        if (token != 0) {
            traceEnter(probeId, eventType, source);
        }
        return token;
    }

    /**
     * Variant of method entry where the payload comes from one object while trace headers live on
     * a <b>different</b> object.
     *
     * <p>Used for JMS {@code send(Destination, Message)}: the destination provides the payload
     * (e.g. {@code "send orders"}) because an unsent JMS message does not yet know its destination,
     * whereas {@code traceparent} must be written onto the message object.
     */
    public static long onEnterObject2(int probeId, int eventType, Object payloadSource,
                                      Object traceSource) {
        if (!recording) {
            return 0;
        }
        String payload = null;
        try {
            Probe[] probes = payloadResolvers;
            if (probeId >= 0 && probeId < probes.length && probes[probeId] != null) {
                payload = probes[probeId].resolvePayload(eventType, payloadSource);
            }
        } catch (Throwable ignored) {
            // Resolving a payload invokes application code; never propagate exceptions
        }
        long token = onEnter(probeId, eventType, payload);
        if (token != 0) {
            traceEnter(probeId, eventType, traceSource);
        }
        return token;
    }

    /**
     * Opens a trace span if this probe acts as a trace boundary for {@code eventType}.
     *
     * <p>Server boundaries read the incoming {@code traceparent} header to continue an upstream
     * trace; client boundaries open a child span and inject {@code traceparent} into the outbound
     * request.
     *
     * <p>Header injection is one of the very few places where the agent mutates an application
     * object. It adds only a single header, only when tracing is explicitly enabled, and records
     * an injection failure instead of forcing mutation on immutable request types (such as OkHttp
     * or {@code java.net.http}).
     */
    private static void traceEnter(int probeId, int eventType, Object source) {
        int[] kinds = traceKinds;
        if (probeId < 0 || probeId >= kinds.length || kinds[probeId] == Probe.TRACE_NONE) {
            return;
        }
        if (source == null) {
            // No header carrier is available on entry (e.g. message consumer receive(), where
            // headers live on the returned message at exit); do nothing rather than starting a
            // detached root trace.
            return;
        }
        try {
            Probe[] probes = payloadResolvers;
            Probe probe = probeId < probes.length ? probes[probeId] : null;
            if (probe == null) {
                return;
            }
            // Query trace direction per event type rather than per probe: a single JMS probe
            // handles both outbound sends (client) and inbound receives (server).
            int kind = probe.traceKind(eventType);
            if (kind == Probe.TRACE_NONE) {
                return;
            }
            Local local = LOCAL.get();
            int payloadIdx = local.payloadIdx[probeId];
            if (kind == Probe.TRACE_SERVER) {
                local.tracePushed[probeId] =
                        TraceContext.enterServer(probe.readTraceparent(source), payloadIdx);
                return;
            }
            if (kind == Probe.TRACE_CLIENT_ELSEWHERE) {
                // Header injection happens at a separate interception point (e.g. gRPC
                // ClientCallImpl.start). Only open the span here without counting an injection failure.
                local.tracePushed[probeId] = TraceContext.enterClient(payloadIdx);
                return;
            }
            // Record tracePushed IMMEDIATELY after pushing the span, BEFORE attempting header injection.
            //
            // If writeTraceparent throws (for instance, reflective method lookup triggering
            // NoClassDefFoundError on missing optional dependencies) and tracePushed remained false,
            // onExit would never pop the span -- leaking span stack frames on this thread until the
            // maximum depth (16) is hit and leaving a stale parent span ID on top of the stack.
            boolean pushed = TraceContext.enterClient(payloadIdx);
            local.tracePushed[probeId] = pushed;
            if (pushed) {
                String header = TraceContext.currentTraceparent();
                if (header != null && probe.writeTraceparent(source, header)) {
                    TraceContext.noteInjected();
                } else {
                    TraceContext.noteInjectFailed();
                }
            }
        } catch (Throwable ignored) {
            // Reading or writing headers invokes application code; never propagate exceptions
        }
    }

    /**
     * Records a newly opened control object (such as a JDBC connection or file handle).
     *
     * <p>Injected at method return with the returned object. Does nothing if the return value is
     * {@code null}.
     */
    public static void onControlOpen(int probeId, Object controlObject, String hint) {
        if (!recording || controlObject == null) {
            return;
        }
        try {
            // Prefer the connection string argument captured at open time (e.g. Driver.connect(url, props)),
            // which is more reliable than reflectively querying driver-specific connection getters later.
            String description = hint;
            Probe[] probes = payloadResolvers;
            if (description == null && probeId >= 0 && probeId < probes.length
                    && probes[probeId] != null) {
                description = probes[probeId].describeControlObject(controlObject);
            }
            long id = ProbeNative.controlOpen(probeId, description);
            if (id > 0) {
                CONTROL_OBJECTS.put(controlObject, id);
            }
        } catch (Throwable ignored) {
            // Describing a control object invokes application code; never propagate exceptions
        }
    }

    /**
     * Records closure of a control object.
     *
     * <p>Injected at method <b>entry</b> rather than normal return so that if {@code close()}
     * throws an exception, the control object is still unregistered rather than permanently
     * reported as leaked.
     */
    public static void onControlClose(int probeId, Object controlObject) {
        if (!recording || controlObject == null) {
            return;
        }
        try {
            ProbeNative.controlClose(CONTROL_OBJECTS.remove(controlObject));
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    /**
     * Weak identity map associating objects (such as {@code PreparedStatement} instances) with
     * their pre-normalized and interned payload index.
     *
     * <p>Populated at {@code prepareStatement(sql)} and queried on {@code execute()}. Storing the
     * integer template index avoids touching strings on the execution hot path, and weak keys
     * ensure statement caches in connection pools are never pinned by the profiler.
     */
    private static final WeakIdentityTable ATTACHED_PAYLOADS = new WeakIdentityTable();

    /**
     * Attaches a payload string to {@code target} so subsequent operations on {@code target} can
     * look up its normalized template index.
     *
     * <p>Injected at method return with the target object and payload string.
     */
    public static void onAttachPayload(int probeId, Object target, String payload) {
        if (!recording || target == null || payload == null) {
            return;
        }
        try {
            int[] kinds = payloadKinds;
            int kind = probeId >= 0 && probeId < kinds.length ? kinds[probeId]
                    : ProbePayloadCache.KIND_RAW;
            // Normalize and intern once when attaching (e.g. during statement preparation) so
            // subsequent executions only perform an integer table lookup.
            ATTACHED_PAYLOADS.put(target, ProbePayloadCache.idOf(payload, kind));
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    /**
     * Resolves a payload from two arguments via the probe and attaches it to {@code target}.
     *
     * <p>Used by the Redis probe: Jedis {@code sendCommand(Command, byte[]...)} only buffers the
     * command in memory, whereas the actual network round trip happens later in {@code getXxxReply()}
     * when the command name and key arguments are no longer in scope.
     */
    public static void onAttachPayloadObject(int probeId, Object target, Object first,
                                             Object second) {
        if (!recording || target == null) {
            return;
        }
        try {
            Probe[] probes = payloadResolvers;
            if (probeId < 0 || probeId >= probes.length || probes[probeId] == null) {
                return;
            }
            String payload = probes[probeId].resolvePayload(first, second);
            if (payload == null) {
                return;
            }
            int[] kinds = payloadKinds;
            int kind = probeId < kinds.length ? kinds[probeId] : ProbePayloadCache.KIND_RAW;
            ATTACHED_PAYLOADS.put(target, ProbePayloadCache.idOf(payload, kind));
        } catch (Throwable ignored) {
            // Resolving a payload invokes application code; never propagate exceptions
        }
    }

    /**
     * Variant of method entry where the payload was previously attached to {@code receiver}
     * (for example, {@code PreparedStatement.execute()}, whose SQL was supplied at
     * {@code prepareStatement} time).
     */
    public static long onEnterAttached(int probeId, int eventType, Object receiver) {
        if (!recording) {
            return 0;
        }
        try {
            if (probeId < 0 || probeId >= MAX_PROBES) {
                return 0;
            }
            Local local = LOCAL.get();
            if (local.depth[probeId]++ > 0) {
                return 0;
            }
            if (throttled(local, probeId)) {
                throttledCounts[probeId].incrementAndGet();
                return 0;
            }
            int payloadIdx = (int) ATTACHED_PAYLOADS.get(receiver);
            local.payloadIdx[probeId] = payloadIdx;
            local.enclosingSplit[probeId] = local.currentSplit;
            boolean[] splits = splitProbes;
            if (probeId < splits.length && splits[probeId]) {
                local.currentSplit = SplitContext.enter(local.currentSplit, payloadIdx, null);
                publishSplit(local.currentSplit);
            }
            return System.nanoTime() | 1L;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Variant of method entry where both the payload <b>and the event type</b> were previously
     * attached to {@code receiver}.
     *
     * <p>Required for LangChain4j, where {@code chatCompletion(request)} and
     * {@code embedding(request)} both return a {@code RequestExecutor} whose parameterless
     * {@code execute()} performs the actual HTTP call. Because a single method cannot hardcode two
     * event types at instrumentation time, the event type is packed with the payload when the
     * executor is constructed.
     *
     * <p>Unlike {@link #onEnterAttached}, <b>receivers without an attached entry are skipped</b>:
     * the same {@code execute()} also serves uninstrumented operations (moderation, image
     * generation) that would otherwise appear as blank chat completions.
     */
    public static long onEnterAttachedTyped(int probeId, int eventType, Object receiver) {
        if (!recording) {
            return 0;
        }
        try {
            if (probeId < 0 || probeId >= MAX_PROBES) {
                return 0;
            }
            long attached = ATTACHED_PAYLOADS.get(receiver);
            if (attached == 0) {
                return 0;  // Nothing attached on this executor; call is outside this probe's scope
            }
            Local local = LOCAL.get();
            if (local.depth[probeId]++ > 0) {
                return 0;
            }
            if (throttled(local, probeId)) {
                throttledCounts[probeId].incrementAndGet();
                return 0;
            }
            // Low 32 bits hold payloadIdx; high 32 bits hold (eventType + 1) -- see onAttachPayloadTyped
            local.payloadIdx[probeId] = (int) attached;
            local.attachedEventType[probeId] = (int) (attached >>> 32) - 1;
            local.enclosingSplit[probeId] = local.currentSplit;
            boolean[] splits = splitProbes;
            if (probeId < splits.length && splits[probeId]) {
                local.currentSplit = SplitContext.enter(local.currentSplit,
                        local.payloadIdx[probeId], null);
                publishSplit(local.currentSplit);
            }
            return System.nanoTime() | 1L;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Attaches both a resolved payload and {@code eventType} to {@code target}.
     *
     * <p>Injected at method return with the returned target object and payload source. Calls
     * {@link Probe#resolvePayload(int, Object)} so the probe can format the payload according to
     * {@code eventType} (e.g. {@code "chat <model>"} vs. {@code "embed <model>"}).
     *
     * <p>Packs two 32-bit integers into a {@code long}: low 32 bits store the payload index and
     * high 32 bits store {@code eventType + 1}, reserving {@code 0L} unambiguously for "nothing
     * attached" even when {@code eventType == 0} and {@code payloadIdx == 0}.
     */
    public static void onAttachPayloadTyped(int probeId, int eventType, Object target,
                                            Object source) {
        if (!recording || target == null) {
            return;
        }
        try {
            Probe[] probes = payloadResolvers;
            if (probeId < 0 || probeId >= probes.length || probes[probeId] == null) {
                return;
            }
            String payload = probes[probeId].resolvePayload(eventType, source);
            if (payload == null) {
                return;
            }
            int[] kinds = payloadKinds;
            int kind = probeId < kinds.length ? kinds[probeId] : ProbePayloadCache.KIND_RAW;
            long packed = ((long) (eventType + 1) << 32)
                    | (ProbePayloadCache.idOf(payload, kind) & 0xFFFFFFFFL);
            ATTACHED_PAYLOADS.put(target, packed);
        } catch (Throwable ignored) {
            // Resolving a payload invokes application code; never propagate exceptions
        }
    }

    /** Weak identity map from control object instance to native control object ID. */
    private static final WeakIdentityTable CONTROL_OBJECTS = new WeakIdentityTable();

    /** Returns the number of currently open (unclosed) control objects; for tests and diagnostics. */
    public static int openControlObjects() {
        return CONTROL_OBJECTS.size();
    }

    /** Payload resolvers indexed by probe ID, populated by the probe registry at startup. */
    private static volatile Probe[] payloadResolvers = new Probe[0];

    public static void setPayloadResolvers(Probe[] resolvers) {
        payloadResolvers = resolvers == null ? new Probe[0] : resolvers;
        boolean grpc=false;
        for(Probe probe:payloadResolvers) if(probe instanceof GrpcClientProbe || probe instanceof GrpcServerProbe) { grpc=true;break; }
        GrpcRuntime.setConfigured(grpc);
    }

    /**
     * Method exit hook invoked on both normal return and uncaught exception paths.
     *
     * @param threw {@code true} if the method exited by throwing an exception
     */
    public static void onExit(int probeId, int eventType, long token, boolean threw) {
        exit(null, probeId, eventType, token, threw);
    }

    /**
     * Variant of method exit where incoming trace headers live on the <b>return value</b>.
     *
     * <p>Used on message consumer receive paths ({@code consumer.receive()} and
     * {@code consumer.poll()}), where the message object does not exist at method entry. On normal
     * return, records a retrospective server span covering the call's elapsed duration.
     *
     * <p>{@code returned} is placed first in the parameter list because the return value sits on
     * top of the operand stack at {@code ARETURN}, allowing a simple {@code DUP} without allocating
     * an extra local variable slot. Exception exits still use {@link #onExit}.
     */
    public static void onExitTraced(Object returned, int probeId, int eventType, long token,
                                    boolean threw) {
        exit(returned, probeId, eventType, token, threw);
    }

    private static void exit(Object returned, int probeId, int eventType, long token,
                             boolean threw) {
        if (probeId < 0 || probeId >= MAX_PROBES) {
            return;
        }
        if (token == 0) {
            // Decrement nesting depth even when token == 0 because onEnter incremented it.
            if (recording) {
                try {
                    Local local = LOCAL.get();
                    if (local.depth[probeId] > 0) {
                        local.depth[probeId]--;
                    }
                } catch (Throwable ignored) {
                    // Swallow to protect application thread
                }
            }
            return;
        }
        try {
            Local local = LOCAL.get();
            if (local.depth[probeId] > 0) {
                local.depth[probeId]--;
            }
            // Always restore the enclosing split context, including on exception exits; otherwise
            // a throwing endpoint would taint all subsequent SQL events on the reused thread.
            int split = local.enclosingSplit[probeId];
            local.currentSplit = split;
            publishSplit(split);

            long elapsed = System.nanoTime() - (token & ~1L);
            if (COUNT_ONLY) {
                eventCount.incrementAndGet();
                totalNanos.addAndGet(elapsed);
            }
            // Low 8 bits of flags store the event type; bit 8 marks exception exit.
            // Close any pushed trace span BEFORE calling sink.record (including on exception exits):
            // sink.record performs a JNI call without internal exception handling, and skipping
            // TraceContext.exit() would corrupt the thread's span stack for all subsequent spans.
            // TraceContext.exit() guards against exceptions internally.
            if (local.tracePushed[probeId]) {
                local.tracePushed[probeId] = false;
                TraceContext.exit();
            }
            if (returned != null) {
                traceExitFromReturn(probeId, eventType, returned, local.payloadIdx[probeId],
                        elapsed);
            }
            // A negative eventType indicates that the actual event type was attached dynamically
            // alongside the payload and loaded on entry (see onEnterAttachedTyped).
            int type = eventType < 0 ? local.attachedEventType[probeId] : eventType;
            int flags = (type & 0xFF) | (threw ? FLAG_THREW : 0);
            sink.record(probeId, flags, local.payloadIdx[probeId], split, elapsed);
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    /**
     * Records retrospective server trace spans extracted from a method's return value.
     *
     * <p>Records spans only when at least one {@code traceparent} header is actually present;
     * untraced messages produce zero spans rather than thousands of unrelated single-span traces.
     *
     * <p><b>A single return value may carry multiple traces</b>: one Kafka {@code poll()} can
     * return a batch of records produced by several upstream services. Recording a span per
     * {@code traceparent} keeps every upstream trace connected. Because the {@code poll()} duration
     * cannot be subdivided across records in the batch, all spans share {@code elapsed} and spans
     * after the first increment {@code trace.batchShared}.
     */
    private static void traceExitFromReturn(int probeId, int eventType, Object returned,
                                            int payloadIdx, long elapsed) {
        int[] kinds = traceKinds;
        if (probeId >= kinds.length || kinds[probeId] == Probe.TRACE_NONE) {
            return;
        }
        try {
            Probe[] probes = payloadResolvers;
            Probe probe = probeId < probes.length ? probes[probeId] : null;
            if (probe == null || probe.traceKind(eventType) != Probe.TRACE_SERVER) {
                return;
            }
            String[] headers = probe.readTraceparents(returned);
            if (headers == null || headers.length == 0) {
                return;
            }
            for (int i = 0; i < headers.length; i++) {
                if (headers[i] == null) {
                    continue;
                }
                TraceContext.recordServer(headers[i], payloadIdx, elapsed);
                if (i > 0) {
                    TraceContext.noteBatchShared();
                }
            }
        } catch (Throwable ignored) {
            // Reading message headers invokes application code; never propagate exceptions
        }
    }

    /**
     * Injects a {@code traceparent} header without recording a probe event.
     *
     * <p>Used when header mutation and accurate latency measurement live on different methods (for
     * example, {@code KafkaProducer.send} can mutate record headers but returns asynchronously
     * after enqueueing, while actual wait latency is measured elsewhere).
     *
     * <p>If no active span exists on the current thread (e.g. a background scheduled job sending a
     * message), opens a temporary client span for the duration of this call so downstream consumers
     * can still correlate with this process's snapshot.
     *
     * @return non-zero bitmask token when entered (and possibly opened a span), passed to
     *         {@link #onTraceInjectExit}
     */
    public static long onTraceInject(int probeId, int eventType, Object target) {
        if (!recording || target == null || !TraceContext.isEnabled()) {
            return 0;
        }
        if (probeId < 0 || probeId >= MAX_PROBES) {
            return 0;
        }
        try {
            Probe[] probes = payloadResolvers;
            Probe probe = probeId < probes.length ? probes[probeId] : null;
            if (probe == null) {
                return 0;
            }
            Local local = LOCAL.get();
            // Skip nested overloads when an outer frame is already injecting headers on this probe.
            // Bit 0 marks entry so onTraceInjectExit decrements injectDepth.
            if (local.injectDepth[probeId]++ > 0) {
                return NESTED_INJECT;
            }
            long opened = 0;
            String header = TraceContext.currentTraceparent();
            if (header == null) {
                // No active span on this thread yet; start a root client span for this hop.
                // Resolve payload only on this cold branch so the common path pays zero cost.
                int payloadIdx = payloadIndexOf(probe, probeId, eventType, target);
                if (!TraceContext.enterClient(payloadIdx)) {
                    // Span could not be opened (likely max nesting depth), but injectDepth was
                    // already incremented so return ENTERED_INJECT to balance it on exit.
                    return ENTERED_INJECT;
                }
                opened = OPENED_SPAN;
                header = TraceContext.currentTraceparent();
            }
            if (header != null) {
                if (probe.writeTraceparent(target, header)) {
                    TraceContext.noteInjected();
                } else {
                    TraceContext.noteInjectFailed();
                }
            }
            return opened | ENTERED_INJECT;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Token bit: this frame incremented {@code injectDepth} and must decrement it on exit. */
    private static final long ENTERED_INJECT = 1L;
    /** Token bitmask for nested overload calls: nothing injected, only decrement depth on exit. */
    private static final long NESTED_INJECT = ENTERED_INJECT;
    /** Token bit: this frame opened a temporary trace span that must be closed on exit. */
    private static final long OPENED_SPAN = 2L;

    /** Closes any temporary span opened by {@link #onTraceInject} and decrements {@code injectDepth}. */
    public static void onTraceInjectExit(int probeId, long token) {
        if (token == 0 || probeId < 0 || probeId >= MAX_PROBES) {
            return;
        }
        try {
            Local local = LOCAL.get();
            if (local.injectDepth[probeId] > 0) {
                local.injectDepth[probeId]--;
            }
            if ((token & OPENED_SPAN) != 0) {
                TraceContext.exit();
            }
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    private static int payloadIndexOf(Probe probe, int probeId, int eventType, Object source) {
        try {
            String payload = probe.resolvePayload(eventType, source);
            if (payload == null) {
                return 0;
            }
            int[] kinds = payloadKinds;
            int kind = probeId < kinds.length ? kinds[probeId] : ProbePayloadCache.KIND_RAW;
            return ProbePayloadCache.idOf(payload, kind);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Captures an incoming {@code traceparent} header for deferred span creation.
     *
     * <p>Used by the gRPC server probe, where request {@code Metadata} is available only in
     * {@code startCall(ServerCall, Metadata)} while the server span opens later in
     * {@code onHalfClose()}.
     */
    public static void onTraceCapture(int probeId, Object key, Object source) {
        if (!recording || key == null || source == null || !TraceContext.isEnabled()) {
            return;
        }
        try {
            Probe[] probes = payloadResolvers;
            Probe probe = probeId >= 0 && probeId < probes.length ? probes[probeId] : null;
            if (probe == null) {
                return;
            }
            TRACE_HEADERS.put(key, probe.captureTraceparent(source));
        } catch (Throwable ignored) {
            // Reading headers invokes application code; never propagate exceptions
        }
    }

    /** Removes and returns the header previously stored by {@link #onTraceCapture}, or {@code null}. */
    public static String takeTraceHeader(Object key) {
        try {
            return TRACE_HEADERS.take(key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Returns the number of captured inbound trace headers awaiting consumption; for tests and logs. */
    public static int pendingTraceHeaders() {
        return TRACE_HEADERS.size();
    }

    private static final TraceHeaderTable TRACE_HEADERS = new TraceHeaderTable();

    // ------------------------------------------------------------------
    // Asynchronous calls: request dispatch and completion occur across separate method calls/threads
    // ------------------------------------------------------------------

    /**
     * In-flight asynchronous requests keyed by the per-request application correlation object;
     * see {@link AsyncPendingTable}.
     */
    private static final AsyncPendingTable ASYNC_PENDING = new AsyncPendingTable();

    /** Total asynchronous requests issued, per probe ID. */
    private static final AtomicLong[] asyncIssuedCounts = newCounters();
    /** Total asynchronous requests paired with a completion; {@code issued - paired} gives unanswered requests. */
    private static final AtomicLong[] asyncPairedCounts = newCounters();

    public static long asyncIssued(int probeId) {
        return probeId >= 0 && probeId < MAX_PROBES ? asyncIssuedCounts[probeId].get() : 0;
    }

    public static long asyncPaired(int probeId) {
        return probeId >= 0 && probeId < MAX_PROBES ? asyncPairedCounts[probeId].get() : 0;
    }

    /** Returns the number of currently in-flight asynchronous requests awaiting completion. */
    public static int asyncPending() {
        return ASYNC_PENDING.size();
    }

    /** Returns the number of asynchronous requests dropped because the pending table hit its capacity cap. */
    public static long asyncOverflow() {
        return ASYNC_PENDING.overflowCount();
    }

    /**
     * Marks the start of an asynchronous request dispatch. Returns a timestamp token to pass to
     * {@link #onAsyncBind} on method exit.
     *
     * <p>Captures only {@code System.nanoTime()} at entry because eligibility and payload
     * resolution are cheaper to evaluate together with the correlation key at method return.
     */
    public static long onAsyncBegin(int probeId) {
        if (!recording) {
            return 0;
        }
        return System.nanoTime() | 1L;  // Ensure non-zero token
    }

    /**
     * Binds a newly dispatched asynchronous request to {@code key} so completion can measure the
     * full round-trip duration.
     *
     * <p>{@code key} is the per-request correlation object held by the application (such as a
     * {@code CompletionStage} returned by Cassandra {@code executeAsync()} or a JAX-WS
     * {@code Response}). It must be unique per in-flight request.
     *
     * <h2>Two completion mechanisms</h2>
     *
     * <p>When {@code key} implements {@link java.util.concurrent.CompletionStage}, a
     * {@code whenComplete} callback is attached directly without inserting into
     * {@link AsyncPendingTable}, avoiding table maintenance and abandoned entries.
     *
     * <p>Otherwise (e.g. plain {@code Future} or JAX-WS {@code Response} lacking completion
     * callbacks), the pending record is stored in {@link AsyncPendingTable} until the completion
     * hook invokes {@link #onAsyncEnd}.
     *
     * <h2>Suppressing inner async dispatch inside synchronous wrappers</h2>
     *
     * <p>Many drivers implement synchronous calls on top of their async pipeline (for example,
     * Cassandra {@code CqlRequestSyncProcessor.process} delegates to the async processor and
     * blocks). When {@code local.depth[probeId] > 0}, an enclosing synchronous call on the same
     * probe is already timing the full round trip, so the inner async bind is skipped to prevent
     * double counting.
     */
    public static void onAsyncBind(Object key, int probeId, int eventType, Object payloadSource,
                                   long token) {
        if (token == 0 || key == null || !recording) {
            return;
        }
        if (probeId < 0 || probeId >= MAX_PROBES) {
            return;
        }
        try {
            Local local = LOCAL.get();
            if (local.depth[probeId] > 0) {
                return;  // Enclosing synchronous call on the same probe is already timing this round trip
            }
            if (throttled(local, probeId)) {
                throttledCounts[probeId].incrementAndGet();
                return;
            }
            String payload = null;
            try {
                Probe[] probes = payloadResolvers;
                if (probeId < probes.length && probes[probeId] != null) {
                    payload = probes[probeId].resolvePayload(eventType, payloadSource);
                }
            } catch (Throwable ignored) {
                // Resolving a payload invokes application code; never propagate exceptions
            }
            int[] kinds = payloadKinds;
            int kind = probeId < kinds.length ? kinds[probeId] : ProbePayloadCache.KIND_RAW;
            AsyncPendingTable.Pending record = new AsyncPendingTable.Pending(probeId, eventType,
                    ProbePayloadCache.idOf(payload, kind), local.currentSplit,
                    token & ~1L);
            asyncIssuedCounts[probeId].incrementAndGet();
            if (key instanceof java.util.concurrent.CompletionStage) {
                ((java.util.concurrent.CompletionStage<?>) key)
                        .whenComplete((result, error) -> finishAsync(record, error != null));
                return;
            }
            ASYNC_PENDING.put(key, record);
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    /**
     * Completes an asynchronous request tracked in {@link AsyncPendingTable} and records an event
     * covering the full round-trip latency.
     *
     * <p>Injected at completion points such as JAX-WS {@code AsyncResponseImpl.set(result, error)}.
     * Does nothing if {@code key} has no pending entry (e.g. probe attached mid-flight or outer
     * synchronous call suppressed binding).
     */
    public static void onAsyncEnd(int probeId, Object key) {
        if (!recording || key == null) {
            return;
        }
        try {
            AsyncPendingTable.Pending record = ASYNC_PENDING.take(key);
            if (record != null) {
                finishAsync(record, false);
            }
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    /**
     * Emits a probe event for a paired asynchronous request.
     *
     * <p>Executes on the <b>completion thread</b> rather than the dispatch thread, so it touches no
     * thread-local state: both {@code payloadIdx} and {@code splitIdx} were captured at dispatch
     * time on {@code record}.
     */
    private static void finishAsync(AsyncPendingTable.Pending record, boolean threw) {
        try {
            long elapsed = System.nanoTime() - record.startNanos;
            if (COUNT_ONLY) {
                eventCount.incrementAndGet();
                totalNanos.addAndGet(elapsed);
            }
            asyncPairedCounts[record.probeId].incrementAndGet();
            int flags = (record.eventType & 0xFF) | (threw ? FLAG_THREW : 0);
            sink.record(record.probeId, flags, record.payloadIdx, record.splitIdx, elapsed);
        } catch (Throwable ignored) {
            // Runs on an application callback thread; never propagate exceptions
        }
    }

    // ------------------------------------------------------------------
    // Streaming calls: one request followed by incremental chunks and a terminal close/error signal
    // ------------------------------------------------------------------

    /** Active in-flight streams keyed by the per-stream listener or correlation object; see {@link StreamTable}. */
    private static final StreamTable STREAMS = new StreamTable();

    /** Total streams opened, per probe ID. */
    private static final AtomicLong[] streamOpenedCounts = newCounters();
    /** Streams closed normally, per probe ID. */
    private static final AtomicLong[] streamClosedCounts = newCounters();
    /** Streams terminated with an error, per probe ID ({@code opened - closed - failed} gives unfinished streams). */
    private static final AtomicLong[] streamFailedCounts = newCounters();
    /** Total stream items/chunks received, per probe ID. */
    private static final AtomicLong[] streamItemCounts = newCounters();
    /**
     * Cumulative time-to-first-item in nanoseconds across streams that received at least one item.
     *
     * <p>For LLM streaming calls this captures time-to-first-token (queueing and prompt prefill),
     * distinct from total stream duration which depends on output token count.
     */
    private static final AtomicLong[] streamFirstItemNanos = newCounters();

    public static long streamOpened(int probeId) {
        return probeId >= 0 && probeId < MAX_PROBES ? streamOpenedCounts[probeId].get() : 0;
    }

    static int grpcScopeType(int probeId, int fallback) {
        Local local = LOCAL.get();
        return probeId >= 0 && probeId < MAX_PROBES && local.streamScopeDepth[probeId] > 0
                ? local.streamScopeEventType[probeId] : fallback;
    }

    static int currentSplit() { return LOCAL.get().currentSplit; }

    static void grpcOpened(int id, int type) {
        if (type >= GrpcClientProbe.EVENT_SERVER_STREAM) streamOpenedCounts[id].incrementAndGet();
    }

    static void grpcReceived(int id, int type) {
        if (type >= GrpcClientProbe.EVENT_SERVER_STREAM) streamItemCounts[id].incrementAndGet();
    }

    static void grpcFinished(int id, int type, int payload, int split, long duration, long firstItem, boolean failed) {
        if (type >= GrpcClientProbe.EVENT_SERVER_STREAM) {
            (failed ? streamFailedCounts[id] : streamClosedCounts[id]).incrementAndGet();
            streamFirstItemNanos[id].addAndGet(firstItem);
        }
        if (COUNT_ONLY) { eventCount.incrementAndGet(); totalNanos.addAndGet(duration); }
        try { sink.record(id, (type & 0xff) | (failed ? FLAG_THREW : 0), payload, split, duration); }
        catch (Throwable ignored) { }
    }

    public static long streamClosed(int probeId) {
        return probeId >= 0 && probeId < MAX_PROBES ? streamClosedCounts[probeId].get() : 0;
    }

    public static long streamFailed(int probeId) {
        return probeId >= 0 && probeId < MAX_PROBES ? streamFailedCounts[probeId].get() : 0;
    }

    public static long streamItems(int probeId) {
        return probeId >= 0 && probeId < MAX_PROBES ? streamItemCounts[probeId].get() : 0;
    }

    public static long streamFirstItemNanos(int probeId) {
        return probeId >= 0 && probeId < MAX_PROBES ? streamFirstItemNanos[probeId].get() : 0;
    }

    /** Returns the number of currently open streams awaiting completion. */
    public static int streamPending() {
        return STREAMS.size();
    }

    /** Returns the number of streams dropped because {@link StreamTable} reached its capacity limit. */
    public static long streamOverflow() {
        return STREAMS.overflowCount();
    }

    /**
     * Enters a streaming call's initiation scope. Returns a non-zero token to pass to
     * {@link #onStreamScopeExit} on method exit.
     *
     * <p>Resolves the payload and event type once and stashes them in thread-local scope slots for
     * a downstream {@link #onStreamBind} call within the same call stack. Does not record an event
     * or measure duration here because the initiation method returns as soon as the stream is
     * dispatched while chunks and completion arrive asynchronously.
     *
     * <p>Reentrant inner scopes only increment {@code streamScopeDepth} so the outermost scope's
     * payload is preserved.
     *
     * @return {@code 0} if not active, or non-zero when {@link #onStreamScopeExit} must balance depth
     */
    public static long onStreamScope(int probeId, int eventType, Object payloadSource) {
        if (!recording) {
            return 0;
        }
        try {
            if (probeId < 0 || probeId >= MAX_PROBES) {
                return 0;
            }
            Local local = LOCAL.get();
            if (local.streamScopeDepth[probeId]++ > 0) {
                return 1L;  // Inner reentrant scope: outer payload stays intact; exit only decrements depth
            }
            String payload = null;
            try {
                Probe[] probes = payloadResolvers;
                if (probeId < probes.length && probes[probeId] != null) {
                    payload = probes[probeId].resolvePayload(eventType, payloadSource);
                }
            } catch (Throwable ignored) {
                // Resolving a payload invokes application code; never propagate exceptions
            }
            int[] kinds = payloadKinds;
            int kind = probeId < kinds.length ? kinds[probeId] : ProbePayloadCache.KIND_RAW;
            local.streamScopePayloadIdx[probeId] = ProbePayloadCache.idOf(payload, kind);
            local.streamScopeEventType[probeId] = eventType;
            return 2L;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Populates the payload slot of an already-open outer stream initiation scope.
     *
     * <p>Used when the outer initiation method does not have access to the payload argument, which
     * only appears deeper in the call stack (for example, gRPC async streaming where
     * {@code MethodDescriptor} first appears in {@code newStream(MethodDescriptor, ...)}).
     *
     * <p><b>Does nothing when no outer scope is open</b> so shared lower-level methods invoked by
     * unrelated libraries do not populate stray payloads.
     */
    public static void onStreamScopeFill(int probeId, int eventType, Object payloadSource) {
        if (!recording) {
            return;
        }
        try {
            if (probeId < 0 || probeId >= MAX_PROBES) {
                return;
            }
            Local local = LOCAL.get();
            if (local.streamScopeDepth[probeId] <= 0) {
                return;
            }
            String payload = null;
            try {
                Probe[] probes = payloadResolvers;
                if (probeId < probes.length && probes[probeId] != null) {
                    payload = probes[probeId].resolvePayload(eventType, payloadSource);
                }
            } catch (Throwable ignored) {
                // Resolving a payload invokes application code; never propagate exceptions
            }
            if (payload == null) {
                // Do not overwrite an already-populated outer payload with null
                return;
            }
            int[] kinds = payloadKinds;
            int kind = probeId < kinds.length ? kinds[probeId] : ProbePayloadCache.KIND_RAW;
            local.streamScopePayloadIdx[probeId] = ProbePayloadCache.idOf(payload, kind);
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    /** Exits a stream initiation scope, decrementing depth and clearing scope slots on outermost exit. */
    public static void onStreamScopeExit(int probeId, long token) {
        if (token == 0) {
            return;
        }
        try {
            if (probeId < 0 || probeId >= MAX_PROBES) {
                return;
            }
            Local local = LOCAL.get();
            if (local.streamScopeDepth[probeId] > 0 && --local.streamScopeDepth[probeId] == 0) {
                local.streamScopePayloadIdx[probeId] = 0;
                local.streamScopeEventType[probeId] = 0;
            }
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    /**
     * Registers an in-flight stream keyed by {@code key}.
     *
     * <p>Payload and event type are determined in priority order:
     *
     * <ol>
     *   <li>If the current thread is inside a stream initiation scope for {@code probeId}, reuse
     *       the scope's pre-resolved payload and event type.</li>
     *   <li>Otherwise, if the interception plan carries an explicit event type
     *       ({@code eventType >= 0}), resolve the payload directly from {@code payloadSource}.</li>
     *   <li>If neither is present, ignore the stream: the dispatch point is typically a shared HTTP
     *       client method also called by unrelated libraries.</li>
     * </ol>
     *
     * <p>Start time {@code token} comes from {@link #onAsyncBegin}.
     */
    public static void onStreamBind(Object key, int probeId, int eventType, Object payloadSource,
                                    long token) {
        if (token == 0 || key == null || !recording) {
            return;
        }
        if (probeId < 0 || probeId >= MAX_PROBES) {
            return;
        }
        try {
            Local local = LOCAL.get();
            int payloadIdx;
            int type;
            if (local.streamScopeDepth[probeId] > 0) {
                payloadIdx = local.streamScopePayloadIdx[probeId];
                type = local.streamScopeEventType[probeId];
            } else if (eventType >= 0) {
                String payload = null;
                try {
                    Probe[] probes = payloadResolvers;
                    if (probeId < probes.length && probes[probeId] != null) {
                        payload = probes[probeId].resolvePayload(eventType, payloadSource);
                    }
                } catch (Throwable ignored) {
                    // Resolving a payload invokes application code; never propagate exceptions
                }
                int[] kinds = payloadKinds;
                int kind = probeId < kinds.length ? kinds[probeId] : ProbePayloadCache.KIND_RAW;
                payloadIdx = ProbePayloadCache.idOf(payload, kind);
                type = eventType;
            } else {
                return;  // No enclosing stream scope and no explicit event type: out-of-scope stream
            }
            if (throttled(local, probeId)) {
                throttledCounts[probeId].incrementAndGet();
                return;
            }
            StreamTable.Open record = new StreamTable.Open(probeId, type, payloadIdx,
                    local.currentSplit, token & ~1L);
            if (STREAMS.open(key, record)) {
                streamOpenedCounts[probeId].incrementAndGet();
            }
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    /**
     * Wraps a returned stream object via the probe and binds an in-flight stream record.
     *
     * <p>Because this replaces the object returned to application code, every failure mode falls
     * back conservatively to returning the original unwrapped object:
     *
     * <ul>
     *   <li>When not recording, when {@code probeId} is invalid, or when {@code returned == null},
     *       returns {@code returned} untouched without calling the probe.</li>
     *   <li>If {@link Probe#wrapStream} throws or returns {@code null}, returns {@code returned}
     *       untouched and records nothing.</li>
     *   <li>Wraps <i>before</i> registering in {@link StreamTable} so a failed wrap never leaves an
     *       orphaned entry in the table.</li>
     * </ul>
     *
     * <p>Allocates a dedicated identity token {@code key} rather than keying on {@code returned},
     * because the wrapper handed back to application code may be a distinct instance while probe
     * callbacks close over {@code key}.
     *
     * @param returned original stream object produced by the target method
     * @param token    entry timestamp captured by {@link #onAsyncBegin}
     * @return wrapped stream object (or {@code returned} if wrapping was skipped or failed)
     */
    public static Object onStreamWrap(Object returned, int probeId, int eventType,
                                      Object payloadSource, long token) {
        if (returned == null || !recording || probeId < 0 || probeId >= MAX_PROBES) {
            return returned;
        }
        try {
            Probe[] probes = payloadResolvers;
            if (probeId >= probes.length || probes[probeId] == null) {
                return returned;
            }
            Object key = new Object();
            Object wrapped;
            try {
                wrapped = probes[probeId].wrapStream(probeId, eventType, returned, key);
            } catch (Throwable ignored) {
                // Never let stream wrapping break application code; fall back to original object
                return returned;
            }
            if (wrapped == null) {
                return returned;
            }
            onStreamBind(key, probeId, eventType, payloadSource, token);
            return wrapped;
        } catch (Throwable ignored) {
            return returned;
        }
    }

    /**
     * Records receipt of a single stream item/chunk. Runs on the callback thread without touching
     * thread-local state.
     *
     * <p>No-op if {@code key} is unknown (e.g. stream was not tracked, was throttled, or belongs to
     * an inner wrapped listener).
     */
    public static void onStreamItem(int probeId, Object key) {
        if (!recording || key == null) {
            return;
        }
        try {
            if (STREAMS.noteItem(key, System.nanoTime())
                    && probeId >= 0 && probeId < MAX_PROBES) {
                streamItemCounts[probeId].incrementAndGet();
            }
        } catch (Throwable ignored) {
            // Swallow to protect application thread
        }
    }

    /**
     * Completes an in-flight stream and records a single event spanning from dispatch to stream end.
     *
     * <p>Handles both normal close and error termination; if a client invokes both {@code onError}
     * and {@code onClose} for the same stream, only the first call removes the entry and emits an
     * event.
     *
     * @param failed {@code true} if the stream terminated with an error
     */
    public static void onStreamEnd(int probeId, Object key, boolean failed) {
        if (!recording || key == null) {
            return;
        }
        try {
            StreamTable.Open record = STREAMS.close(key);
            if (record == null) {
                return;
            }
            long now = System.nanoTime();
            long elapsed = now - record.startNanos;
            if (COUNT_ONLY) {
                eventCount.incrementAndGet();
                totalNanos.addAndGet(elapsed);
            }
            int id = record.probeId;
            if (failed) {
                streamFailedCounts[id].incrementAndGet();
            } else {
                streamClosedCounts[id].incrementAndGet();
            }
            if (record.firstItemNanos != 0) {
                streamFirstItemNanos[id].addAndGet(record.firstItemNanos - record.startNanos);
            }
            int flags = (record.eventType & 0xFF) | (failed ? FLAG_THREW : 0);
            sink.record(id, flags, record.payloadIdx, record.splitIdx, elapsed);
        } catch (Throwable ignored) {
            // Runs on an application callback thread; never propagate exceptions
        }
    }

    /** Event flag bit indicating exception/error exit; matches {@code kProbeFlagThrew} on the native side. */
    public static final int FLAG_THREW = 1 << 8;

    // Descriptors referenced directly by bytecode emission; keep synchronized with ProbeTransformer.
    public static final String INTERNAL_NAME = "io/vlinx/profiler/agent/probe/ProbeRuntime";
    public static final String ON_ENTER_DESC = "(IILjava/lang/String;)J";
    public static final String ON_ENTER_OBJECT_DESC = "(IILjava/lang/Object;)J";
    public static final String ON_ENTER_ATTACHED_DESC = "(IILjava/lang/Object;)J";
    public static final String ON_ATTACH_DESC = "(ILjava/lang/Object;Ljava/lang/String;)V";
    public static final String ON_ATTACH_OBJECT_DESC =
            "(ILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V";
    public static final String ON_CONTROL_OPEN_DESC = "(ILjava/lang/Object;Ljava/lang/String;)V";
    public static final String ON_CONTROL_CLOSE_DESC = "(ILjava/lang/Object;)V";
    public static final String ON_EXIT_DESC = "(IIJZ)V";
    public static final String ON_ENTER_OBJECT2_DESC =
            "(IILjava/lang/Object;Ljava/lang/Object;)J";
    public static final String ON_EXIT_TRACED_DESC = "(Ljava/lang/Object;IIJZ)V";
    public static final String ON_TRACE_INJECT_DESC = "(IILjava/lang/Object;)J";
    public static final String ON_TRACE_INJECT_EXIT_DESC = "(IJ)V";
    public static final String ON_TRACE_CAPTURE_DESC =
            "(ILjava/lang/Object;Ljava/lang/Object;)V";
    public static final String ON_ENTER_ATTACHED_TYPED_DESC = "(IILjava/lang/Object;)J";
    public static final String ON_ATTACH_TYPED_DESC =
            "(IILjava/lang/Object;Ljava/lang/Object;)V";
    public static final String ON_ASYNC_BEGIN_DESC = "(I)J";
    public static final String ON_ASYNC_BIND_DESC = "(Ljava/lang/Object;IILjava/lang/Object;J)V";
    public static final String ON_ASYNC_END_DESC = "(ILjava/lang/Object;)V";
    public static final String ON_STREAM_SCOPE_DESC = "(IILjava/lang/Object;)J";
    public static final String ON_STREAM_SCOPE_FILL_DESC = "(IILjava/lang/Object;)V";
    public static final String ON_STREAM_SCOPE_EXIT_DESC = "(IJ)V";
    public static final String ON_STREAM_BIND_DESC = "(Ljava/lang/Object;IILjava/lang/Object;J)V";
    public static final String ON_STREAM_ITEM_DESC = "(ILjava/lang/Object;)V";
    public static final String ON_STREAM_END_DESC = "(ILjava/lang/Object;Z)V";
    public static final String ON_STREAM_WRAP_DESC =
            "(Ljava/lang/Object;IILjava/lang/Object;J)Ljava/lang/Object;";
}
