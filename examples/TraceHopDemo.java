import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.startup.Tomcat;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;

import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Cross-process request tracing target: two JVMs call each other so a single request produces four spans.
 *
 * <h2>What It Demonstrates</h2>
 *
 * <p>When two processes record separate snapshots, calls in one snapshot have no knowledge of calls
 * in the other. Request tracing links them together: the caller writes a trace identifier into the
 * {@code traceparent} HTTP header, and the callee reads and continues it so spans across both
 * snapshots can be stitched together by the same trace ID.
 *
 * <h2>Four Spans per Request</h2>
 *
 * <pre>
 *   Frontend JVM                        Backend JVM
 *   ------------                        -----------
 *   (1) Client span  --traceparent-->   (2) Server span
 *                                            |
 *   (4) Server span  <--traceparent--   (3) Client span
 * </pre>
 *
 * <p>All four spans belong to the same trace, with two spans in each snapshot. Verification checks
 * the <b>parent-child relationships</b>: the parent of (2) must be (1), and the parent of (4) must
 * be (3). Matching trace IDs alone is insufficient because it only proves a header was sent, not
 * that the propagated span context is valid.
 *
 * <h2>Usage</h2>
 *
 * <pre>
 *   java TraceHopDemo back  &lt;local-port&gt; &lt;peer-port&gt;   # Start backend first
 *   java TraceHopDemo front &lt;local-port&gt; &lt;peer-port&gt;   # Then start frontend
 * </pre>
 *
 * <p>After sending {@link #ROUNDS} rounds of requests, the frontend calls {@code /orders/stop} on
 * the backend so the backend shuts down cleanly and flushes its snapshot. Both sides must exit
 * normally for complete snapshots to be written.
 */
public class TraceHopDemo {

    /** Number of request rounds sent by the frontend. Read via reflection by verification harnesses. */
    public static final int ROUNDS = 12;

    /**
     * Expected number of spans per snapshot.
     *
     * <p>Frontend: {@link #ROUNDS} outbound calls plus one shutdown call ({@code ROUNDS + 1} client
     * spans) and {@code ROUNDS} callback requests from the backend ({@code ROUNDS} server spans).
     * The backend has the mirror counts, giving the same total on both sides.
     *
     * <p>The shutdown round performs a single hop: when the backend receives {@code /orders/stop},
     * it returns immediately without calling back into the frontend, so that trace has only two spans.
     */
    public static final int SPANS_PER_SIDE = ROUNDS * 2 + 1;

    /** Number of complete four-span traces. The two-span shutdown round is excluded. */
    public static final int FULL_TRACES = ROUNDS;

    /** Total number of distinct traces across both sides: ROUNDS full traces plus the shutdown trace. */
    public static final int TRACES = ROUNDS + 1;

    public static void main(String[] args) throws Exception {
        String role = args.length > 0 ? args[0] : "front";
        int myPort = args.length > 1 ? Integer.parseInt(args[1]) : 18798;
        int peerPort = args.length > 2 ? Integer.parseInt(args[2]) : 18799;
        if ("back".equals(role)) {
            runBackend(myPort, peerPort);
        } else {
            runFrontend(myPort, peerPort);
        }
    }

    // ---------------- Backend ----------------

    private static final CountDownLatch STOP = new CountDownLatch(1);

    private static void runBackend(int myPort, int peerPort) throws Exception {
        Tomcat tomcat = startTomcat(myPort, "orders", new OrderServlet(peerPort), "/orders/*");
        System.out.println("Backend started on 127.0.0.1:" + myPort + ", frontend on " + peerPort);
        // Serve until the frontend signals shutdown. Exit on timeout to avoid hanging runs.
        if (!STOP.await(180, TimeUnit.SECONDS)) {
            System.out.println("Backend timed out waiting for shutdown signal; exiting");
        }
        tomcat.stop();
        tomcat.destroy();
        BACKEND_CLIENT.close();
        System.out.println("Backend finished: handled " + OrderServlet.handled() + " requests, "
                + "called back frontend " + OrderServlet.calledBack() + " times");
    }

    /** Shared backend HTTP client to avoid creating a connection pool per request. */
    private static final CloseableHttpClient BACKEND_CLIENT = HttpClients.createDefault();

    /**
     * Backend endpoint. On each request it <b>calls back into the frontend</b> so that one trace
     * leaves two spans in each snapshot, verifying header propagation in both directions.
     */
    public static class OrderServlet extends HttpServlet {
        private static final java.util.concurrent.atomic.AtomicInteger HANDLED =
                new java.util.concurrent.atomic.AtomicInteger();
        private static final java.util.concurrent.atomic.AtomicInteger CALLED_BACK =
                new java.util.concurrent.atomic.AtomicInteger();

        private final int peerPort;

        OrderServlet(int peerPort) {
            this.peerPort = peerPort;
        }

        static int handled() {
            return HANDLED.get();
        }

        static int calledBack() {
            return CALLED_BACK.get();
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                throws IOException {
            String path = req.getRequestURI();
            if (path.endsWith("/stop")) {
                resp.getWriter().write("stopping");
                resp.flushBuffer();
                STOP.countDown();
                return;
            }
            HANDLED.incrementAndGet();
            // Echo the received header back to the frontend for independent W3C format validation.
            String received = req.getHeader("traceparent");
            // Call back into the frontend; the client probe injects the header for this hop.
            String id = path.substring(path.lastIndexOf('/') + 1);
            call(BACKEND_CLIENT, "http://127.0.0.1:" + peerPort + "/audit/" + id);
            CALLED_BACK.incrementAndGet();
            resp.getWriter().write(received == null ? "none" : received);
        }
    }

    // ---------------- Frontend ----------------

    private static void runFrontend(int myPort, int peerPort) throws Exception {
        Tomcat tomcat = startTomcat(myPort, "audit", new AuditServlet(), "/audit/*");
        System.out.println("Frontend started on 127.0.0.1:" + myPort + ", backend on " + peerPort);

        String base = "http://127.0.0.1:" + peerPort;
        try (CloseableHttpClient client = HttpClients.createDefault()) {
            // Wait for the backend to come up; fail clearly instead of sending doomed requests.
            if (!waitForPeer(peerPort, 30)) {
                throw new IllegalStateException("Timed out waiting for backend (" + base + ")");
            }
            for (int i = 0; i < ROUNDS; i++) {
                String header = get(client, base + "/orders/" + i);
                if (i == 0) {
                    // Print once so external checks can validate it against the W3C Trace Context spec.
                    System.out.println("Backend received traceparent = " + header);
                }
            }
            System.out.println("Frontend finished sending " + ROUNDS + " rounds; audit callbacks handled: "
                    + AuditServlet.handled());
            get(client, base + "/orders/stop");
        }
        // Give the backend a moment to shut down and flush the final spans into its snapshot.
        Thread.sleep(500);
        tomcat.stop();
        tomcat.destroy();
    }

    /** Frontend callback endpoint invoked by the backend. */
    public static class AuditServlet extends HttpServlet {
        private static final java.util.concurrent.atomic.AtomicInteger HANDLED =
                new java.util.concurrent.atomic.AtomicInteger();

        static int handled() {
            return HANDLED.get();
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                throws IOException {
            HANDLED.incrementAndGet();
            resp.getWriter().write("audited");
        }
    }

    // ---------------- Shared Helpers ----------------

    private static Tomcat startTomcat(int port, String name, HttpServlet servlet,
                                      String mapping) throws Exception {
        Tomcat tomcat = new Tomcat();
        tomcat.setPort(port);
        // Bind strictly to IPv4 loopback to avoid dual-stack listener mismatches.
        tomcat.setHostname("127.0.0.1");
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        tomcat.setBaseDir(Files.createTempDirectory("vlx-tracehop").toString());
        var ctx = tomcat.addContext("", null);
        Tomcat.addServlet(ctx, name, servlet);
        ctx.addServletMappingDecoded(mapping, name);
        tomcat.start();
        return tomcat;
    }

    /**
     * Waits until the peer port accepts TCP connections.
     *
     * <p><b>Intentionally avoids using an HTTP client for readiness probing.</b> HTTP probes would
     * be recorded as spans, making the span count nondeterministic depending on startup timing.
     * A raw TCP connect creates zero spans.
     */
    private static boolean waitForPeer(int port, int seconds) {
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket probe = new java.net.Socket()) {
                probe.connect(new java.net.InetSocketAddress("127.0.0.1", port), 500);
                return true;
            } catch (IOException retry) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /** Sends an HTTP GET request and returns the response body as UTF-8 text. */
    private static String get(CloseableHttpClient client, String url) throws IOException {
        HttpGet request = new HttpGet(url);
        return client.execute(request, response -> {
            if (response.getEntity() == null) {
                return "";
            }
            return new String(response.getEntity().getContent().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
        });
    }

    private static void call(CloseableHttpClient client, String url) throws IOException {
        get(client, url);
    }
}
