package vlxws;

import jakarta.xml.ws.Endpoint;
import jakarta.xml.ws.Service;

import javax.xml.namespace.QName;

import java.net.URI;

/**
 * Target workload for the Web Services probe: publishes a SOAP endpoint and invokes it as a client
 * within the same JVM process.
 *
 * <p>Running both client and server in one process is deliberate: a single profiling session
 * validates both client-side and server-side events, and any mismatch between client and server
 * call counts immediately signals a bug.
 *
 * <p>The two operations use different call counts so per-operation grouping is verified to reflect
 * actual counts rather than an accidental match.
 *
 * <p>Another critical check is that <b>measured durations match real round-trip latency</b>. The
 * JAX-WS client delegates requests through a pipeline where synchronous calls run via
 * {@code Fiber.runSync} and asynchronous calls via {@code Fiber.start}; intercepting the wrong
 * hook still yields the right counts, but drops durations by one to two orders of magnitude.
 * Verification therefore enforces a minimum duration threshold.
 *
 * <p>The server publishes on {@code com.sun.net.httpserver}, bound only to 127.0.0.1, with no
 * external server dependencies.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... \
 *        -javaagent:dist/vlx-agent.jar=probes=webservices \
 *        -cp jaxws-rt.jar:...:classes vlxws.WebServiceDemo [port]
 * </pre>
 */
public class WebServiceDemo {

    /** Service port chosen from an uncommon port in the 10000-65535 range (avoiding 80/8080). */
    public static final int PORT = 19876;

    /** Number of placeOrder invocations. */
    public static final int PLACE_ORDER_CALLS = 40;
    /** Number of quote invocations. */
    public static final int QUOTE_CALLS = 15;

    /** Simple name of the service endpoint interface (first segment of the probe description). */
    public static final String SEI_NAME = "OrderService";

    private static final String NAMESPACE = "http://vlinx.io/vlx/ws";
    private static final String SERVICE_NAME = "OrderServiceService";

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;
        String address = "http://127.0.0.1:" + port + "/order";

        Endpoint endpoint = Endpoint.publish(address, new OrderServiceImpl());
        System.out.println("SOAP service published at " + address);

        try {
            // Build the client proxy from the server's generated WSDL so both sides share the exact
            // contract without checking in a handwritten WSDL or running code generation.
            // Convert via URI.toURL() instead of new URL(...), which is deprecated since JDK 20.
            Service service = Service.create(URI.create(address + "?wsdl").toURL(),
                    new QName(NAMESPACE, SERVICE_NAME));
            OrderService client = service.getPort(OrderService.class);

            long total = 0;
            long t0 = System.nanoTime();
            for (int i = 0; i < PLACE_ORDER_CALLS; i++) {
                total += client.placeOrder(i);
            }
            for (int i = 0; i < QUOTE_CALLS; i++) {
                total += client.quote(i);
            }
            long elapsed = System.nanoTime() - t0;

            int calls = PLACE_ORDER_CALLS + QUOTE_CALLS;
            System.out.printf("Completed: %d calls (placeOrder %d, quote %d), "
                            + "return sum %d, elapsed %.1f ms, %.0f us/call%n",
                    calls, PLACE_ORDER_CALLS, QUOTE_CALLS, total,
                    elapsed / 1e6, elapsed / 1000.0 / calls);
        } finally {
            endpoint.stop();
        }
    }
}
