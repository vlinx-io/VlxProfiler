package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;

/**
 * gRPC client probe. Captures the {@code MethodDescriptor} at the public {@code newCall} entry point
 * and correlates the full round trip across {@code start}, message callbacks, and {@code onClose}.
 * Sent and received messages are counted separately, and the terminal status is taken from the
 * {@code Status} passed to {@code onClose}. Unrecognized internal shapes are skipped safely.
 */
final class GrpcClientProbe implements Probe, ProbeRegistry.PrefixHinted {

    static final int EVENT_UNARY = 0;
    /** Server streaming: single request, stream of responses. */
    static final int EVENT_SERVER_STREAM = 2;
    /** Client streaming: stream of requests, single response. */
    static final int EVENT_CLIENT_STREAM = 3;
    /** Bidirectional streaming: streams in both directions. */
    static final int EVENT_BIDI_STREAM = 4;
    /** Blocking server streaming: returns a lazy iterator consumed incrementally by the caller. */
    static final int EVENT_BLOCKING_SERVER_STREAM = 5;

    private static final String CLIENT_CALLS = "io/grpc/stub/ClientCalls";

    /**
     * Package-private {@code ClientCall.Listener} adapter inside {@code ClientCalls} that receives
     * stream items and completion callbacks for async streaming RPCs (one instance per call).
     */
    private static final String LISTENER_ADAPTER =
            "io/grpc/stub/ClientCalls$StreamObserverToCallListenerAdapter";

    /** Listener receiving items and completion for blocking server-streaming RPCs. */
    private static final String BLOCKING_LISTENER =
            "io/grpc/stub/ClientCalls$BlockingResponseStream$QueuingListener";

    /** Descriptor of {@code asyncServerStreamingCall(ClientCall, Object, StreamObserver)}. */
    private static final String ASYNC_UNARY_REQUEST_DESC =
            "(Lio/grpc/ClientCall;Ljava/lang/Object;Lio/grpc/stub/StreamObserver;)V";

    /** Descriptor of {@code asyncClientStreamingCall} and {@code asyncBidiStreamingCall}. */
    private static final String ASYNC_STREAM_REQUEST_DESC =
            "(Lio/grpc/ClientCall;Lio/grpc/stub/StreamObserver;)"
                    + "Lio/grpc/stub/StreamObserver;";

    /** Four-argument {@code blockingServerStreamingCall} overload with {@code MethodDescriptor} at parameter 1. */
    private static final String BLOCKING_SERVER_STREAM_DESC =
            "(Lio/grpc/Channel;Lio/grpc/MethodDescriptor;Lio/grpc/CallOptions;"
                    + "Ljava/lang/Object;)Ljava/util/Iterator;";

    /** Underlying transport call implementation providing start/send/cancel lifecycle hooks. */
    private static final String CLIENT_CALL_IMPL = "io/grpc/internal/ClientCallImpl";

    private static final String START_DESC =
            "(Lio/grpc/ClientCall$Listener;Lio/grpc/Metadata;)V";

    /** Four-argument public entry point for blocking unary calls. */
    private static final String BLOCKING_UNARY_DESC =
            "(Lio/grpc/Channel;Lio/grpc/MethodDescriptor;Lio/grpc/CallOptions;"
                    + "Ljava/lang/Object;)Ljava/lang/Object;";

    private static final ClassValue<Method> FULL_NAMES = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            return PayloadAccessors.find(type, "getFullMethodName", true);
        }
    };

    @Override
    public String name() {
        return "grpcclient";
    }

    @Override
    public String displayName() {
        return "gRPC Client";
    }

    /**
     * Full gRPC method names (e.g. {@code shop.Orders/GetOrder}) are compile-time constants and
     * require no literal normalization.
     */
    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    @Override
    public String[] classPrefixes() { return new String[]{"io/grpc/"}; }

    @Override
    public boolean matchesClass(String name) {
        return name.startsWith("io/grpc/") && !name.startsWith("io/grpc/stub/Server")
                && !name.startsWith("io/grpc/internal/Server");
    }

    @Override
    public InterceptPlan planFor(String owner, String method, String desc, int access) {
        if ((access & (0x0400 | 0x0100 | 0x0040 | 0x1000)) != 0) return null;
        if ("newCall".equals(method) &&
                "(Lio/grpc/MethodDescriptor;Lio/grpc/CallOptions;)Lio/grpc/ClientCall;".equals(desc))
            return new InterceptPlan(InterceptPlan.KIND_GRPC_METADATA,-1,-1,0);
        if ("io/grpc/internal/DelayedClientCall$DelayedListener".equals(owner) && "<init>".equals(method)
                && "(Lio/grpc/ClientCall$Listener;)V".equals(desc))
            return new InterceptPlan(InterceptPlan.KIND_GRPC_LISTENER_ALIAS,-1,-1,0);
        if (CLIENT_CALL_IMPL.equals(owner) || "io/grpc/internal/DelayedClientCall".equals(owner)) {
            if ("start".equals(method) && START_DESC.equals(desc))
                return new InterceptPlan(InterceptPlan.KIND_GRPC_START,-1,-1,0).traceFrom(1);
            if (CLIENT_CALL_IMPL.equals(owner) && "sendMessage".equals(method) && "(Ljava/lang/Object;)V".equals(desc))
                return new InterceptPlan(InterceptPlan.KIND_GRPC_SEND,-1,-1,-2);
            if ("cancel".equals(method) && "(Ljava/lang/String;Ljava/lang/Throwable;)V".equals(desc))
                return new InterceptPlan(InterceptPlan.KIND_GRPC_CANCEL,-1,-1,-2);
        }
        if (LISTENER_ADAPTER.equals(owner) || BLOCKING_LISTENER.equals(owner)
                || "io/grpc/stub/ClientCalls$UnaryStreamToFuture".equals(owner)) {
            if ("onMessage".equals(method) && "(Ljava/lang/Object;)V".equals(desc))
                return new InterceptPlan(InterceptPlan.KIND_GRPC_RECEIVE,-1,-1,-2);
            if ("onClose".equals(method) && "(Lio/grpc/Status;Lio/grpc/Metadata;)V".equals(desc))
                return new InterceptPlan(InterceptPlan.KIND_GRPC_CLOSE,-1,-1,0);
        }
        if (!CLIENT_CALLS.equals(owner)) return null;
        if (("blockingUnaryCall".equals(method) && BLOCKING_UNARY_DESC.equals(desc)))
            return new InterceptPlan(InterceptPlan.KIND_STREAM_SCOPE, EVENT_UNARY,-1,1);
        if ("blockingServerStreamingCall".equals(method) && BLOCKING_SERVER_STREAM_DESC.equals(desc))
            return new InterceptPlan(InterceptPlan.KIND_STREAM_SCOPE, EVENT_BLOCKING_SERVER_STREAM,-1,1);
        if ("blockingServerStreamingCall".equals(method)
                && "(Lio/grpc/ClientCall;Ljava/lang/Object;)Ljava/util/Iterator;".equals(desc))
            return new InterceptPlan(InterceptPlan.KIND_STREAM_SCOPE, EVENT_BLOCKING_SERVER_STREAM,-1,0);
        if ("asyncServerStreamingCall".equals(method) && ASYNC_UNARY_REQUEST_DESC.equals(desc))
            return new InterceptPlan(InterceptPlan.KIND_STREAM_SCOPE, EVENT_SERVER_STREAM,-1,0);
        if ("asyncUnaryCall".equals(method) && ASYNC_UNARY_REQUEST_DESC.equals(desc))
            return new InterceptPlan(InterceptPlan.KIND_STREAM_SCOPE, EVENT_UNARY,-1,0);
        if ("asyncClientStreamingCall".equals(method) && ASYNC_STREAM_REQUEST_DESC.equals(desc))
            return new InterceptPlan(InterceptPlan.KIND_STREAM_SCOPE, EVENT_CLIENT_STREAM,-1,0);
        if ("asyncBidiStreamingCall".equals(method) && ASYNC_STREAM_REQUEST_DESC.equals(desc))
            return new InterceptPlan(InterceptPlan.KIND_STREAM_SCOPE, EVENT_BIDI_STREAM,-1,0);
        return null;
    }

    /** Full detached client spans are created at {@code start}; outer scope helpers do not emit duplicate spans. */
    @Override
    public int traceKind() {
        return TRACE_CLIENT_ELSEWHERE;
    }

    /** Inject {@code traceparent} into the outbound gRPC {@code Metadata}. */
    @Override
    public boolean writeTraceparent(Object target, String traceparent) {
        return GrpcMetadata.write(target, traceparent);
    }

    @Override
    public String resolvePayload(Object source) {
        if (source == null) {
            return null;
        }
        String captured = GrpcCallMetadata.name(source);
        if (captured != null) return captured;
        Method getter = FULL_NAMES.get(source.getClass());
        if (getter == PayloadAccessors.NONE) {
            return null;
        }
        try {
            return PayloadAccessors.stringify(getter.invoke(source));
        } catch (Throwable t) {
            return null;
        }
    }
}
