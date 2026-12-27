import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.startup.Tomcat;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;

import java.io.IOException;
import java.nio.file.Files;

/**
 * Outbound HTTP request target: embedded Tomcat acts as the downstream service while
 * Apache HttpClient issues requests from the same process.
 *
 * <p>Verifies the HTTP client probe. Together with the HTTP server probe, they form a pair:
 * the server probe answers "which incoming endpoint is slow," while the client probe answers
 * "which downstream service I call is slow." In microservices, an endpoint is often slow
 * not because of local CPU work, but because it waits on a slow downstream call.
 *
 * <p>The two downstream endpoints are intentionally one fast and one slow, with inverted call
 * counts so the slow endpoint is called much less often. Sorting by call count hides the
 * bottleneck, whereas sorting by per-call latency immediately exposes it.
 */
public class HttpClientDemo {

    public static void main(String[] args) throws Exception {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 60;
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 18771;

        Tomcat tomcat = new Tomcat();
        tomcat.setPort(port);
        tomcat.setHostname("127.0.0.1");
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        tomcat.setBaseDir(Files.createTempDirectory("vlx-httpclient").toString());
        var ctx = tomcat.addContext("", null);
        Tomcat.addServlet(ctx, "fast", new SleepyServlet(0));
        ctx.addServletMappingDecoded("/inventory/*", "fast");
        Tomcat.addServlet(ctx, "slow", new SleepyServlet(12));
        ctx.addServletMappingDecoded("/pricing/*", "slow");
        tomcat.start();

        String base = "http://127.0.0.1:" + port;
        try (CloseableHttpClient client = HttpClients.createDefault()) {
            for (int i = 0; i < rounds; i++) {
                // Call the fast endpoint three times per round.
                for (int k = 0; k < 3; k++) {
                    call(client, base + "/inventory/stock/" + (i * 3 + k));
                }
                // Call the slow endpoint once every five rounds.
                if (i % 5 == 0) {
                    call(client, base + "/pricing/quote/" + i);
                }
            }
        }
        System.out.printf("Done: %d rounds, %d requests sent%n", rounds, rounds * 3 + rounds / 5);

        tomcat.stop();
        tomcat.destroy();
    }

    private static void call(CloseableHttpClient client, String url) throws IOException {
        HttpGet get = new HttpGet(url);
        client.execute(get, response -> {
            if (response.getEntity() != null) {
                response.getEntity().getContent().close();
            }
            return null;
        });
    }

    /** Downstream servlet that sleeps for a configured duration to simulate fast vs. slow calls. */
    public static class SleepyServlet extends HttpServlet {
        private final int millis;

        SleepyServlet(int millis) {
            this.millis = millis;
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            if (millis > 0) {
                try {
                    Thread.sleep(millis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            resp.getWriter().write("ok");
        }
    }
}
