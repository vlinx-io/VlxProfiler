import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.apache.catalina.startup.Tomcat;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Cross-process tracing target for <b>immutable</b> HTTP clients: OkHttp and {@code java.net.http}.
 *
 * <h2>What It Demonstrates</h2>
 *
 * <p>Both clients use immutable request objects, so a probe cannot mutate headers upon entering the
 * send method. Instead, call-site rewriting replaces the request argument with a cloned request
 * carrying the {@code traceparent} header. This target proves the rewritten request reaches the
 * downstream service and links the downstream span to the upstream trace.
 *
 * <p>It also measures how much <b>{@code trace.injectFailed}</b> drops by running the same target
 * twice: once with {@code traceinject=off} (recording injection failures as-is) and once with
 * call-site injection enabled.
 *
 * <h2>Why the Frontend Runs Its Own Tomcat</h2>
 *
 * <p>Request replacement happens at {@code client.newCall(request)} / {@code client.send(request, ...)},
 * which requires an <b>active span</b> already on the thread so there is trace context to propagate.
 * Running an embedded Tomcat on the frontend mirrors a real gateway: an incoming request to
 * {@code /drive/{id}} opens a server span, and the outbound call executes inside that span.
 *
 * <p>The driver uses Apache HttpClient 5, whose request object is mutable and already verified to
 * inject headers directly. Using a known-good driver isolates any failure to the immutable-client
 * injection path.
 *
 * <h2>Spans per Request</h2>
 *
 * <pre>
 *   Driver          Frontend JVM                         Backend JVM
 *   ------          ------------                         -----------
 *   Apache ---> (1) Server span --OkHttp or JDK---> (2) Server span
 * </pre>
 *
 * <p>The parent of (2) is (1), <b>not</b> the frontend outbound client span. This is due to call
 * ordering: the immutable request object is finalized at {@code newCall} / {@code send}, whereas
 * the client span opens later when the probe intercepts {@code RealCall.execute()}. The trace ID is
 * accurate and the parent is a real span in the frontend snapshot, just one level coarser.
 *
 * <p>Usage:
 * <pre>
 *   java TraceHttpDemo back  &lt;local-port&gt; &lt;peer-port&gt; okhttp
 *   java TraceHttpDemo front &lt;local-port&gt; &lt;peer-port&gt; okhttp   # or jdk
 * </pre>
 */
public class TraceHttpDemo {

    /** Number of request rounds sent by the frontend. Read via reflection by verification harnesses. */
    public static final int ROUNDS = 12;

    /** Traces shared by both snapshots: ROUNDS regular traces plus the shutdown trace. */
    public static final int SHARED_TRACES = ROUNDS + 1;

    private static final CountDownLatch STOP = new CountDownLatch(1);

    public static void main(String[] args) throws Exception {
        String role = args.length > 0 ? args[0] : "front";
        int myPort = args.length > 1 ? Integer.parseInt(args[1]) : 18797;
        int peerPort = args.length > 2 ? Integer.parseInt(args[2]) : 18798;
        String client = args.length > 3 ? args[3] : "okhttp";
        if ("back".equals(role)) {
            runBackend(myPort);
        } else {
            runFrontend(myPort, peerPort, client);
        }
    }

    // ---------------- Backend ----------------

    private static void runBackend(int myPort) throws Exception {
        Tomcat tomcat = startTomcat(myPort, "orders", new OrderServlet(), "/orders/*");
        System.out.println("Backend started on 127.0.0.1:" + myPort);
        if (!STOP.await(180, TimeUnit.SECONDS)) {
            System.out.println("Backend timed out waiting for shutdown signal; exiting");
        }
        tomcat.stop();
        tomcat.destroy();
        System.out.println("Backend finished: handled " + OrderServlet.handled() + " requests");
        // Print once for independent W3C Trace Context format validation.
        System.out.println("Backend received traceparent = " + OrderServlet.firstHeader());
    }

    /** Backend endpoint. Echoes the received header back to the frontend without further hops. */
    public static class OrderServlet extends HttpServlet {
        private static final java.util.concurrent.atomic.AtomicInteger HANDLED =
                new java.util.concurrent.atomic.AtomicInteger();
        private static volatile String FIRST_HEADER;

        static int handled() {
            return HANDLED.get();
        }

        static String firstHeader() {
            return FIRST_HEADER;
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                throws IOException {
            String received = req.getHeader("traceparent");
            if (FIRST_HEADER == null && received != null) {
                FIRST_HEADER = received;
            }
            HANDLED.incrementAndGet();
            resp.getWriter().write(received == null ? "none" : received);
            if (req.getRequestURI().endsWith("/stop")) {
                resp.flushBuffer();
                STOP.countDown();
            }
        }
    }

    // ---------------- Frontend ----------------

    private static void runFrontend(int myPort, int peerPort, String client) throws Exception {
        String base = "http://127.0.0.1:" + peerPort;
        Tomcat tomcat = startTomcat(myPort, "drive", new DriveServlet(base, client), "/drive/*");
        System.out.println("Frontend started on 127.0.0.1:" + myPort + ", backend on " + peerPort
                + ", outbound client: " + client);

        try (CloseableHttpClient driver = HttpClients.createDefault()) {
            if (!waitForPeer(peerPort, 30)) {
                throw new IllegalStateException("Timed out waiting for backend (" + base + ")");
            }
            for (int i = 0; i < ROUNDS; i++) {
                get(driver, "http://127.0.0.1:" + myPort + "/drive/" + i);
            }
            System.out.println("Frontend finished sending " + ROUNDS + " rounds");
            // The shutdown call goes directly from the Apache driver to the backend (mutable request path).
            get(driver, base + "/orders/stop");
        }
        Thread.sleep(500);
        tomcat.stop();
        tomcat.destroy();
        DriveServlet.shutdown();
    }

    /** Frontend endpoint: handles incoming requests and calls the backend with an immutable HTTP client. */
    public static class DriveServlet extends HttpServlet {
        private static final OkHttpClient OK = new OkHttpClient();
        private static final java.net.http.HttpClient JDK =
                java.net.http.HttpClient.newHttpClient();

        private final String base;
        private final String client;

        DriveServlet(String base, String client) {
            this.base = base;
            this.client = client;
        }

        static void shutdown() {
            OK.dispatcher().executorService().shutdown();
            OK.connectionPool().evictAll();
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                throws IOException {
            String path = req.getRequestURI();
            String id = path.substring(path.lastIndexOf('/') + 1);
            String url = base + "/orders/" + id;
            String echoed = "jdk".equals(client) ? callJdk(url) : callOkHttp(url);
            resp.getWriter().write(echoed);
        }

        /** Call site: the {@code request} argument to {@code newCall(request)} is replaced with a header-injected copy. */
        private String callOkHttp(String url) throws IOException {
            Request request = new Request.Builder().url(url).build();
            try (Response response = OK.newCall(request).execute()) {
                return response.body() == null ? "" : response.body().string();
            }
        }

        /** Call site: the first argument to {@code send(request, bodyHandler)} is replaced with a header-injected copy. */
        private String callJdk(String url) throws IOException {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).build();
            try {
                return JDK.send(request, HttpResponse.BodyHandlers.ofString()).body();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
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
        tomcat.setBaseDir(Files.createTempDirectory("vlx-tracehttp").toString());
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

    private static String get(CloseableHttpClient client, String url) throws IOException {
        HttpGet request = new HttpGet(url);
        return client.execute(request, response -> {
            if (response.getEntity() == null) {
                return "";
            }
            return new String(response.getEntity().getContent().readAllBytes(),
                    StandardCharsets.UTF_8);
        });
    }
}
