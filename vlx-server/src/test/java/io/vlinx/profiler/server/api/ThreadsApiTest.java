package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import io.vlinx.profiler.snapshot.ThreadTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the thread list and thread state timeline endpoints.
 *
 * <p>Verifies handling of the synthetic virtual-thread overflow bucket: it must be flagged in
 * the thread list ({@code virtualBucket: true}) and excluded from the timeline so it is never
 * rendered as a single long-running thread.
 */
class ThreadsApiTest {

    @TempDir
    Path dir;

    @Test
    void virtualOverflowBucketIsFlaggedInListAndOmittedFromTimeline() throws Exception {
        Path snapshot = dir.resolve("bucket.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("recording.durationNanos", "6000000000");
            w.putMeta("limits.maxVirtualThreads", "100000");
            w.putMeta("threads.virtualOverflowCount", "1520000");
            w.putMeta("sampling.intervalNanos", "10000000");

            int worker = w.addThread("cpu-burner", "main", 4711, 0, 0);
            int bucket = w.addThread("Virtual threads over limit (aggregated)", "virtual", -1, 3_000_000_000L,
                    ThreadTable.FLAG_VIRTUAL | ThreadTable.FLAG_VIRTUAL_BUCKET);

            int method = w.internMethod("Demo", "burn", "()V", "Demo.java", 0);
            int stack = w.internStack(new int[]{method}, new int[]{7});
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                for (int i = 0; i < 100; i++) {
                    cpu.add(i * 10_000_000L, worker, stack, VlxFormat.THREAD_STATE_RUNNABLE, 10_000_000L);
                }
                // Samples attributed to the overflow bucket represent real CPU work across overflowed virtual threads.
                for (int i = 0; i < 50; i++) {
                    cpu.add(3_000_000_000L + i * 10_000_000L, bucket, stack,
                            VlxFormat.THREAD_STATE_RUNNABLE, 10_000_000L);
                }
            }
        }

        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(snapshot.toString());
            Router router = new Router();
            new ThreadsApi(sessions).register(router);
            String base = "/api/sessions/" + session.id();

            Map<String, Object> list = get(router, base + "/threads");
            assertEquals(1520000L, ((Number) list.get("virtualOverflowCount")).longValue());
            assertEquals(1L, ((Number) list.get("virtualBucketThreadId")).longValue());

            List<?> rows = (List<?>) list.get("threads");
            Map<?, ?> bucketRow = row(rows, "Virtual threads over limit (aggregated)");
            assertEquals(Boolean.TRUE, bucketRow.get("virtualBucket"));
            assertEquals(Boolean.TRUE, bucketRow.get("virtual"));
            assertEquals(Boolean.FALSE, row(rows, "cpu-burner").get("virtualBucket"));

            Map<String, Object> timeline = get(router, base + "/threads/timeline");
            assertEquals("cpuSamples", timeline.get("source"), "Timeline should fall back to CPU samples when THREAD_STATES is absent");
            assertEquals(1520000L, ((Number) timeline.get("virtualOverflowCount")).longValue());
            List<?> lines = (List<?>) timeline.get("threads");
            assertEquals(1, lines.size(), "Only real threads should appear in the timeline");
            assertEquals("cpu-burner", ((Map<?, ?>) lines.get(0)).get("name"));
        }
    }

    @Test
    void snapshotWithoutStatesOrSamplesReportsSourceNoneAndUnknownState() throws Exception {
        Path snapshot = dir.resolve("empty.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.addThread("main", "main", 1, 0, 0);
        }

        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(snapshot.toString());
            Router router = new Router();
            new ThreadsApi(sessions).register(router);
            String base = "/api/sessions/" + session.id();

            Map<String, Object> timeline = get(router, base + "/threads/timeline");
            assertEquals("none", timeline.get("source"));
            assertTrue(((List<?>) timeline.get("threads")).isEmpty());

            // Thread list still returns the registered thread with state = -1 (unknown).
            Map<String, Object> list = get(router, base + "/threads");
            Map<?, ?> main = row((List<?>) list.get("threads"), "main");
            assertEquals(-1L, ((Number) main.get("state")).longValue());
            assertEquals(Boolean.FALSE, main.get("virtualBucket"));
        }
    }

    @Test
    void filtersByNameAndThreadKindAndPaginatesConsistently() throws Exception {
        Path snapshot = dir.resolve("filter.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.addThread("http-nio-1", "main", 10, 0, 0);
            w.addThread("http-nio-2", "main", 11, 0, 0);
            w.addThread("VirtualThread-1", "virtual", -1, 0, ThreadTable.FLAG_VIRTUAL);
        }

        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(snapshot.toString());
            Router router = new Router();
            new ThreadsApi(sessions).register(router);
            String base = "/api/sessions/" + session.id();

            assertEquals(3L, ((Number) get(router, base + "/threads").get("total")).longValue());
            assertEquals(2L, ((Number) get(router, base + "/threads?q=http").get("total")).longValue());
            assertEquals(1L, ((Number) get(router, base + "/threads?kind=virtual").get("total")).longValue());
            assertEquals(2L, ((Number) get(router, base + "/threads?kind=platform").get("total")).longValue());

            Map<String, Object> paged = get(router, base + "/threads?limit=1&offset=1");
            assertEquals(3L, ((Number) paged.get("total")).longValue(), "total reflects filtered count before pagination");
            assertEquals(1, ((List<?>) paged.get("threads")).size());
            assertFalse(((List<?>) paged.get("threads")).isEmpty());
        }
    }

    private static Map<?, ?> row(List<?> rows, String name) {
        for (Object raw : rows) {
            Map<?, ?> row = (Map<?, ?>) raw;
            if (name.equals(row.get("name"))) {
                return row;
            }
        }
        throw new AssertionError("Thread not found in list: " + name);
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
