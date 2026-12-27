package io.vlinx.profiler.agent.probe;

/**
 * Defines what a probe intercepts and what telemetry or Call Tree metadata it records.
 *
 * <p>Probes operate in two primary modes corresponding to JProfiler's probe model:
 *
 * <p><b>Payload</b>: records an event description and duration at an invocation site (for example,
 * the JDBC probe recording the SQL statement on {@code Statement.execute}), answering what an
 * operation did and how long it took.
 *
 * <p><b>Split</b>: partitions the Call Tree at an execution entry point (for example, the HTTP
 * server probe splitting a combined Call Tree by request URI), attributing downstream CPU and
 * probe activity to each endpoint.
 *
 * <p>Both modes compose naturally: in a typical web service, the HTTP probe splits the Call Tree
 * by endpoint while the JDBC probe records SQL payloads underneath each split.
 */
public interface Probe {

    /** Internal probe identifier and configuration key, e.g. {@code jdbc}. */
    String name();

    /** Human-readable display name shown in the UI. */
    String displayName();

    /**
     * Returns the payload normalization kind applied to strings recorded by this probe.
     *
     * <p>Without normalization, payloads containing literals (such as {@code where id=1} vs.
     * {@code where id=2}) would each form a separate bucket. Normalization runs in the agent so
     * hundreds of thousands of raw literal strings are not transmitted or stored in the snapshot.
     *
     * @return one of {@link ProbePayloadCache}'s {@code KIND_*} constants
     */
    default int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    /**
     * Fast pre-check deciding whether this probe may instrument the named class.
     *
     * <p>{@code internalClassName} uses JVM internal slash-separated notation. Invoked for
     * <b>every loaded class</b>, so implementations must avoid regular expressions and collection
     * scans in favor of simple prefix or equality checks.
     */
    boolean matchesClass(String internalClassName);

    /**
     * Secondary class check invoked after reading the class file header.
     *
     * <p>{@link #matchesClass} only sees the class name. Some interception targets live on
     * anonymous inner classes (such as {@code StreamingRequestExecutor$2} in LangChain4j, whose
     * numeric suffix shifts whenever lambdas change). Providing {@code superName} and
     * {@code interfaces} allows matching by implemented interface instead.
     *
     * <p>Invoked only for classes already accepted by {@link #matchesClass}. All names use JVM
     * internal slash-separated notation.
     */
    default boolean matchesClassHeader(String internalClassName, String superName,
                                       String[] interfaces) {
        return true;
    }

    /**
     * Whether this probe splits the Call Tree so nested events carry its split context
     * (for example, associating every SQL query with its enclosing HTTP request endpoint).
     */
    default boolean isSplit() {
        return false;
    }

    /**
     * Extracts a human-readable description for a newly opened Control Object (e.g. a JDBC URL).
     *
     * <p>Like {@link #resolvePayload}, this runs on the target thread and must only call
     * side-effect-free getters with fixed signatures.
     */
    default String describeControlObject(Object controlObject) {
        return null;
    }

    /**
     * Extracts a payload string from an argument or receiver of an intercepted method.
     *
     * <p>Used when {@link InterceptPlan#payloadObjectArgIndex} selects an object rather than a
     * direct {@link String} argument (e.g. extracting the request URI from {@code ServletRequest}).
     *
     * <p>Because this executes target application methods on the hot path, implementations must
     * invoke only side-effect-free getters with known signatures and must never call arbitrary
     * {@code toString()} implementations. Exceptions are caught by the caller.
     */
    default String resolvePayload(Object source) {
        return null;
    }

    /**
     * Extracts a payload string from {@code source} given the {@code eventType}.
     *
     * <p>Built-in probes usually share a single extraction strategy, whereas custom probes can
     * define multiple method rules with distinct {@link PayloadChain}s indexed by {@code eventType}.
     */
    default String resolvePayload(int eventType, Object source) {
        return resolvePayload(source);
    }

    /**
     * Extracts a payload string from <b>two</b> arguments of an intercepted method.
     *
     * <p>Used with {@link InterceptPlan#ATTACH_STORE_OBJECT} when neither argument suffices alone
     * (for example, Jedis {@code sendCommand(Command, byte[]...)} where the command verb is in
     * argument 0 and the Redis key is in argument 1).
     */
    default String resolvePayload(Object first, Object second) {
        return resolvePayload(first);
    }

    /**
     * Publishes probe-accumulated summary metrics into snapshot {@code META} entries during shutdown.
     *
     * <p>Most probes rely solely on the event stream, but some metrics (such as LLM token counts
     * in the AI probe) only become available asynchronously and are flushed once at exit.
     *
     * @param probeId numeric ID assigned to this probe for constructing {@code META} keys
     */
    default void publishStats(int probeId) {
    }

    /** Not a cross-process Request Tracing boundary. */
    int TRACE_NONE = 0;
    /** Inbound server boundary: extracts {@code traceparent} from incoming headers. */
    int TRACE_SERVER = 1;
    /** Outbound client boundary: injects {@code traceparent} into outgoing headers. */
    int TRACE_CLIENT = 2;
    /**
     * Outbound client boundary whose header injection occurs in a lower layer.
     *
     * <p>Used by gRPC client calls: duration is measured on {@code ClientCalls.blockingUnaryCall},
     * which does not accept {@code Metadata}, while header injection happens down in
     * {@code ClientCallImpl.start}. Marking the timing site as {@code TRACE_CLIENT_ELSEWHERE}
     * opens the client span without falsely incrementing {@code trace.injectFailed}.
     */
    int TRACE_CLIENT_ELSEWHERE = 3;

    /**
     * Returns whether and how this probe participates as a cross-process Request Tracing boundary.
     *
     * <p>Queried only when {@code trace=true} is enabled in agent arguments.
     */
    default int traceKind() {
        return TRACE_NONE;
    }

    /**
     * Returns the Request Tracing boundary direction for a specific {@code eventType}.
     *
     * <p>Needed for bidirectional probes like JMS where {@code send} is an outbound client
     * boundary and {@code receive} is an inbound server boundary within the same probe.
     */
    default int traceKind(int eventType) {
        return traceKind();
    }

    /**
     * Reads {@code traceparent} from an inbound request carrier, or returns {@code null} if absent.
     */
    default String readTraceparent(Object source) {
        return null;
    }

    /**
     * Reads all distinct {@code traceparent} headers carried by an inbound batch.
     *
     * <p>Required for batch consumers such as Kafka {@code poll()}, where one batch of records may
     * continue multiple upstream traces. Returned values <b>must be deduplicated</b> so a batch of
     * 100 messages from the same trace does not emit 100 duplicate spans.
     *
     * @return distinct {@code traceparent} values, or {@code null} / empty array if none found
     */
    default String[] readTraceparents(Object source) {
        String single = readTraceparent(source);
        return single == null ? null : new String[]{single};
    }

    /**
     * Injects {@code traceparent} into an outbound request carrier.
     *
     * <p>Only adds the trace header when tracing is explicitly enabled. If the request object is
     * immutable (such as an already-built OkHttp {@code Request} or {@code java.net.http.HttpRequest}),
     * returns {@code false} without mutating internal state.
     *
     * @return {@code true} if the header was written
     */
    default boolean writeTraceparent(Object target, String traceparent) {
        return false;
    }

    /**
     * Captures {@code traceparent} from a carrier that is only accessible ahead of handler execution.
     *
     * <p>Used by gRPC server calls where inbound {@code Metadata} is passed to
     * {@code ServerCallHandler.startCall}, whereas user code executes later inside
     * {@code onHalfClose()} on a listener without access to {@code Metadata}.
     */
    default String captureTraceparent(Object source) {
        return readTraceparent(source);
    }

    /**
     * Wraps a streaming return value so item emission and stream completion are reported back to
     * {@link ProbeRuntime}. Invoked only for {@link InterceptPlan#KIND_STREAM_WRAP}.
     *
     * <p>Contract: <b>the returned stream must preserve identical elements, ordering, errors, and
     * backpressure semantics</b>, adding only observation callbacks. If wrapping is not possible,
     * return {@code returned} unchanged; never return {@code null} or throw.
     *
     * <p>Callbacks report items via {@code ProbeRuntime.onStreamItem(probeId, key)} and terminal
     * completion (normal completion, error, or cancellation) exactly once via
     * {@code ProbeRuntime.onStreamEnd(probeId, key, failed)}.
     *
     * @param probeId   numeric ID of this probe in the active session
     * @param eventType probe-defined event type code
     * @param returned  original stream object returned by the target method
     * @param key       unique per-stream correlation key allocated by the runtime
     * @return wrapped stream object, or {@code returned} if wrapping could not be applied
     */
    default Object wrapStream(int probeId, int eventType, Object returned, Object key) {
        return returned;
    }

    /**
     * Determines whether and how to instrument the specified method.
     *
     * @return an {@link InterceptPlan}, or {@code null} if the method should not be instrumented
     */
    InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                          int access);

    /** Bytecode instrumentation plan for a single target method. */
    final class InterceptPlan {
        /** Payload recording: measure method duration and record an associated payload string. */
        public static final int KIND_PAYLOAD = 0;
        /** Call Tree split: measure duration and group nested activity under a split node. */
        public static final int KIND_SPLIT = 1;
        /**
         * Control Object open: target method returns a long-lived closeable resource
         * (such as a JDBC connection or socket), registered upon method return.
         */
        public static final int KIND_CONTROL_OPEN = 2;
        /**
         * Control Object close: marks the receiver resource as closed on method <b>entry</b> so
         * resources whose {@code close()} throws an exception are not misreported as leaked.
         */
        public static final int KIND_CONTROL_CLOSE = 3;
        /**
         * Inject outbound trace header only, without recording a probe event.
         *
         * <p>Separates header injection from duration measurement when the two occur in different
         * methods (e.g. injecting into {@code ProducerRecord} on asynchronous {@code KafkaProducer.send}
         * while measuring broker ack wait on {@code ProduceRequestResult.await}). If no active span
         * exists on the thread (such as a scheduled background producer), opens a transient client
         * span around the call so downstream snapshots still correlate.
         */
        public static final int KIND_TRACE_INJECT = 4;
        /**
         * Capture inbound trace header only, without recording a probe event.
         *
         * <p>Associates the header read from {@link #traceObjectArgIndex} with the key object at
         * {@link #payloadObjectArgIndex} (rather than a {@link ThreadLocal}, since executors like
         * gRPC's serializing executor may dispatch {@code startCall} and {@code onHalfClose} on
         * different threads).
         */
        public static final int KIND_TRACE_CAPTURE = 5;
        /**
         * Asynchronous request start: records start timestamp and payload under a correlation key
         * (selected by {@link #asyncKeyIndex}) without emitting an event until completion.
         * If the key implements {@code CompletionStage}, attaches a completion callback directly.
         */
        public static final int KIND_ASYNC_BEGIN = 6;
        /**
         * Asynchronous request completion: matches the correlation key from {@link #KIND_ASYNC_BEGIN}
         * and records a single event spanning the full asynchronous round-trip (used for non-stage
         * futures such as JAX-WS {@code AsyncResponseImpl.set}).
         */
        public static final int KIND_ASYNC_END = 7;

        /**
         * Outer initiating scope of a streaming call: resolves payload and event type into a
         * thread-local pending slot for an inner {@link #KIND_STREAM_BEGIN} call, clearing the slot
         * on exit (used when model/operation metadata is only visible several frames above the
         * transport stream start).
         */
        public static final int KIND_STREAM_SCOPE = 8;
        /**
         * Streaming request start: registers an in-flight stream entry keyed by {@link #asyncKeyIndex},
         * consuming payload metadata from an enclosing {@link #KIND_STREAM_SCOPE} if present.
         */
        public static final int KIND_STREAM_BEGIN = 9;
        /**
         * Streaming chunk arrival: increments chunk count and records time-to-first-token on the
         * in-flight stream entry without emitting a separate probe event per chunk.
         */
        public static final int KIND_STREAM_ITEM = 10;
        /** Normal stream completion: removes the in-flight entry and records one full-stream event. */
        public static final int KIND_STREAM_END = 11;
        /** Failed stream completion: same as {@link #KIND_STREAM_END} with the error flag set. */
        public static final int KIND_STREAM_FAIL = 12;
        /**
         * Wraps the returned stream object via {@link Probe#wrapStream} to observe chunks and
         * terminal completion when the target library exposes no per-stream internal callback methods
         * (e.g. Spring AI returning a Reactor {@code Flux} assembled via lambdas).
         */
        public static final int KIND_STREAM_WRAP = 13;
        /**
         * Populates payload metadata into an already-open outer {@link #KIND_STREAM_SCOPE} slot
         * from an inner frame where the descriptor becomes accessible (e.g. gRPC
         * {@code ChannelStreamProvider.newStream(MethodDescriptor, ...)}). No-op if no outer scope
         * is active.
         */
        public static final int KIND_STREAM_SCOPE_FILL = 14;

        /** Local gRPC runtime hook kinds (internal instrumentation dispatch IDs, not wire protocol IDs). */
        public static final int KIND_GRPC_METADATA = 15;
        public static final int KIND_GRPC_START = 16;
        public static final int KIND_GRPC_SEND = 17;
        public static final int KIND_GRPC_RECEIVE = 18;
        public static final int KIND_GRPC_CLOSE = 19;
        public static final int KIND_GRPC_CANCEL = 20;
        public static final int KIND_GRPC_SERVER_START = 21;
        public static final int KIND_GRPC_SERVER_CLOSE = 22;
        public static final int KIND_GRPC_SERVER_CANCEL = 23;
        /** Verified listener wrapper constructor establishing a weak alias from public arguments. */
        public static final int KIND_GRPC_LISTENER_ALIAS = 24;

        /** {@link #asyncKeyIndex} sentinel: correlation key is the method's return value. */
        public static final int ASYNC_KEY_RETURN = -1;
        /** {@link #asyncKeyIndex} sentinel: correlation key is the receiver ({@code this}). */
        public static final int ASYNC_KEY_RECEIVER = -2;

        /**
         * Selects the per-invocation correlation key object ({@link #ASYNC_KEY_RETURN},
         * {@link #ASYNC_KEY_RECEIVER}, or a 0-based parameter index) for async and streaming plans.
         */
        public final int asyncKeyIndex;

        public final int kind;
        /** Probe-specific event subtype (e.g. query vs. update in JDBC). */
        public final int eventType;
        /**
         * Explicit target probe ID, or -1 to attribute the event to the probe returning this plan
         * (used by annotation-driven probes where methods in the same class target different probes).
         */
        public final int probeId;
        /**
         * 0-based parameter index passed to {@link Probe#resolvePayload}, or -1 if unused
         * (or -2 for receiver {@code this}). Prefer {@link #payloadArgIndex} when the argument is
         * already a {@link String}.
         */
        public final int payloadObjectArgIndex;

        /** No object-level payload attachment. */
        public static final int ATTACH_NONE = 0;
        /**
         * On method return, attach a {@link String} argument payload onto the returned object
         * (e.g. {@code Connection.prepareStatement(sql)}).
         */
        public static final int ATTACH_STORE = 1;
        /**
         * On method entry, look up a previously attached payload from {@code this}
         * (e.g. {@code PreparedStatement.execute()}).
         */
        public static final int ATTACH_LOOKUP = 2;
        /**
         * On method return, attach a payload computed via {@link Probe#resolvePayload(Object, Object)}
         * onto the returned object (e.g. Jedis {@code sendCommand}).
         */
        public static final int ATTACH_STORE_OBJECT = 3;

        /**
         * On method entry, attach a payload onto {@code this} without recording an event
         * (e.g. {@code FileInputStream.open(String)} or {@code SocketChannelImpl.connect(SocketAddress)}).
         */
        public static final int ATTACH_STORE_RECEIVER = 4;

        /**
         * Like {@link #ATTACH_STORE_OBJECT}, attaches both the computed payload and {@link #eventType}
         * onto the returned executor object (e.g. LangChain4j request builders sharing {@code execute()}).
         */
        public static final int ATTACH_STORE_OBJECT_TYPED = 5;
        /**
         * Looks up both payload and event type from {@code this}, skipping event recording if nothing
         * was attached (plans using this mode pass {@code eventType = -1}).
         */
        public static final int ATTACH_LOOKUP_TYPED = 6;

        /** Attachment mode ({@code ATTACH_*}). */
        public final int attach;

        /** Default {@link #traceObjectArgIndex}: trace carrier is the same object as {@link #payloadObjectArgIndex}. */
        public static final int TRACE_SAME_AS_PAYLOAD = -1;
        /**
         * {@link #traceObjectArgIndex} sentinel: trace carrier is the method's return value
         * (e.g. JMS {@code consumer.receive()} and Kafka {@code consumer.poll()}).
         */
        public static final int TRACE_FROM_RETURN = -3;

        /**
         * Selects the argument carrying {@code traceparent} ({@link #TRACE_SAME_AS_PAYLOAD},
         * {@link #TRACE_FROM_RETURN}, receiver sentinel, or a 0-based parameter index).
         */
        public final int traceObjectArgIndex;
        /**
         * Second 0-based parameter index passed to {@link Probe#resolvePayload(Object, Object)}
         * for {@link #ATTACH_STORE_OBJECT}, or -1 when unused.
         */
        public final int payloadObjectArgIndex2;
        /**
         * 0-based index of a direct {@link String} parameter used as the payload with zero reflection,
         * or -1 when payload extraction uses a callback or attachment lookup.
         */
        public final int payloadArgIndex;

        public InterceptPlan(int kind, int eventType, int payloadArgIndex) {
            this(kind, eventType, payloadArgIndex, -1, ATTACH_NONE);
        }

        public InterceptPlan(int kind, int eventType, int payloadArgIndex,
                             int payloadObjectArgIndex) {
            this(kind, eventType, payloadArgIndex, payloadObjectArgIndex, ATTACH_NONE);
        }

        public InterceptPlan(int kind, int eventType, int payloadArgIndex,
                             int payloadObjectArgIndex, int attach) {
            this(kind, eventType, payloadArgIndex, payloadObjectArgIndex, attach, -1);
        }

        public InterceptPlan(int kind, int eventType, int payloadArgIndex,
                             int payloadObjectArgIndex, int attach,
                             int payloadObjectArgIndex2) {
            this(kind, eventType, payloadArgIndex, payloadObjectArgIndex, attach,
                    payloadObjectArgIndex2, -1);
        }

        public InterceptPlan(int kind, int eventType, int payloadArgIndex,
                             int payloadObjectArgIndex, int attach,
                             int payloadObjectArgIndex2, int probeId) {
            this(kind, eventType, payloadArgIndex, payloadObjectArgIndex, attach,
                    payloadObjectArgIndex2, probeId, TRACE_SAME_AS_PAYLOAD);
        }

        public InterceptPlan(int kind, int eventType, int payloadArgIndex,
                             int payloadObjectArgIndex, int attach,
                             int payloadObjectArgIndex2, int probeId,
                             int traceObjectArgIndex) {
            this(kind, eventType, payloadArgIndex, payloadObjectArgIndex, attach,
                    payloadObjectArgIndex2, probeId, traceObjectArgIndex, ASYNC_KEY_RETURN);
        }

        public InterceptPlan(int kind, int eventType, int payloadArgIndex,
                             int payloadObjectArgIndex, int attach,
                             int payloadObjectArgIndex2, int probeId,
                             int traceObjectArgIndex, int asyncKeyIndex) {
            this.probeId = probeId;
            this.kind = kind;
            this.eventType = eventType;
            this.payloadArgIndex = payloadArgIndex;
            this.payloadObjectArgIndex = payloadObjectArgIndex;
            this.attach = attach;
            this.payloadObjectArgIndex2 = payloadObjectArgIndex2;
            this.traceObjectArgIndex = traceObjectArgIndex;
            this.asyncKeyIndex = asyncKeyIndex;
        }

        /** Returns a copy of this plan overriding {@link #traceObjectArgIndex}. */
        public InterceptPlan traceFrom(int index) {
            return new InterceptPlan(kind, eventType, payloadArgIndex, payloadObjectArgIndex,
                    attach, payloadObjectArgIndex2, probeId, index, asyncKeyIndex);
        }

        /** Returns a copy of this plan overriding {@link #asyncKeyIndex}. */
        public InterceptPlan asyncKey(int index) {
            return new InterceptPlan(kind, eventType, payloadArgIndex, payloadObjectArgIndex,
                    attach, payloadObjectArgIndex2, probeId, traceObjectArgIndex, index);
        }
    }
}
