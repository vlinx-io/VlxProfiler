package vlxws;

import jakarta.xml.ws.AsyncHandler;
import jakarta.xml.ws.Endpoint;
import jakarta.xml.ws.Response;
import jakarta.xml.ws.Service;

import javax.xml.namespace.QName;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Asynchronous target workload for the Web Services probe: publishes a SOAP endpoint and invokes it
 * asynchronously from the same process.
 *
 * <p>This verifies the core requirement of asynchronous request tracking: <b>sending the request
 * and receiving the response happen in different method calls</b>. JAX-WS hands an asynchronous
 * request off to a pipeline and returns in microseconds, while the actual round trip finishes on
 * another thread. If a probe only times the submission call, the event count still matches, but the
 * recorded duration drops by two to three orders of magnitude. Verification therefore enforces a
 * duration floor anchored to the deliberate server-side pause.
 *
 * <p>Both asynchronous styles are exercised with distinct call counts so per-operation aggregation
 * is genuinely validated:
 *
 * <ul>
 *   <li>Polling: submits a batch of {@code Response} handles before calling {@code get()} on each.
 *       Keeping multiple requests in flight simultaneously ensures that any pairing bug using a
 *       reused object as a correlation key fails immediately.</li>
 *   <li>Callback: passes an {@code AsyncHandler} with {@code Future<?>} so JAX-WS delivers the
 *       response via callback on another thread.</li>
 * </ul>
 *
 * <p>The server pauses for {@link #SERVER_DELAY_MS} ms before handling each request. This is not
 * meant to simulate slow business logic; it ensures the round-trip duration floor holds (at least
 * the pause when paired properly, versus microseconds when only dispatch is measured).
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... \
 *        -javaagent:dist/vlx-agent.jar=probes=webservices \
 *        -cp jaxws-rt.jar:...:classes vlxws.WebServiceAsyncDemo [port]
 * </pre>
 */
public class WebServiceAsyncDemo {

    /** Service port chosen from an uncommon port in the 10000-65535 range. */
    public static final int PORT = 18841;

    /** Number of polling asynchronous invocations. */
    public static final int POLLING_CALLS = 24;
    /** Number of callback asynchronous invocations. */
    public static final int CALLBACK_CALLS = 9;
    /** Total asynchronous invocations, verified against async.issued and async.paired. */
    public static final int ASYNC_CALLS = POLLING_CALLS + CALLBACK_CALLS;

    /** Number of synchronous invocations, ensuring async instrumentation does not break sync calls. */
    public static final int SYNC_CALLS = 5;

    /** Server pause before each request, used as the lower bound for paired duration checks. */
    public static final int SERVER_DELAY_MS = 20;

    /** Simple name of the service endpoint interface (first segment of the probe description). */
    public static final String SEI_NAME = "OrderServiceAsync";

    /** Asynchronous method name (second segment of the probe description). */
    public static final String ASYNC_METHOD = "placeOrderAsync";
    /** Synchronous method name. */
    public static final String SYNC_METHOD = "placeOrder";

    private static final String NAMESPACE = "http://vlinx.io/vlx/ws";
    private static final String SERVICE_NAME = "OrderServiceService";

    /** Maximum wait time for all callbacks to complete; fail explicitly if exceeded. */
    private static final int WAIT_SECONDS = 120;

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;
        String address = "http://127.0.0.1:" + port + "/order";

        Endpoint endpoint = Endpoint.publish(address, new SlowOrderServiceImpl());
        System.out.println("SOAP service published at " + address);

        try {
            // Build the client proxy from the server's generated WSDL so both sides share the exact contract.
            // Convert via URI.toURL() instead of new URL(...), which is deprecated since JDK 20.
            Service service = Service.create(URI.create(address + "?wsdl").toURL(),
                    new QName(NAMESPACE, SERVICE_NAME));
            OrderServiceAsync client = service.getPort(OrderServiceAsync.class);

            long t0 = System.nanoTime();

            // Submit all polling requests first, then collect results so multiple calls stay in flight together.
            List<Response<Object>> pending = new ArrayList<>(POLLING_CALLS);
            for (int i = 0; i < POLLING_CALLS; i++) {
                pending.add(client.placeOrderAsync(i));
            }
            long polled = 0;
            for (Response<Object> response : pending) {
                // The return value is a runtime-generated wrapper with no compile-time type,
                // so count non-null responses without inspecting inner fields.
                polled += response.get(WAIT_SECONDS, TimeUnit.SECONDS) == null ? 0 : 1;
            }

            // Callback style: JAX-WS invokes the handler on another thread when each response arrives.
            CountDownLatch done = new CountDownLatch(CALLBACK_CALLS);
            List<Future<?>> futures = new ArrayList<>(CALLBACK_CALLS);
            for (int i = 0; i < CALLBACK_CALLS; i++) {
                AsyncHandler<Object> handler = response -> {
                    try {
                        response.get();
                    } catch (Exception ignored) {
                        // Errors inside the callback do not affect probe verification; still count down.
                    } finally {
                        done.countDown();
                    }
                };
                futures.add(client.placeOrderAsync(i, handler));
            }
            if (!done.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Callbacks did not all arrive within " + WAIT_SECONDS + " seconds");
            }
            for (Future<?> future : futures) {
                future.get(WAIT_SECONDS, TimeUnit.SECONDS);
            }

            // Synchronous calls: confirm the synchronous path still works alongside async calls.
            long synced = 0;
            for (int i = 0; i < SYNC_CALLS; i++) {
                synced += client.placeOrder(i);
            }

            long elapsed = System.nanoTime() - t0;
            System.out.printf("Completed: %d async calls (%d polling, %d callback), %d sync calls, "
                            + "%d polling responses received, sync sum %d, "
                            + "elapsed %.1f ms, server delay %d ms%n",
                    ASYNC_CALLS, POLLING_CALLS, CALLBACK_CALLS, SYNC_CALLS,
                    polled, synced, elapsed / 1e6, SERVER_DELAY_MS);
        } finally {
            endpoint.stop();
        }
    }
}
