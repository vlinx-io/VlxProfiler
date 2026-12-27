package io.vlinx.profiler.server.api;

import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.ProbeEventCursor;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the two probe comparison views ({@code kind=probe} grouped hot spots and two-level tree).
 *
 * <p>Verifies that invocation count and duration deltas are paired accurately for identical SQL
 * templates, and specifically that filtering resolves probes by name rather than snapshot-local
 * numeric probe IDs.
 */
class CompareProbesApiTest {

    private static final long MS = 1_000_000L;

    @TempDir
    Path dir;

    /**
     * Writes a synthetic snapshot containing HTTP and JDBC probe events.
     *
     * @param jdbcId     snapshot-local ID assigned to the JDBC probe (varied across snapshots)
     * @param sharedCall number of invocations of the shared SQL statement under /orders
     * @param sharedEach duration per SQL invocation
     * @param orderNanos total duration of the /orders HTTP request itself
     */
    private Path writeSnapshot(String name, int jdbcId, int httpId,
                               int sharedCall, long sharedEach, long orderNanos)
            throws IOException {
        Path file = dir.resolve(name);
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("recording.durationNanos", "1000000000");
            w.putMeta("probe." + jdbcId + ".name", "jdbc");
            w.putMeta("probe." + jdbcId + ".displayName", "JDBC");
            w.putMeta("probe." + httpId + ".name", "http");
            w.putMeta("probe." + httpId + ".displayName", "HTTP Server");
            w.putMeta("probe." + httpId + ".split", "true");

            int main = w.addThread("http-nio-1", "main", 100, 0, 0);
            int orders = w.internString("GET /orders/{}");
            int shared = w.internString("select name from users where id = ?");

            try (SnapshotWriter.ProbeEventWriter p = w.beginProbeEvents()) {
                p.add(10 * MS, httpId, main, -1, orderNanos, orders, -1,
                        ProbeEventCursor.FLAG_NO_STACK);
                for (int i = 0; i < sharedCall; i++) {
                    p.add((11 + i) * MS, jdbcId, main, -1, sharedEach, shared, -1,
                            ProbeEventCursor.FLAG_NO_STACK, orders);
                }
            }
        }
        return file;
    }

    /**
     * Classic N+1 regression: 1 query of 10 ms before vs. 10 queries of 1 ms each after.
     * Total duration is unchanged; only invocation count and per-call average reveal the regression.
     */
    @Test
    void comparesInvocationCountAndDurationDeltasForSameSql() throws Exception {
        Path before = writeSnapshot("a.vlxsnap", 0, 1, 1, 10 * MS, 20 * MS);
        Path after = writeSnapshot("b.vlxsnap", 0, 1, 10, 1 * MS, 20 * MS);

        try (SessionManager sessions = new SessionManager()) {
            Session a = sessions.open(before.toString());
            Session b = sessions.open(after.toString());
            Router router = routerFor(sessions);

            Map<String, Object> data = get(router,
                    "/api/compare/hotspots?kind=probe&a=" + a.id() + "&b=" + b.id());
            assertEquals("probe", data.get("kind"));
            assertEquals("nanos", data.get("unit"), "Probe weights measure duration in nanoseconds");

            Map<?, ?> sql = row((List<?>) data.get("groups"),
                    "select name from users where id = ?");
            assertEquals("JDBC", sql.get("probeName"));
            assertEquals("both", sql.get("presence"));
            assertEquals(1L, num(sql, "countBefore"));
            assertEquals(10L, num(sql, "countAfter"));
            assertEquals(9L, num(sql, "countDelta"));
            assertEquals(0L, num(sql, "totalDelta"), "Total duration remained unchanged");
            assertEquals(-9L * MS, num(sql, "avgDelta"), "Average duration dropped by 9 ms because invocation count increased");
        }
    }

    /**
     * Filtering by probe name works even when the JDBC probe has different numeric IDs in the two snapshots.
     */
    @Test
    void filtersByProbeNameInsteadOfSnapshotLocalId() throws Exception {
        Path before = writeSnapshot("c.vlxsnap", 0, 1, 2, 5 * MS, 20 * MS);
        Path after = writeSnapshot("d.vlxsnap", 3, 2, 2, 9 * MS, 20 * MS);

        try (SessionManager sessions = new SessionManager()) {
            Session a = sessions.open(before.toString());
            Session b = sessions.open(after.toString());
            Router router = routerFor(sessions);

            Map<String, Object> data = get(router, "/api/compare/hotspots?kind=probe&probe=jdbc"
                    + "&a=" + a.id() + "&b=" + b.id());
            List<?> groups = (List<?>) data.get("groups");
            assertEquals(1, groups.size(), "Only the JDBC group should remain; HTTP events must be filtered out");
            Map<?, ?> sql = (Map<?, ?>) groups.get(0);
            assertEquals(10L * MS, num(sql, "totalBefore"));
            assertEquals(18L * MS, num(sql, "totalAfter"));
            assertEquals(8L * MS, num(sql, "totalDelta"));
        }
    }

    @Test
    void missingProbeReturnsEmptyWithoutError() throws Exception {
        Path before = writeSnapshot("e.vlxsnap", 0, 1, 2, 5 * MS, 20 * MS);
        Path after = writeSnapshot("f.vlxsnap", 0, 1, 2, 5 * MS, 20 * MS);

        try (SessionManager sessions = new SessionManager()) {
            Session a = sessions.open(before.toString());
            Session b = sessions.open(after.toString());
            Router router = routerFor(sessions);

            // Neither snapshot recorded a redis probe; missing probes on one or both sides should not throw
            Map<String, Object> data = get(router, "/api/compare/hotspots?kind=probe&probe=redis"
                    + "&a=" + a.id() + "&b=" + b.id());
            assertEquals(0L, num(data, "total"));
            assertTrue(((List<?>) data.get("groups")).isEmpty());
        }
    }

    @Test
    void splitFilterComparesOnlyCallsUnderEndpoint() throws Exception {
        Path before = writeSnapshot("g.vlxsnap", 0, 1, 2, 5 * MS, 20 * MS);
        Path after = writeSnapshot("h.vlxsnap", 0, 1, 2, 5 * MS, 20 * MS);

        try (SessionManager sessions = new SessionManager()) {
            Session a = sessions.open(before.toString());
            Session b = sessions.open(after.toString());
            Router router = routerFor(sessions);

            Map<String, Object> data = get(router,
                    "/api/compare/hotspots?kind=probe&split=GET%20/orders/%7B%7D"
                            + "&a=" + a.id() + "&b=" + b.id());
            assertEquals("GET /orders/{}", data.get("split"));
            List<?> groups = (List<?>) data.get("groups");
            assertEquals(1, groups.size(), "Outer endpoint event itself has no parent split and is excluded");
            assertEquals("select name from users where id = ?",
                    ((Map<?, ?>) groups.get(0)).get("payload"));
        }
    }

    @Test
    void twoLevelTreeSeparatesEndpointAndNestedSql() throws Exception {
        Path before = writeSnapshot("i.vlxsnap", 0, 1, 2, 5 * MS, 20 * MS);
        Path after = writeSnapshot("j.vlxsnap", 0, 1, 2, 15 * MS, 50 * MS);

        try (SessionManager sessions = new SessionManager()) {
            Session a = sessions.open(before.toString());
            Session b = sessions.open(after.toString());
            Router router = routerFor(sessions);

            Map<String, Object> data = get(router,
                    "/api/compare/tree?kind=probe&a=" + a.id() + "&b=" + b.id());
            assertEquals("probe", data.get("kind"));
            assertEquals(Boolean.TRUE, data.get("hasSplitsBefore"));
            assertEquals(20L * MS, num(data, "totalBefore"));
            assertEquals(50L * MS, num(data, "totalAfter"));

            List<?> nodes = (List<?>) data.get("nodes");
            Map<?, ?> split = row(nodes, "GET /orders/{}");
            assertEquals(-1L, num(split, "parent"), "Split endpoint is a root node with parent -1");
            assertEquals(30L * MS, num(split, "totalDelta"), "Outer request regressed by 30 ms");
            assertEquals(20L * MS,
                    num(split, "nestedNanosAfter") - num(split, "nestedNanosBefore"),
                    "20 ms of the regression came from nested SQL calls");

            Map<?, ?> sql = row(nodes, "select name from users where id = ?");
            assertEquals(num(split, "id"), num(sql, "parent"), "SQL node is nested under the endpoint node");
            assertEquals(20L * MS, num(sql, "totalDelta"));
        }
    }

    @Test
    void invalidKindReportsSupportedValues() throws Exception {
        Path file = writeSnapshot("k.vlxsnap", 0, 1, 1, 5 * MS, 20 * MS);
        try (SessionManager sessions = new SessionManager()) {
            Session a = sessions.open(file.toString());
            Router router = routerFor(sessions);

            HttpException bad = assertThrows(HttpException.class, () -> handle(router,
                    "/api/compare/hotspots?kind=probes&a=" + a.id() + "&b=" + a.id()));
            assertEquals(400, bad.status());
            assertTrue(bad.getMessage().contains("probe"), bad.getMessage());
        }
    }

    // ---------------- Test helpers ----------------

    private Router routerFor(SessionManager sessions) {
        Router router = new Router();
        new CompareApi(sessions).register(router);
        return router;
    }

    private static long num(Map<?, ?> row, String key) {
        Object v = row.get(key);
        assertNotNull(v, "Row is missing field " + key);
        return ((Number) v).longValue();
    }

    /** Matches grouped hot spot rows by payload and tree nodes by name. */
    private static Map<?, ?> row(List<?> rows, String name) {
        for (Object raw : rows) {
            Map<?, ?> row = (Map<?, ?>) raw;
            if (name.equals(row.get("payload")) || name.equals(row.get("name"))) {
                return row;
            }
        }
        throw new AssertionError("Entry not found in result: " + name);
    }

    private static HttpResponse handle(Router router, String path) throws Exception {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
        Router.Handler handler = router.match(request);
        assertNotNull(handler, "No route matched: " + path);
        return handler.handle(request);
    }

    private static Map<String, Object> get(Router router, String path) throws Exception {
        HttpResponse response = handle(router, path);
        assertEquals(200, response.status(), path + " should return 200");
        return JsonParser.parseObject(new String(response.body(), StandardCharsets.UTF_8));
    }
}
