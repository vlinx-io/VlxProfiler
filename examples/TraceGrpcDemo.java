import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerInterceptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Cross-process gRPC distributed Request Tracing demo: a client JVM invokes a server JVM and both
 * snapshots correlate under the same W3C trace context.
 *
 * <h2>Where trace headers are injected and extracted</h2>
 *
 * <p>On the client side, latency is measured at {@code ClientCalls.blockingUnaryCall}, whose
 * signature does not expose {@code Metadata} (it instantiates it internally). The
 * {@code traceparent} header is therefore injected one layer down in
 * {@code ClientCallImpl.start(listener, headers)}, which nests synchronously on the same thread
 * with the client span already active at the top of the trace context stack.
 *
 * <p>On the server side, inbound {@code Metadata} is passed to {@code startCall(call, headers)},
 * while the server span begins later in {@code onHalfClose()}. The probe stashes the inbound
 * header keyed by {@code ServerCall} in {@code startCall} and retrieves it in {@code onHalfClose}.
 *
 * <h2>Why hand-written MethodDescriptors instead of protoc-generated stubs</h2>
 *
 * <p>The gRPC probe intercepts gRPC runtime classes regardless of payload serialization. Using
 * plain-text {@code MethodDescriptor} instances exercises the exact same runtime code path as
 * generated protobuf stubs without requiring {@code protoc} in the build.
 *
 * <p>Usage:
 * <pre>
 *   java TraceGrpcDemo server 18796
 *   java TraceGrpcDemo client 18796
 * </pre>
 */
public class TraceGrpcDemo {

    public static final String SERVICE = "vlxshop.Trace";
    public static final String GET_ORDER = SERVICE + "/GetOrder";
    public static final String STOP = SERVICE + "/Stop";

    /** Number of client calls; read via reflection by verification checks. */
    public static final int CALLS = 12;

    private static final MethodDescriptor.Marshaller<String> TEXT =
            new MethodDescriptor.Marshaller<String>() {
                @Override
                public InputStream stream(String value) {
                    return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
                }

                @Override
                public String parse(InputStream stream) {
                    try {
                        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            };

    private static MethodDescriptor<String, String> unary(String fullName) {
        return MethodDescriptor.<String, String>newBuilder(TEXT, TEXT)
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(fullName)
                .build();
    }

    private static final CountDownLatch STOPPED = new CountDownLatch(1);

    public static void main(String[] args) throws Exception {
        String role = args.length > 0 ? args[0] : "server";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 18796;
        if ("client".equals(role)) {
            runClient(port);
        } else {
            runServer(port);
        }
    }

    // ---------------- Server ----------------

    /** First inbound traceparent header observed by the server, printed for format verification. */
    private static volatile String seenHeader;

    private static void runServer(int port) throws Exception {
        MethodDescriptor<String, String> getOrder = unary(GET_ORDER);
        MethodDescriptor<String, String> stop = unary(STOP);

        ServerServiceDefinition service = ServerServiceDefinition.builder(SERVICE)
                .addMethod(getOrder, ServerCalls.asyncUnaryCall(
                        (String request, StreamObserver<String> out) -> {
                            out.onNext("order " + request);
                            out.onCompleted();
                        }))
                .addMethod(stop, ServerCalls.asyncUnaryCall(
                        (String request, StreamObserver<String> out) -> {
                            out.onNext("stopping");
                            out.onCompleted();
                            STOPPED.countDown();
                        }))
                .build();

        Server server = ServerBuilder.forPort(port)
                .addService(io.grpc.ServerInterceptors.intercept(service, new HeaderPeek()))
                .build()
                .start();
        System.out.println("Server listening on 127.0.0.1:" + port);
        if (!STOPPED.await(180, TimeUnit.SECONDS)) {
            System.out.println("Server timed out waiting for Stop RPC, exiting");
        }
        // Allow the final Stop RPC span to finish closing before shutting down and flushing the snapshot.
        Thread.sleep(500);
        server.shutdown();
        server.awaitTermination(10, TimeUnit.SECONDS);
        // Print the raw header observed via gRPC's own ServerInterceptor for independent W3C validation.
        System.out.println("Server received traceparent = " + seenHeader);
        System.out.println("Server done");
    }

    /** Pass-through gRPC interceptor that records the first inbound traceparent header without modifying it. */
    private static final class HeaderPeek implements ServerInterceptor {
        private static final Metadata.Key<String> TRACEPARENT =
                Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);

        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                ServerCall<ReqT, RespT> call, Metadata headers,
                io.grpc.ServerCallHandler<ReqT, RespT> next) {
            if (seenHeader == null) {
                seenHeader = headers.get(TRACEPARENT);
            }
            return next.startCall(call, headers);
        }
    }

    // ---------------- Client ----------------

    private static void runClient(int port) throws Exception {
        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", port)
                .usePlaintext()
                .build();
        try {
            MethodDescriptor<String, String> getOrder = unary(GET_ORDER);
            for (int i = 0; i < CALLS; i++) {
                ClientCalls.blockingUnaryCall(channel, getOrder,
                        io.grpc.CallOptions.DEFAULT, String.valueOf(i));
            }
            System.out.println("Client finished " + CALLS + " calls");
            ClientCalls.blockingUnaryCall(channel, unary(STOP),
                    io.grpc.CallOptions.DEFAULT, "bye");
        } finally {
            channel.shutdown();
            channel.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
