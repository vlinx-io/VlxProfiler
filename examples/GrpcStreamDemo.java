import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Target workload running a real gRPC streaming service: starts both server and client
 * in a single process over the local loopback interface.
 *
 * <p>Exercises all four streaming patterns so that multi-message calls in both directions
 * can be measured:
 *
 * <ul>
 *   <li><b>Server streaming</b>: sends one request and receives a stream of responses.
 *       Both async and blocking variants are exercised because gRPC uses two distinct
 *       listeners internally and the probe intercepts them separately.</li>
 *   <li><b>Client streaming</b>: sends a stream of requests and receives one response.</li>
 *   <li><b>Bidirectional streaming</b>: sends and receives a stream of messages in both directions.</li>
 * </ul>
 *
 * <p>Also invokes several unary calls. Unary calls share the same listener adapter as
 * streaming calls and are filtered out because the initiating frame does not open a stream
 * slot; exercising unary calls verifies they are not misclassified as streaming calls.
 *
 * <p>Just like {@code GrpcDemo}, this example avoids protoc-generated stubs because the probe
 * intercepts gRPC's own classes regardless of whether messages are protobuf. Hand-written
 * {@code MethodDescriptor} instances with plain string payloads execute the exact same code path.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... \
 *        -javaagent:dist/vlx-agent.jar=probes=grpc:grpcclient \
 *        -cp grpc-*.jar:classes GrpcStreamDemo [port]
 * </pre>
 */
public class GrpcStreamDemo {

    public static final String SERVICE = "vlxshop.Feed";
    public static final String WATCH = SERVICE + "/Watch";
    public static final String UPLOAD = SERVICE + "/Upload";
    public static final String CHAT = SERVICE + "/Chat";
    public static final String PING = SERVICE + "/Ping";

    /** Number of async server-streaming calls. */
    public static final int WATCH_CALLS = 20;
    /** Number of blocking server-streaming calls. */
    public static final int BLOCKING_WATCH_CALLS = 15;
    /** Number of client-streaming calls. */
    public static final int UPLOAD_CALLS = 12;
    /** Number of bidirectional-streaming calls. */
    public static final int CHAT_CALLS = 10;
    /** Number of unary calls. These must not be recorded as streams. */
    public static final int PING_CALLS = 25;

    /** Number of response messages per server-streaming call. */
    public static final int ITEMS_PER_WATCH = 6;
    /** Number of request messages per client-streaming call. */
    public static final int ITEMS_PER_UPLOAD = 4;
    /** Number of messages in each direction per bidirectional-streaming call. */
    public static final int ITEMS_PER_CHAT = 5;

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

    private static MethodDescriptor<String, String> method(String fullName,
                                                           MethodDescriptor.MethodType type) {
        return MethodDescriptor.<String, String>newBuilder(TEXT, TEXT)
                .setType(type)
                .setFullMethodName(fullName)
                .build();
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 18810;

        MethodDescriptor<String, String> watch =
                method(WATCH, MethodDescriptor.MethodType.SERVER_STREAMING);
        MethodDescriptor<String, String> upload =
                method(UPLOAD, MethodDescriptor.MethodType.CLIENT_STREAMING);
        MethodDescriptor<String, String> chat =
                method(CHAT, MethodDescriptor.MethodType.BIDI_STREAMING);
        MethodDescriptor<String, String> ping =
                method(PING, MethodDescriptor.MethodType.UNARY);

        ServerServiceDefinition service = ServerServiceDefinition.builder(SERVICE)
                .addMethod(watch, ServerCalls.asyncServerStreamingCall(
                        (String request, StreamObserver<String> out) -> {
                            for (int i = 0; i < ITEMS_PER_WATCH; i++) {
                                out.onNext(request + "#" + i);
                            }
                            out.onCompleted();
                        }))
                .addMethod(upload, ServerCalls.asyncClientStreamingCall(
                        (StreamObserver<String> out) -> new CountingObserver(out)))
                .addMethod(chat, ServerCalls.asyncBidiStreamingCall(
                        (StreamObserver<String> out) -> new EchoObserver(out)))
                .addMethod(ping, ServerCalls.asyncUnaryCall(
                        (String request, StreamObserver<String> out) -> {
                            out.onNext("pong " + request);
                            out.onCompleted();
                        }))
                .build();

        // Local demo server only; connect via loopback.
        Server server = ServerBuilder.forPort(port).addService(service).build().start();

        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", port)
                .usePlaintext().build();
        long t0 = System.nanoTime();
        long received = 0;
        try {
            received += asyncServerStreaming(channel, watch);
            received += blockingServerStreaming(channel, watch);
            received += clientStreaming(channel, upload);
            received += bidiStreaming(channel, chat);
            for (int i = 0; i < PING_CALLS; i++) {
                ClientCalls.blockingUnaryCall(channel, ping, CallOptions.DEFAULT, "p" + i);
            }
        } finally {
            channel.shutdown().awaitTermination(10, TimeUnit.SECONDS);
            server.shutdown().awaitTermination(10, TimeUnit.SECONDS);
        }

        long elapsed = System.nanoTime() - t0;
        int streams = WATCH_CALLS + BLOCKING_WATCH_CALLS + UPLOAD_CALLS + CHAT_CALLS;
        System.out.printf("Done: %d streaming calls (async server %d, blocking server %d, "
                        + "client %d, bidi %d) plus %d unary calls; "
                        + "client received %d messages in %.1f ms%n",
                streams, WATCH_CALLS, BLOCKING_WATCH_CALLS, UPLOAD_CALLS, CHAT_CALLS,
                PING_CALLS, received, elapsed / 1e6);
    }

    /** Async server streaming: receives {@link #ITEMS_PER_WATCH} responses per call. */
    private static long asyncServerStreaming(ManagedChannel channel,
                                             MethodDescriptor<String, String> method)
            throws Exception {
        long received = 0;
        for (int i = 0; i < WATCH_CALLS; i++) {
            CountDownLatch done = new CountDownLatch(1);
            Counter counter = new Counter();
            ClientCalls.asyncServerStreamingCall(
                    channel.newCall(method, CallOptions.DEFAULT), "watch-" + i,
                    new CollectingObserver(counter, done));
            done.await(10, TimeUnit.SECONDS);
            received += counter.value;
        }
        return received;
    }

    /** Blocking server streaming: returns a lazy iterator that reads messages on demand. */
    private static long blockingServerStreaming(ManagedChannel channel,
                                                MethodDescriptor<String, String> method) {
        long received = 0;
        for (int i = 0; i < BLOCKING_WATCH_CALLS; i++) {
            Iterator<String> items = ClientCalls.blockingServerStreamingCall(
                    channel, method, CallOptions.DEFAULT, "blocking-" + i);
            while (items.hasNext()) {
                items.next();
                received++;
            }
        }
        return received;
    }

    /** Client streaming: sends {@link #ITEMS_PER_UPLOAD} requests and receives one response. */
    private static long clientStreaming(ManagedChannel channel,
                                        MethodDescriptor<String, String> method)
            throws Exception {
        long received = 0;
        for (int i = 0; i < UPLOAD_CALLS; i++) {
            CountDownLatch done = new CountDownLatch(1);
            Counter counter = new Counter();
            StreamObserver<String> requests = ClientCalls.asyncClientStreamingCall(
                    channel.newCall(method, CallOptions.DEFAULT),
                    new CollectingObserver(counter, done));
            for (int n = 0; n < ITEMS_PER_UPLOAD; n++) {
                requests.onNext("chunk-" + i + "-" + n);
            }
            requests.onCompleted();
            done.await(10, TimeUnit.SECONDS);
            received += counter.value;
        }
        return received;
    }

    /** Bidirectional streaming: {@link #ITEMS_PER_CHAT} messages in each direction. */
    private static long bidiStreaming(ManagedChannel channel,
                                      MethodDescriptor<String, String> method)
            throws Exception {
        long received = 0;
        for (int i = 0; i < CHAT_CALLS; i++) {
            CountDownLatch done = new CountDownLatch(1);
            Counter counter = new Counter();
            StreamObserver<String> requests = ClientCalls.asyncBidiStreamingCall(
                    channel.newCall(method, CallOptions.DEFAULT),
                    new CollectingObserver(counter, done));
            for (int n = 0; n < ITEMS_PER_CHAT; n++) {
                requests.onNext("say-" + i + "-" + n);
            }
            requests.onCompleted();
            done.await(10, TimeUnit.SECONDS);
            received += counter.value;
        }
        return received;
    }

    /** Mutable message counter readable outside observer callbacks. */
    private static final class Counter {
        int value;
    }

    /** Client response observer: counts received messages and releases the latch on completion. */
    private static final class CollectingObserver implements StreamObserver<String> {
        private final Counter counter;
        private final CountDownLatch done;

        CollectingObserver(Counter counter, CountDownLatch done) {
            this.counter = counter;
            this.done = done;
        }

        @Override
        public void onNext(String value) {
            counter.value++;
        }

        @Override
        public void onError(Throwable t) {
            done.countDown();
        }

        @Override
        public void onCompleted() {
            done.countDown();
        }
    }

    /** Server-side client-streaming observer: counts incoming items and replies once. */
    private static final class CountingObserver implements StreamObserver<String> {
        private final StreamObserver<String> out;
        private int count;

        CountingObserver(StreamObserver<String> out) {
            this.out = out;
        }

        @Override
        public void onNext(String value) {
            count++;
        }

        @Override
        public void onError(Throwable t) {
            out.onError(t);
        }

        @Override
        public void onCompleted() {
            out.onNext("got " + count);
            out.onCompleted();
        }
    }

    /** Server-side bidirectional-streaming observer: echoes each incoming message. */
    private static final class EchoObserver implements StreamObserver<String> {
        private final StreamObserver<String> out;

        EchoObserver(StreamObserver<String> out) {
            this.out = out;
        }

        @Override
        public void onNext(String value) {
            out.onNext("echo " + value);
        }

        @Override
        public void onError(Throwable t) {
            out.onError(t);
        }

        @Override
        public void onCompleted() {
            out.onCompleted();
        }
    }
}
