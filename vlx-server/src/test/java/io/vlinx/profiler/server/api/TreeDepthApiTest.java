package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.protocol.WireFormat;
import io.vlinx.profiler.protocol.WireReader;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for Call Tree pruning parameters {@code depth} and {@code minPercent}.
 *
 * <p>Verifies both pruning effectiveness and boundary validation against a four-level call chain:
 * <pre>
 *   main            total = 100ms
 *     +-- handle    total = 100ms
 *          +-- query total =  90ms
 *          |    +-- read  total = 90ms
 *          +-- log   total =  10ms
 * </pre>
 */
class TreeDepthApiTest {

    private static final long MS = 1_000_000L;

    @TempDir
    Path dir;

    private Path writeSnapshot() throws Exception {
        Path file = dir.resolve("chain.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("recording.durationNanos", "1000000000");
            int main = w.internMethod("com/example/App", "main", "()V", "App.java", 0);
            int handle = w.internMethod("com/example/Service", "handle", "()V", "Service.java", 0);
            int query = w.internMethod("com/example/Repo", "query", "()V", "Repo.java", 0);
            int read = w.internMethod("java/net/Socket", "read", "()I", "Socket.java", 0);
            int log = w.internMethod("com/example/Audit", "log", "()V", "Audit.java", 0);
            w.addThread("main", "main", 1, 0, 0);
            int deep = w.internStack(new int[]{read, query, handle, main}, null);
            int shallow = w.internStack(new int[]{log, handle, main}, null);
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                cpu.add(10 * MS, 0, deep, VlxFormat.THREAD_STATE_RUNNABLE, 90 * MS);
                cpu.add(20 * MS, 0, shallow, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
            }
        }
        return file;
    }

    @Test
    void depthExpandsOnlyUpToRequestedLevel() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/cpu/tree";

            assertEquals(List.of("com.example.App.main"), names(get(router, base + "?depth=1")),
                    "Depth 1 includes only the root");
            assertEquals(List.of("com.example.App.main", "com.example.Service.handle"),
                    names(get(router, base + "?depth=2")));
            assertEquals(4, names(get(router, base + "?depth=3")).size(),
                    "Depth 3 includes both children of handle plus the two ancestor levels");
            assertEquals(5, names(get(router, base + "?depth=4")).size());
            assertEquals(5, names(get(router, base + "?depth=99")).size(),
                    "Depth greater than tree height returns the full tree without error");
        }
    }

    @Test
    void omittedOrZeroDepthMeansUnlimited() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/cpu/tree";

            assertEquals(5, names(get(router, base)).size());
            assertEquals(5, names(get(router, base + "?depth=0")).size());
        }
    }

    @Test
    void minPercentPrunesBranchesBelowThreshold() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/cpu/tree";

            // Audit.log accounts for 10% and must be pruned when minPercent = 15.
            List<String> pruned = names(get(router, base + "?minPercent=15"));
            assertEquals(4, pruned.size(), "Remaining nodes: " + pruned);
            assertTrue(pruned.contains("com.example.Repo.query"), "90% branch must remain: " + pruned);
            assertTrue(pruned.stream().noneMatch(n -> n.contains("Audit.log")), "10% branch must be pruned");

            // Lowering threshold to 5% retains both branches.
            assertEquals(5, names(get(router, base + "?minPercent=5")).size());
        }
    }

    @Test
    void stricterOfMinWeightAndMinPercentTakesEffect() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/cpu/tree";

            // Loose minWeight (1ms) with strict minPercent (15% = 15ms) applies the stricter threshold.
            assertEquals(4, names(get(router,
                    base + "?minWeight=" + MS + "&minPercent=15")).size());
            // Strict minWeight (15ms) with loose minPercent (1%) also applies the stricter threshold.
            assertEquals(4, names(get(router,
                    base + "?minWeight=" + (15 * MS) + "&minPercent=1")).size());
        }
    }

    @Test
    void invalidParametersThrowHttpExceptionRatherThanSilentlyIgnoring() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/cpu/tree";

            assertThrows(HttpException.class, () -> get(router, base + "?depth=-1"));
            assertThrows(HttpException.class, () -> get(router, base + "?minPercent=101"));
            assertThrows(HttpException.class, () -> get(router, base + "?minPercent=abc"));
        }
    }

    @Test
    void binaryFormatProducesIdenticalPrunedTreeAsJson() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            String path = "/api/sessions/" + session.id() + "/cpu/tree?depth=2&format=binary";

            List<String> jsonNames = names(get(router,
                    "/api/sessions/" + session.id() + "/cpu/tree?depth=2"));

            HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
            Router.Handler handler = router.match(request);
            assertNotNull(handler);
            HttpResponse response = handler.handle(request);
            assertEquals(200, response.status());
            assertEquals(WireFormat.CONTENT_TYPE, response.headers().get("Content-Type"));

            // Both formats share walkNodes, so pruning must produce identical node sequences.
            WireReader wire = new WireReader(response.body());
            String[] pool = wire.strings(WireFormat.SEC_STRINGS);
            long[] nameCol = wire.column(WireFormat.SEC_NODE_NAME);
            assertEquals(jsonNames.size(), nameCol.length, "Node counts must match");
            for (int i = 0; i < nameCol.length; i++) {
                assertEquals(jsonNames.get(i), pool[(int) nameCol[i]], "Node at index " + i);
            }
        }
    }

    private Router routerFor(SessionManager sessions) {
        Router router = new Router();
        new CpuApi(sessions).register(router);
        return router;
    }

    private static List<String> names(Map<String, Object> body) {
        List<?> nodes = (List<?>) body.get("nodes");
        return nodes.stream().map(n -> (String) ((Map<?, ?>) n).get("name")).toList();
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
