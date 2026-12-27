import io.grpc.CallOptions;
import io.grpc.Channel;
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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;

/**
 * Real gRPC service workload: starts both server and client in one process over loopback.
 *
 * <p>Two RPC methods are invoked with distinct call counts, and each server handler executes real
 * JDBC queries. This verifies two things at once: client probe call counts, and server-side probe
 * splitting ("how many database queries were executed under each RPC method").
 *
 * <h2>Why protoc-generated stubs are not used</h2>
 *
 * <p>Generating stubs requires protoc and codegen plugins as extra build dependencies. The probe
 * interception points ({@code ClientCalls.blockingUnaryCall} and
 * {@code ServerCalls$UnaryServerCallHandler$UnaryServerCallListener.onHalfClose}) are core gRPC
 * classes independent of protobuf serialization. Using hand-written {@code MethodDescriptor}s with
 * plain strings exercises the exact same runtime code path as generated stubs.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... \
 *        -javaagent:dist/vlx-agent.jar=probes=grpc:grpcclient:jdbc \
 *        -cp grpc-*.jar:h2.jar:classes GrpcDemo [port]
 * </pre>
 */
public class GrpcDemo {

    public static final String SERVICE = "vlxshop.Orders";
    public static final String GET_ORDER = SERVICE + "/GetOrder";
    public static final String LIST_ORDERS = SERVICE + "/ListOrders";

    /** Number of point-lookup GetOrder calls. */
    public static final int GET_ORDER_CALLS = 200;
    /** Number of ListOrders calls. */
    public static final int LIST_ORDERS_CALLS = 70;

    /** Number of JDBC queries executed per GetOrder RPC on the server. */
    public static final int QUERIES_PER_GET = 2;
    /** Number of JDBC queries executed per ListOrders RPC on the server. */
    public static final int QUERIES_PER_LIST = 1;

    /** Number of seed rows inserted into the in-memory table. */
    public static final int SEED_ROWS = 200;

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

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 22180;

        Connection db = DriverManager.getConnection("jdbc:h2:mem:grpcdemo;DB_CLOSE_DELAY=-1");
        try (Statement st = db.createStatement()) {
            st.execute("CREATE TABLE orders (id INT PRIMARY KEY, city VARCHAR(32), amount INT)");
            for (int i = 0; i < SEED_ROWS; i++) {
                st.execute("INSERT INTO orders VALUES (" + i + ", 'city-" + (i % 7) + "', "
                        + (i * 13 % 997) + ")");
            }
        }

        MethodDescriptor<String, String> getOrder = unary(GET_ORDER);
        MethodDescriptor<String, String> listOrders = unary(LIST_ORDERS);

        ServerServiceDefinition service = ServerServiceDefinition.builder(SERVICE)
                .addMethod(getOrder, ServerCalls.asyncUnaryCall(
                        (String request, StreamObserver<String> out) -> {
                            long sum = queryById(db, Integer.parseInt(request), QUERIES_PER_GET);
                            out.onNext("order " + request + " = " + sum);
                            out.onCompleted();
                        }))
                .addMethod(listOrders, ServerCalls.asyncUnaryCall(
                        (String request, StreamObserver<String> out) -> {
                            long sum = queryByCity(db, request, QUERIES_PER_LIST);
                            out.onNext("city " + request + " = " + sum);
                            out.onCompleted();
                        }))
                .build();

        // Note: ServerBuilder.forPort binds a local test server for this loopback demo.
        Server server = ServerBuilder.forPort(port).addService(service).build().start();

        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", port)
                .usePlaintext().build();
        long t0 = System.nanoTime();
        long touched = 0;
        try {
            for (int i = 0; i < GET_ORDER_CALLS; i++) {
                touched += call(channel, getOrder, String.valueOf(i % SEED_ROWS)).length();
            }
            for (int i = 0; i < LIST_ORDERS_CALLS; i++) {
                touched += call(channel, listOrders, "city-" + (i % 7)).length();
            }
        } finally {
            channel.shutdown().awaitTermination(10, TimeUnit.SECONDS);
            server.shutdown().awaitTermination(10, TimeUnit.SECONDS);
            db.close();
        }

        long elapsed = System.nanoTime() - t0;
        int calls = GET_ORDER_CALLS + LIST_ORDERS_CALLS;
        int queries = GET_ORDER_CALLS * QUERIES_PER_GET + LIST_ORDERS_CALLS * QUERIES_PER_LIST;
        System.out.printf("Completed: %d RPC calls (GetOrder=%d, ListOrders=%d), "
                        + "server JDBC queries=%d, responseChars=%d, "
                        + "elapsed=%.1f ms, avg=%.0f us/call%n",
                calls, GET_ORDER_CALLS, LIST_ORDERS_CALLS, queries, touched,
                elapsed / 1e6, elapsed / 1000.0 / calls);
    }

    private static String call(Channel channel, MethodDescriptor<String, String> method,
                               String request) {
        return ClientCalls.blockingUnaryCall(channel, method, CallOptions.DEFAULT, request);
    }

    private static long queryById(Connection db, int id, int times) {
        long sum = 0;
        for (int i = 0; i < times; i++) {
            try (PreparedStatement ps =
                         db.prepareStatement("SELECT amount FROM orders WHERE id = ?")) {
                ps.setInt(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        sum += rs.getInt(1);
                    }
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        return sum;
    }

    private static long queryByCity(Connection db, String city, int times) {
        long sum = 0;
        for (int i = 0; i < times; i++) {
            try (PreparedStatement ps =
                         db.prepareStatement("SELECT SUM(amount) FROM orders WHERE city = ?")) {
                ps.setString(1, city);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        sum += rs.getInt(1);
                    }
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        return sum;
    }
}
