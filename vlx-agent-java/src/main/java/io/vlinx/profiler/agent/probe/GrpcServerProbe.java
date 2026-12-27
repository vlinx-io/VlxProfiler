package io.vlinx.profiler.agent.probe;

/**
 * gRPC server probe: {@code startCall} captures the public {@code ServerCall} method descriptor and
 * inbound headers, correlating them with the returned listener. {@code onMessage} and
 * {@code onHalfClose} provide call-tree request splitting while a shared detached span covers the
 * full call until {@code close} or cancellation without reading private listener fields.
 */
final class GrpcServerProbe implements Probe,ProbeRegistry.PrefixHinted {
    static final int EVENT_UNARY=0,EVENT_CAPTURE=1,EVENT_STREAM_MESSAGE=2,EVENT_STREAM_COMPLETE=3;
    private static final String UNARY_LISTENER="io/grpc/stub/ServerCalls$UnaryServerCallHandler$UnaryServerCallListener";
    private static final String STREAMING_LISTENER="io/grpc/stub/ServerCalls$StreamingServerCallHandler$StreamingServerCallListener";
    private static final String UNARY_HANDLER="io/grpc/stub/ServerCalls$UnaryServerCallHandler";
    private static final String STREAMING_HANDLER="io/grpc/stub/ServerCalls$StreamingServerCallHandler";
    private static final String SERVER_CALL="io/grpc/internal/ServerCallImpl";
    public String name() { return "grpc"; }
    public String displayName() { return "gRPC Server"; }
    public boolean isSplit() { return true; }
    public int payloadKind() { return ProbePayloadCache.KIND_RAW; }
    public String[] classPrefixes() { return new String[]{"io/grpc/stub/ServerCalls$","io/grpc/internal/ServerCallImpl"}; }
    public boolean matchesClass(String owner) {
        return owner.equals(UNARY_LISTENER)||owner.equals(STREAMING_LISTENER)||owner.equals(UNARY_HANDLER)
                ||owner.equals(STREAMING_HANDLER)||owner.equals(SERVER_CALL);
    }
    public InterceptPlan planFor(String owner,String method,String desc,int access) {
        if((access&(0x0400|0x0100|0x0040|0x1000))!=0) return null;
        if((owner.equals(UNARY_HANDLER)||owner.equals(STREAMING_HANDLER)) && method.equals("startCall")
                && desc.equals("(Lio/grpc/ServerCall;Lio/grpc/Metadata;)Lio/grpc/ServerCall$Listener;"))
            return new InterceptPlan(InterceptPlan.KIND_GRPC_SERVER_START,EVENT_CAPTURE,-1,0).traceFrom(1);
        if(owner.equals(SERVER_CALL)) {
            if(method.equals("sendMessage")&&desc.equals("(Ljava/lang/Object;)V")) return new InterceptPlan(InterceptPlan.KIND_GRPC_SEND,-1,-1,-2);
            if(method.equals("close")&&desc.equals("(Lio/grpc/Status;Lio/grpc/Metadata;)V")) return new InterceptPlan(InterceptPlan.KIND_GRPC_SERVER_CLOSE,-1,-1,0);
        }
        if(owner.equals(UNARY_LISTENER)||owner.equals(STREAMING_LISTENER)) {
            if(method.equals("onCancel")&&desc.equals("()V")) return new InterceptPlan(InterceptPlan.KIND_GRPC_SERVER_CANCEL,-1,-1,-2);
            if(method.equals("onMessage")&&desc.equals("(Ljava/lang/Object;)V")) {
                return new InterceptPlan(owner.equals(STREAMING_LISTENER)?InterceptPlan.KIND_SPLIT:InterceptPlan.KIND_GRPC_RECEIVE,
                        EVENT_STREAM_MESSAGE,-1,-2);
            }
            if(method.equals("onHalfClose")&&desc.equals("()V")) return new InterceptPlan(InterceptPlan.KIND_SPLIT,
                    owner.equals(STREAMING_LISTENER)?EVENT_STREAM_COMPLETE:EVENT_UNARY,-1,-2);
        }
        return null;
    }
    public int traceKind() { return TRACE_SERVER; }
    public int traceKind(int eventType) { return TRACE_NONE; }
    public String captureTraceparent(Object source) { return GrpcMetadata.read(source); }
    public String resolvePayload(Object source) { return GrpcRuntime.methodName(source); }
}
