package guide;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Built-in HTTP load generator: drives the active scenario endpoints from a pool of worker threads.
 *
 * <p>Bundling the load generator makes every scenario reproducible in a single run without manual
 * curl loops. Its throughput numbers also serve as the basis for measuring profiler overhead: for
 * the same machine and workload, the drop in throughput when an agent is attached directly
 * quantifies that profiler's overhead.
 */
final class LoadGenerator {

    private final String base;
    private final List<String> paths;
    private final int threads;
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final List<Thread> workers = new ArrayList<>();
    private volatile boolean running = true;

    LoadGenerator(int port, List<String> paths, int threads) {
        this.base = "http://127.0.0.1:" + port;
        this.paths = paths;
        this.threads = threads;
    }

    /** Fires a batch of one-shot requests concurrently without waiting. Used to trigger deadlock. */
    void fireOnce(List<String> prelude) {
        for (String path : prelude) {
            Thread t = new Thread(() -> request(path), "prelude");
            t.setDaemon(true);
            t.start();
        }
    }

    void start() {
        for (int i = 0; i < threads; i++) {
            int offset = i;
            Thread t = new Thread(() -> loop(offset), "load-" + i);
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }
    }

    void stop() {
        running = false;
    }

    long completed() {
        return completed.get();
    }

    long failed() {
        return failed.get();
    }

    private void loop(int offset) {
        // Pin each worker thread to a single endpoint rather than round-robining.
        // Round-robining would let slow endpoints (such as thread-pool starvation, which blocks for
        // several seconds) stall all workers and starve the remaining endpoints in the combined
        // scenario of samples.
        String path = paths.get(offset % paths.size());
        while (running) {
            if (request(path)) {
                completed.incrementAndGet();
            } else {
                failed.incrementAndGet();
            }
        }
    }

    private boolean request(String path) {
        // Deliberately omit disconnect(): once the response body is drained, HttpURLConnection
        // returns the socket to its keep-alive pool. Opening a new TCP connection per request would
        // spend most server CPU on connection setup and mask the actual business hot spots.
        HttpURLConnection conn;
        try {
            conn = (HttpURLConnection) URI.create(base + path).toURL().openConnection();
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(3000);
            int code = conn.getResponseCode();
            try (InputStream in = code < 400 ? conn.getInputStream() : conn.getErrorStream()) {
                if (in != null) {
                    in.readAllBytes();
                }
            }
            return code == 200;
        } catch (IOException e) {
            // Read timeouts count as failures; requests time out by design in the starvation scenario.
            return false;
        }
    }
}
