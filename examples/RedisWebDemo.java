import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.startup.Tomcat;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;

/**
 * Embedded Tomcat + live Redis probe demo workload with two endpoints issuing distinct Redis
 * command patterns.
 *
 * <p>Verifies that Redis probe events attach accurately to HTTP request splits so per-endpoint
 * Redis call counts can be inspected. Following the same pattern as {@code WebShopDemo}, both
 * endpoints fetch {@code user:{}}, causing the same command template to appear under both
 * endpoints with per-endpoint counts matching each endpoint's exact invocation count.
 *
 * <ul>
 *   <li>{@code GET /cart/{id}}: fetches user and cart (two GET commands).</li>
 *   <li>{@code GET /home}: fetches user and batch-fetches recommendations (one GET and one MGET).</li>
 * </ul>
 *
 * <p>The two endpoints are invoked different numbers of times so matching counts cannot happen by
 * coincidence.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:... -javaagent:dist/vlx-agent.jar=probes=redis:http \
 *        -cp ... RedisWebDemo [rounds] [http-port] [redis-host] [redis-port]
 * </pre>
 */
public class RedisWebDemo {

    /** Number of {@code /cart/{id}} calls per round. */
    public static final int CART_PER_ROUND = 3;
    /** Invoke {@code /home} once every N rounds. */
    public static final int HOME_EVERY = 5;

    private static JedisPool pool;

    public static void main(String[] args) throws Exception {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 40;
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 18783;
        String redisHost = args.length > 2 ? args[2] : "127.0.0.1";
        int redisPort = args.length > 3 ? Integer.parseInt(args[3]) : 18781;

        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(8);
        pool = new JedisPool(config, redisHost, redisPort, 3000);
        seed();

        Tomcat tomcat = new Tomcat();
        tomcat.setPort(port);
        // Bind strictly to IPv4 loopback to avoid dual-stack resolution mismatches.
        tomcat.setHostname("127.0.0.1");
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        tomcat.setBaseDir(Files.createTempDirectory("vlx-redisweb").toString());

        var ctx = tomcat.addContext("", null);
        Tomcat.addServlet(ctx, "cart", new CartServlet());
        ctx.addServletMappingDecoded("/cart/*", "cart");
        Tomcat.addServlet(ctx, "home", new HomeServlet());
        ctx.addServletMappingDecoded("/home", "home");

        tomcat.start();
        System.out.println("Tomcat listening on 127.0.0.1:" + port);

        String base = "http://127.0.0.1:" + port;
        long t0 = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            for (int k = 0; k < CART_PER_ROUND; k++) {
                call(base + "/cart/" + ((i * CART_PER_ROUND + k) % 500));
            }
            if (i % HOME_EVERY == 0) {
                call(base + "/home");
            }
        }
        long elapsed = System.nanoTime() - t0;
        int cartCalls = rounds * CART_PER_ROUND;
        int homeCalls = (rounds + HOME_EVERY - 1) / HOME_EVERY;
        System.out.printf("Done: /cart/{} %d calls, /home %d calls, elapsed=%.1f ms%n",
                cartCalls, homeCalls, elapsed / 1e6);

        tomcat.stop();
        tomcat.destroy();
        pool.close();
    }

    private static void seed() {
        try (Jedis jedis = pool.getResource()) {
            for (int i = 0; i < 500; i++) {
                jedis.set("user:" + i, "name-" + i);
                jedis.set("cart:" + i, "items-" + (i % 13));
            }
        }
    }

    private static void call(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("GET");
        try (InputStream in = c.getInputStream()) {
            while (in.read() >= 0) {
                // Drain response body so keep-alive connections return cleanly to the pool.
            }
        } catch (IOException e) {
            // HTTP error responses are realistic outcomes and should not abort the workload.
        }
        c.disconnect();
    }

    /** Fetches user and cart entries from Redis. */
    public static class CartServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            int id = idOf(req);
            try (Jedis jedis = pool.getResource()) {
                jedis.get("user:" + id);
                jedis.get("cart:" + id);
            }
            resp.getWriter().write("ok");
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

    /** Fetches user and batch-fetches recommendations from Redis. */
    public static class HomeServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            try (Jedis jedis = pool.getResource()) {
                jedis.get("user:0");
                jedis.mget("user:1", "user:2", "user:3");
            }
            resp.getWriter().write("ok");
        }
    }
}
