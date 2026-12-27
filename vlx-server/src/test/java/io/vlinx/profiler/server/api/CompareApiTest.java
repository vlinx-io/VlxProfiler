package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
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
 * Tests for the four snapshot comparison endpoints.
 *
 * <p>Verifies three core behaviors: single-sided branches are marked accurately, telemetries can
 * compare three snapshots in one request, and missing or incomplete parameters produce clear
 * validation messages.
 */
class CompareApiTest {

    private static final long MS = 1_000_000L;

    @TempDir
    Path dir;

    /**
     * Writes a minimal synthetic snapshot.
     *
     * @param queryWeight weight of the query stack, or 0 to omit it
     * @param parseWeight weight of the parse stack, or 0 to omit it
     * @param threadPeak  final value of the thread count telemetry channel
     */
    private Path writeSnapshot(String name, long queryWeight, long parseWeight, long threadPeak)
            throws IOException {
        Path file = dir.resolve(name);
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            int main = w.internMethod("com/example/App", "main", "()V", "App.java", 0);
            int handle = w.internMethod("com/example/Service", "handle", "()V", "Service.java", 0);
            int query = w.internMethod("com/example/Repo", "query", "()V", "Repo.java", 0);
            int parse = w.internMethod("com/example/util/Json", "parse", "()V", "Json.java", 0);
            w.addThread("main", "main", 1, 0, 0);
            int s1 = w.internStack(new int[]{query, handle, main}, null);
            int s2 = w.internStack(new int[]{parse, handle, main}, null);
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                if (queryWeight > 0) {
                    cpu.add(10 * MS, 0, s1, VlxFormat.THREAD_STATE_RUNNABLE, queryWeight);
                }
                if (parseWeight > 0) {
                    cpu.add(20 * MS, 0, s2, VlxFormat.THREAD_STATE_RUNNABLE, parseWeight);
                }
            }
            try (SnapshotWriter.TelemetryWriter t = w.beginTelemetry()) {
                t.add(VlxFormat.TELEMETRY_THREAD_COUNT, 0, threadPeak - 2);
                t.add(VlxFormat.TELEMETRY_THREAD_COUNT, 1_000_000_000L, threadPeak);
            }
        }
        return file;
    }

    private Router routerFor(SessionManager sessions) {
        Router router = new Router();
        new CompareApi(sessions).register(router);
        return router;
    }

    @Test
    void hotSpotComparisonDetectsRegressionsAndRemovals() throws Exception {
        Path before = writeSnapshot("a.vlxsnap", 10 * MS, 8 * MS, 5);
        Path after = writeSnapshot("b.vlxsnap", 30 * MS, 0, 7);

        try (SessionManager sessions = new SessionManager()) {
            Session a = sessions.open(before.toString());
            Session b = sessions.open(after.toString());
            Router router = routerFor(sessions);

            Map<String, Object> body = get(router,
                    "/api/compare/hotspots?a=" + a.id() + "&b=" + b.id());
            assertEquals("nanos", body.get("unit"));

            List<?> rows = (List<?>) body.get("hotspots");
            Map<?, ?> query = row(rows, "com.example.Repo.query()");
            assertEquals(10L * MS, num(query, "selfBefore"));
            assertEquals(30L * MS, num(query, "selfAfter"));
            assertEquals(20L * MS, num(query, "selfDelta"));
            assertEquals("both", query.get("presence"));
            assertEquals("com.example.Repo", query.get("cls"), "Class name should accompany normalized method label");

            Map<?, ?> parse = row(rows, "com.example.util.Json.parse()");
            assertEquals("beforeOnly", parse.get("presence"), "Absent from the second snapshot");
            assertEquals(-8L * MS, num(parse, "selfDelta"));

            // Largest absolute delta appears first
            assertEquals("com.example.Repo.query()", ((Map<?, ?>) rows.get(0)).get("name"));
        }
    }

    @Test
    void diffTreeMarksSingleSidedBranches() throws Exception {
        Path before = writeSnapshot("t-a.vlxsnap", 10 * MS, 8 * MS, 5);
        Path after = writeSnapshot("t-b.vlxsnap", 10 * MS, 0, 5);

        try (SessionManager sessions = new SessionManager()) {
            Session a = sessions.open(before.toString());
            Session b = sessions.open(after.toString());
            Router router = routerFor(sessions);

            Map<String, Object> body = get(router,
                    "/api/compare/tree?a=" + a.id() + "&b=" + b.id());
            assertEquals(Boolean.FALSE, body.get("truncated"));
            List<?> nodes = (List<?>) body.get("nodes");

            Map<?, ?> parse = row(nodes, "com.example.util.Json.parse()");
            assertEquals("beforeOnly", parse.get("presence"));
            assertEquals(-8L * MS, num(parse, "totalDelta"));

            assertEquals("both", row(nodes, "com.example.Repo.query()").get("presence"));

            // Parents always precede children so the frontend can build the tree in a single pass
            int handleIndex = indexOf(nodes, "com.example.Service.handle()");
            int parseIndex = indexOf(nodes, "com.example.util.Json.parse()");
            assertTrue(handleIndex < parseIndex, "Parent node must precede child node");
            assertEquals((long) handleIndex, num(parse, "parent"));
        }
    }

    @Test
    void telemetryComparisonSupportsThreeSnapshots() throws Exception {
        Path v1 = writeSnapshot("v1.vlxsnap", 10 * MS, 0, 5);
        Path v2 = writeSnapshot("v2.vlxsnap", 10 * MS, 0, 9);
        Path v3 = writeSnapshot("v3.vlxsnap", 10 * MS, 0, 21);

        try (SessionManager sessions = new SessionManager()) {
            Session a = sessions.open(v1.toString());
            Session b = sessions.open(v2.toString());
            Session c = sessions.open(v3.toString());
            Router router = routerFor(sessions);

            Map<String, Object> body = get(router, "/api/compare/telemetry?ids="
                    + a.id() + "," + b.id() + "," + c.id() + "&measure=last");
            assertEquals("last", body.get("measure"));
            assertEquals(3, ((List<?>) body.get("snapshots")).size(),
                    "Should report one entry per compared snapshot");

            List<?> channels = (List<?>) body.get("channels");
            Map<?, ?> threads = row(channels, "Threads");
            List<?> stats = (List<?>) threads.get("stats");
            assertEquals(3, stats.size());
            assertEquals(5L, num((Map<?, ?>) stats.get(0), "last"));
            assertEquals(9L, num((Map<?, ?>) stats.get(1), "last"));
            assertEquals(21L, num((Map<?, ?>) stats.get(2), "last"));
            assertEquals(Boolean.TRUE, ((Map<?, ?>) stats.get(0)).get("present"));
        }
    }

    @Test
    void missingOrInsufficientParametersReturnHelpfulErrors() throws Exception {
        Path v1 = writeSnapshot("e1.vlxsnap", 10 * MS, 0, 5);

        try (SessionManager sessions = new SessionManager()) {
            Session a = sessions.open(v1.toString());
            Router router = routerFor(sessions);

            HttpException noB = assertThrows(HttpException.class,
                    () -> handle(router, "/api/compare/hotspots?a=" + a.id()));
            assertEquals(400, noB.status());
            assertTrue(noB.getMessage().contains("'a' is the baseline"), noB.getMessage());

            HttpException onlyOne = assertThrows(HttpException.class,
                    () -> handle(router, "/api/compare/telemetry?ids=" + a.id()));
            assertEquals(400, onlyOne.status());
            assertTrue(onlyOne.getMessage().contains("At least two"), onlyOne.getMessage());

            // Snapshots without heap data must report missing heap data rather than returning an empty table
            HttpException noHeap = assertThrows(HttpException.class,
                    () -> handle(router, "/api/compare/objects?a=" + a.id() + "&b=" + a.id()));
            assertEquals(400, noHeap.status());
            assertTrue(noHeap.getMessage().contains("heap=true"), noHeap.getMessage());
        }
    }

    // ---------------- Test helpers ----------------

    private static long num(Map<?, ?> row, String key) {
        Object v = row.get(key);
        assertNotNull(v, "Row is missing field " + key);
        return ((Number) v).longValue();
    }

    private static Map<?, ?> row(List<?> rows, String name) {
        for (Object raw : rows) {
            Map<?, ?> row = (Map<?, ?>) raw;
            if (name.equals(row.get("name"))) {
                return row;
            }
        }
        throw new AssertionError("Entry not found in result: " + name);
    }

    private static int indexOf(List<?> rows, String name) {
        for (int i = 0; i < rows.size(); i++) {
            if (name.equals(((Map<?, ?>) rows.get(i)).get("name"))) {
                return i;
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
