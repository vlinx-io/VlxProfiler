package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Monitor contention graph tests: verifies that all three edge kinds are built accurately
 * and that time-window aggregation sums consistently.
 *
 * <p>The fixture contains six hand-crafted monitor events whose counts and durations can be
 * verified by inspection:
 *
 * <pre>
 *   ms    kind      thread     monitor   owner      duration
 *   10    blocked   alpha(1)   lockA     beta(2)    5ms
 *   20    blocked   alpha(1)   lockA     beta(2)    7ms
 *   30    waited    alpha(1)   lockB     -          9ms
 *   40    blocked   gamma(3)   lockA     beta(2)    3ms
 *   60    blocked   beta(2)    lockB     alpha(1)   4ms
 *   70    waited    gamma(3)   lockB     -          1ms
 * </pre>
 *
 * <p>Repeated contentions by the same thread on the same monitor collapse into a single edge
 * with accumulated counts. Across the full recording, the expected edges are:
 *
 * <ul>
 *   <li>3 blocked edges: alpha->lockA (2x, 12ms), gamma->lockA (1x, 3ms), beta->lockB (1x, 4ms)</li>
 *   <li>2 waited edges: alpha->lockB (1x, 9ms), gamma->lockB (1x, 1ms)</li>
 *   <li>2 held edges: lockA->beta (blocked others 3x, 15ms total), lockB->alpha (1x, 4ms)</li>
 * </ul>
 */
class MonitorsGraphApiTest {

    private static final long MS = 1_000_000L;

    @TempDir
    Path dir;

    @Test
    void buildsAllThreeEdgeKindsWithAccurateCountsAndDurations() throws Exception {
        Path snapshot = writeFixture(dir.resolve("graph.vlxsnap"));
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            Map<String, Object> graph = get(router, base + "/monitors/graph");
            assertEquals(6L, num(graph.get("eventCount")));
            assertEquals(Boolean.TRUE, graph.get("wholeRange"));

            Map<?, ?> edgeCounts = (Map<?, ?>) graph.get("edgeCounts");
            assertEquals(3L, num(edgeCounts.get("blocked")));
            assertEquals(2L, num(edgeCounts.get("waited")));
            assertEquals(2L, num(edgeCounts.get("held")));

            List<?> edges = (List<?>) graph.get("edges");
            Map<?, ?> blockedOnA = edge(edges, "blocked", "alpha", "java.lang.Object#100");
            assertEquals(2L, num(blockedOnA.get("count")));
            assertEquals(12 * MS, num(blockedOnA.get("totalDurationNanos")));
            assertEquals(7 * MS, num(blockedOnA.get("maxDurationNanos")));

            // Held edges are derived from the owner field of blocked events: lock A blocked
            // threads three times for 15 ms total, with beta as the owner every time, yielding one edge.
            Map<?, ?> heldA = edge(edges, "held", "beta", "java.lang.Object#100");
            assertEquals(3L, num(heldA.get("count")));
            assertEquals(15 * MS, num(heldA.get("totalDurationNanos")));

            Map<?, ?> waitedOnB = edge(edges, "waited", "alpha", "java.lang.Object#200");
            assertEquals(1L, num(waitedOnB.get("count")));
            assertEquals(9 * MS, num(waitedOnB.get("totalDurationNanos")));

            // Nodes: three threads and two monitors.
            assertEquals(3, ((List<?>) graph.get("threads")).size());
            assertEquals(2, ((List<?>) graph.get("monitors")).size());
            Map<?, ?> beta = node((List<?>) graph.get("threads"), "name", "beta");
            assertEquals(1L, num(beta.get("blockedCount")), "beta itself was blocked only once");
            assertEquals(3L, num(beta.get("heldCount")), "beta held a monitor that blocked others three times");
            assertEquals(15 * MS, num(beta.get("causedNanos")));
        }
    }

    @Test
    void adjacentTimeWindowsPartitionEventsWithoutOverlapOrGap() throws Exception {
        Path snapshot = writeFixture(dir.resolve("graph.vlxsnap"));
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            // Windows are half-open [from, to), so [0, 50ms) and [50ms, infinity) partition
            // the recording cleanly without double-counting or dropping boundary events.
            long whole = num(get(router, base + "/monitors/graph").get("eventCount"));
            long left = num(get(router, base + "/monitors/graph?from=0&to=" + (50 * MS))
                    .get("eventCount"));
            long right = num(get(router, base + "/monitors/graph?from=" + (50 * MS))
                    .get("eventCount"));
            assertEquals(6, whole);
            assertEquals(4, left);
            assertEquals(2, right);
            assertEquals(whole, left + right);

            // In the first half, lock A blocked threads for 5 + 7 + 3 = 15 ms total; none in the second half.
            Map<String, Object> leftGraph = get(router,
                    base + "/monitors/graph?from=0&to=" + (50 * MS));
            assertEquals(15 * MS, num(edge((List<?>) leftGraph.get("edges"), "held", "beta",
                    "java.lang.Object#100").get("totalDurationNanos")));

            Map<String, Object> rightGraph = get(router,
                    base + "/monitors/graph?from=" + (50 * MS));
            Map<?, ?> rightCounts = (Map<?, ?>) rightGraph.get("edgeCounts");
            assertEquals(1L, num(rightCounts.get("blocked")));
            assertEquals(1L, num(rightCounts.get("waited")));
            assertEquals(1L, num(rightCounts.get("held")));
            // All three threads appear in the second half: beta was blocked once, alpha held the lock,
            // and gamma waited once.
            assertEquals(3, ((List<?>) rightGraph.get("threads")).size());
            assertEquals(1, ((List<?>) rightGraph.get("monitors")).size(),
                    "Both edges in the second half involve lock B; lock A must not appear");
        }
    }

    @Test
    void timeWindowAlsoFiltersEventListAndStats() throws Exception {
        Path snapshot = writeFixture(dir.resolve("graph.vlxsnap"));
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            assertEquals(6L, num(get(router, base + "/monitors/events").get("total")));
            assertEquals(4L, num(get(router, base + "/monitors/events?to=" + (50 * MS))
                    .get("total")));

            Map<String, Object> stats = get(router, base + "/monitors/stats?to=" + (50 * MS));
            assertEquals(4L, num(stats.get("totalEvents")));
            assertEquals(3L, num(stats.get("blockedEvents")));
            assertEquals(1L, num(stats.get("waitedEvents")));
            assertEquals(24 * MS, num(stats.get("totalDurationNanos")));
            assertEquals(Boolean.FALSE, stats.get("wholeRange"));
        }
    }

    @Test
    void reversedTimeWindowReturnsBadRequestInsteadOfEmptyGraph() throws Exception {
        Path snapshot = writeFixture(dir.resolve("graph.vlxsnap"));
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            HttpException e = assertThrows(HttpException.class,
                    () -> get(router, base + "/monitors/graph?from=100&to=50"));
            assertEquals(400, e.status());
            assertTrue(e.getMessage().contains("to") && e.getMessage().contains("from"), e.getMessage());
        }
    }

    @Test
    void snapshotWithoutMonitorEventsReturnsEmptyGraph() throws Exception {
        Path snapshot = dir.resolve("nolocks.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.addThread("main", "main", 1, 0, 0);
        }
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            Map<String, Object> graph = get(router, base + "/monitors/graph");
            assertEquals(0L, num(graph.get("eventCount")));
            assertEquals(0L, num(graph.get("totalEdges")));
            assertTrue(((List<?>) graph.get("edges")).isEmpty());
            // When owner tracking was not recorded, held edges cannot be drawn; report false explicitly
            // rather than implying no thread ever held a monitor.
            assertEquals(Boolean.FALSE, ((Map<?, ?>) graph.get("recorded")).get("owner"));
        }
    }

    // ---------------- Fixture ----------------

    private static Path writeFixture(Path file) throws Exception {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("recording.durationNanos", String.valueOf(100 * MS));
            w.addThread("main", "main", 1000, 0, 0);
            int alpha = w.addThread("alpha", "main", 1001, 0, 0);
            int beta = w.addThread("beta", "main", 1002, 0, 0);
            int gamma = w.addThread("gamma", "main", 1003, 0, 0);
            int objCls = w.internClass("java/lang/Object", null, 16, -1, 0);
            int m = w.internMethod("com/example/Svc", "transfer", "()V", "Svc.java", 0);
            int stack = w.internStack(new int[]{m}, new int[]{3});

            try (SnapshotWriter.MonitorEventWriter mon = w.beginMonitorEvents()) {
                mon.add(10 * MS, VlxFormat.MONITOR_EVENT_BLOCKED, alpha, beta, objCls, 100, 5 * MS, stack);
                mon.add(20 * MS, VlxFormat.MONITOR_EVENT_BLOCKED, alpha, beta, objCls, 100, 7 * MS, stack);
                mon.add(30 * MS, VlxFormat.MONITOR_EVENT_WAITED, alpha, -1, objCls, 200, 9 * MS, stack);
                mon.add(40 * MS, VlxFormat.MONITOR_EVENT_BLOCKED, gamma, beta, objCls, 100, 3 * MS, stack);
                mon.add(60 * MS, VlxFormat.MONITOR_EVENT_BLOCKED, beta, alpha, objCls, 200, 4 * MS, stack);
                mon.add(70 * MS, VlxFormat.MONITOR_EVENT_WAITED, gamma, -1, objCls, 200, 1 * MS, stack);
            }
        }
        return file;
    }

    // ---------------- Helpers ----------------

    private static Router routerFor(SessionManager sessions) {
        Router router = new Router();
        new MonitorsApi(sessions).register(router);
        return router;
    }

    private static Map<?, ?> edge(List<?> edges, String kind, String threadName, String monitor) {
        for (Object raw : edges) {
            Map<?, ?> e = (Map<?, ?>) raw;
            if (kind.equals(e.get("kind")) && threadName.equals(e.get("threadName"))
                    && monitor.equals(e.get("monitorLabel"))) {
                return e;
            }
        }
        throw new AssertionError("Edge not found in graph: " + kind + " " + threadName + " " + monitor);
    }

    private static Map<?, ?> node(List<?> nodes, String key, String value) {
        for (Object raw : nodes) {
            Map<?, ?> n = (Map<?, ?>) raw;
            if (value.equals(n.get(key))) {
                return n;
            }
        }
        throw new AssertionError("Node not found in graph: " + value);
    }

    private static long num(Object value) {
        return ((Number) value).longValue();
    }

    private static Map<String, Object> get(Router router, String path) throws Exception {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
        Router.Handler handler = router.match(request);
        assertNotNull(handler, "No route matched: " + path);
        HttpResponse response = handler.handle(request);
        assertEquals(200, response.status(), path + " should return 200");
        return JsonParser.parseObject(new String(response.body(), StandardCharsets.UTF_8));
    }
}
