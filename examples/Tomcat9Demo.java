import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.catalina.startup.Tomcat;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;

/**
 * Servlet 4 ({@code javax.servlet}) web probe demo running on embedded Tomcat 9.
 *
 * <p>Guards against a regression where a package-prefix guard on {@code javax/} blocked
 * instrumentation of {@code javax.servlet.http.HttpServlet.service}. Because {@code javax.servlet}
 * is loaded by the application class loader (not the bootstrap/JDK loader), filtering by class
 * loader allows {@code javax.servlet} to be instrumented cleanly across Tomcat 9, Jetty 9, and
 * other Servlet 4 containers without container-specific fallbacks.
 *
 * <p>Pairs with {@code WebShopDemo} (Tomcat 10 / {@code jakarta.servlet}) to verify both Servlet
 * API generations. All three endpoints execute distinct, constant request counts so automated
 * checks can assert exact per-endpoint totals via reflection.
 */
public class Tomcat9Demo {

    /** Default listening port. */
    public static final int PORT = 18793;

    /** Number of {@code GET /orders/{}} requests. */
    public static final int ORDER_GETS = 120;

    /** Number of {@code POST /orders/{}} requests. */
    public static final int ORDER_POSTS = 40;

    /** Number of {@code GET /reports/top} requests. */
    public static final int REPORT_GETS = 25;

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;

        Tomcat tomcat = new Tomcat();
        tomcat.setPort(port);
        // Bind strictly to IPv4 loopback to avoid dual-stack resolution mismatches.
        tomcat.setHostname("127.0.0.1");
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        tomcat.setBaseDir(Files.createTempDirectory("vlx-tomcat9").toString());

        org.apache.catalina.Context ctx = tomcat.addContext("", null);
        Tomcat.addServlet(ctx, "orders", new OrderServlet());
        ctx.addServletMappingDecoded("/orders/*", "orders");
        Tomcat.addServlet(ctx, "reports", new ReportServlet());
        ctx.addServletMappingDecoded("/reports/*", "reports");

        tomcat.start();
        System.out.println("Tomcat 9 listening on 127.0.0.1:" + port
                + ", servlet=" + HttpServlet.class.getName()
                + ", classLoader=" + HttpServlet.class.getClassLoader());

        String base = "http://127.0.0.1:" + port;
        long t0 = System.nanoTime();
        // Issue each endpoint's exact batch separately so per-endpoint mismatches are unambiguous.
        for (int i = 0; i < ORDER_GETS; i++) {
            call(base + "/orders/" + (i % 500), "GET");
        }
        for (int i = 0; i < ORDER_POSTS; i++) {
            call(base + "/orders/" + (i % 500), "POST");
        }
        for (int i = 0; i < REPORT_GETS; i++) {
            call(base + "/reports/top", "GET");
        }
        long elapsed = System.nanoTime() - t0;
        System.out.printf("Done: %d requests (GET /orders %d, POST /orders %d, "
                        + "GET /reports/top %d), elapsed=%.1f ms%n",
                ORDER_GETS + ORDER_POSTS + REPORT_GETS,
                ORDER_GETS, ORDER_POSTS, REPORT_GETS, elapsed / 1e6);

        tomcat.stop();
        tomcat.destroy();
    }

    private static void call(String url, String method) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setDoOutput("POST".equals(method));
        if ("POST".equals(method)) {
            c.getOutputStream().close();
        }
        try (InputStream in = c.getInputStream()) {
            while (in.read() >= 0) {
                // Drain response body so keep-alive connections return cleanly to the pool.
            }
        } catch (IOException e) {
            // HTTP error responses are realistic outcomes and should not abort the workload.
        }
        c.disconnect();
    }

    /** Fast point lookup (GET) and update (POST) with numeric path IDs to verify URL normalization. */
    public static class OrderServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                throws IOException {
            resp.getWriter().write("order " + idOf(req));
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp)
                throws IOException {
            resp.getWriter().write("updated " + idOf(req));
        }

        private static int idOf(HttpServletRequest req) {
            String path = req.getPathInfo();
            if (path == null || path.length() < 2) {
                return 0;
            }
            try {
                return Integer.parseInt(path.substring(1));
            } catch (NumberFormatException e) {
                return 0;
            }
        }
    }

    /** Slower endpoint that burns CPU so sorting by duration differs from sorting by call count. */
    public static class ReportServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                throws IOException {
            long sum = 0;
            for (int i = 0; i < 200_000; i++) {
                sum += i % 7;
            }
            resp.getWriter().write("top " + sum);
        }
    }
}
