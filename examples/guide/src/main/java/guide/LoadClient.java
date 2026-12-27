package guide;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Load-generator client: sends HTTP requests from a separate process and measures throughput.
 *
 * <pre>
 *   java -cp guide-shop.jar guide.LoadClient --scenario cpu --seconds 30
 * </pre>
 *
 * <p>Running load generation in a separate process serves two purposes. First, the profiler agent
 * attaches only to the server JVM so recorded samples reflect server work alone rather than client
 * network I/O. Second, when comparing profiler overhead, the client is unaffected by the agent and
 * throughput deltas reflect server-side slowdown directly.
 *
 * <p>The final line always starts with {@code RESULT} so comparison scripts can parse throughput.
 */
public final class LoadClient {

    private LoadClient() {
    }

    public static void main(String[] args) throws Exception {
        Scenario scenario = Scenario.parse(Args.value(args, "--scenario", "cpu"));
        int seconds = Integer.parseInt(Args.value(args, "--seconds", "30"));
        int threads = Integer.parseInt(Args.value(args, "--threads", "16"));
        int port = Integer.parseInt(Args.value(args, "--port", String.valueOf(ShopApp.DEFAULT_PORT)));
        boolean shutdown = Args.has(args, "--shutdown");

        String base = "http://127.0.0.1:" + port;
        if (!waitForServer(base, 120)) {
            System.out.println("Server was not ready after 120 seconds: " + base);
            System.exit(2);
        }

        System.out.printf("Scenario: %s (%s)%n", scenario.id, scenario.problem);
        System.out.printf("Load target %s, duration %d s, client threads %d%n", base, seconds, threads);

        LoadGenerator load = new LoadGenerator(port, scenario.paths, threads);
        long startNanos = System.nanoTime();
        load.fireOnce(scenario.prelude);
        load.start();

        long lastCompleted = 0;
        // Record the completed count and timestamp at 10 s. During the first 10 s the JIT compiler
        // is still warming up hot code, causing lower and noisier throughput; steady-state
        // measurements after warmup make overhead comparisons consistent.
        long steadyStartCompleted = -1;
        long steadyStartNanos = 0;
        for (int elapsed = 5; elapsed <= seconds; elapsed += 5) {
            Thread.sleep(5000);
            long done = load.completed();
            if (elapsed == 10) {
                steadyStartCompleted = done;
                steadyStartNanos = System.nanoTime();
            }
            System.out.printf("[%3ds] completed=%d failed=%d last5s=%.0f ops/s%s%n",
                    elapsed, done, load.failed(), (done - lastCompleted) / 5.0, serverStats(base));
            lastCompleted = done;
        }
        int remainder = seconds % 5;
        if (remainder > 0) {
            Thread.sleep(remainder * 1000L);
        }

        load.stop();
        long endNanos = System.nanoTime();
        double elapsedSeconds = (endNanos - startNanos) / 1e9;
        long done = load.completed();
        double steadyOps = steadyStartCompleted < 0 || endNanos <= steadyStartNanos
                ? done / elapsedSeconds
                : (done - steadyStartCompleted) / ((endNanos - steadyStartNanos) / 1e9);

        System.out.println(String.format(Locale.ROOT,
                "RESULT scenario=%s seconds=%.1f completed=%d failed=%d opsPerSec=%.1f steadyOpsPerSec=%.1f",
                scenario.id, elapsedSeconds, done, load.failed(), done / elapsedSeconds, steadyOps));

        if (shutdown) {
            get(base + "/shutdown", 5000);
        }
        System.exit(0);
    }

    private static boolean waitForServer(String base, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            if ("pong".equals(get(base + "/ping", 1000))) {
                return true;
            }
            Thread.sleep(300);
        }
        return false;
    }

    private static String serverStats(String base) {
        String stats = get(base + "/stats", 2000);
        return stats == null || stats.isEmpty() ? "" : ", " + stats;
    }

    private static String get(String url, int timeoutMillis) {
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setConnectTimeout(timeoutMillis);
            conn.setReadTimeout(timeoutMillis);
            try (InputStream in = conn.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            } finally {
                conn.disconnect();
            }
        } catch (Exception e) {
            return null;
        }
    }
}
