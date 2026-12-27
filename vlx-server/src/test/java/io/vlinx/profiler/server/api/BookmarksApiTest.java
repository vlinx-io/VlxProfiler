package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.BookmarkCursor;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end bookmark coverage: writing into a snapshot, reading via cursor, and serving over HTTP.
 *
 * <p>Previously the native agent wrote section 17 while the Java reader had only a section ID
 * constant with no cursor or HTTP endpoint, leaving trigger-generated bookmarks invisible.
 * Both snapshot round-tripping and REST serialization are verified here.
 */
class BookmarksApiTest {

    private static final long MS = 1_000_000L;

    @TempDir
    Path dir;

    private Path writeSnapshot(String name, boolean withBookmarks) throws IOException {
        Path file = dir.resolve(name);
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            int main = w.internMethod("com/example/App", "main", "()V", "App.java", 0);
            w.addThread("main", "main", 1, 0, 0);
            int stack = w.internStack(new int[]{main}, null);
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                cpu.add(10 * MS, 0, stack, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
            }
            if (withBookmarks) {
                try (SnapshotWriter.BookmarkWriter marks = w.beginBookmarks()) {
                    marks.add(500 * MS, "Warmup completed", 0x4caf6d, 0);
                    // Dashed flag distinguishes automatic trigger bookmarks from manual bookmarks
                    marks.add(1500 * MS, "Trigger: heap usage above threshold", 0xe05c5c, BookmarkCursor.FLAG_DASHED);
                }
            }
        }
        return file;
    }

    @Test
    void writtenBookmarksCanBeReadBack() throws Exception {
        Path file = writeSnapshot("marks.vlxsnap", true);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            BookmarkCursor marks = reader.bookmarks();
            assertEquals(2, marks.count());

            assertTrue(marks.next());
            assertEquals(500 * MS, marks.timeNanos());
            assertEquals("Warmup completed", marks.name());
            assertEquals(0x4caf6d, marks.color());
            assertEquals("#4caf6d", marks.colorHex());
            assertFalse(marks.isDashed());

            assertTrue(marks.next());
            assertEquals(1500 * MS, marks.timeNanos(), "Timestamps are absolute, not delta-encoded");
            assertEquals("Trigger: heap usage above threshold", marks.name());
            assertTrue(marks.isDashed());

            assertFalse(marks.next());
        }
    }

    @Test
    void snapshotWithoutBookmarksReturnsEmptyList() throws Exception {
        Path file = writeSnapshot("plain.vlxsnap", false);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            assertEquals(0, reader.bookmarks().count(),
                    "Snapshots without bookmarks are normal and must not fail to open");
        }
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(file.toString());
            Map<String, Object> body = get(routerFor(sessions),
                    "/api/sessions/" + session.id() + "/bookmarks");
            assertEquals(0L, ((Number) body.get("count")).longValue());
            assertTrue(((List<?>) body.get("bookmarks")).isEmpty());
        }
    }

    @Test
    void endpointReturnsBookmarksInChronologicalOrderWithCssColors() throws Exception {
        Path file = writeSnapshot("api.vlxsnap", true);
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(file.toString());
            Router router = routerFor(sessions);

            Map<String, Object> body = get(router, "/api/sessions/" + session.id() + "/bookmarks");
            assertEquals(2L, ((Number) body.get("count")).longValue());
            List<?> marks = (List<?>) body.get("bookmarks");

            Map<?, ?> first = (Map<?, ?>) marks.get(0);
            assertEquals("Warmup completed", first.get("name"));
            assertEquals(500L * MS, ((Number) first.get("timeNanos")).longValue());
            assertEquals("#4caf6d", first.get("color"), "Color should be formatted for direct CSS use");
            assertEquals(Boolean.FALSE, first.get("dashed"));

            Map<?, ?> second = (Map<?, ?>) marks.get(1);
            assertEquals("Trigger: heap usage above threshold", second.get("name"));
            assertEquals(Boolean.TRUE, second.get("dashed"));
        }
    }

    @Test
    void sessionDetailReportsBookmarkAvailabilityAndCount() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session with = sessions.open(writeSnapshot("d-with.vlxsnap", true).toString());
            Session without = sessions.open(writeSnapshot("d-without.vlxsnap", false).toString());
            Router router = routerFor(sessions);

            Map<String, Object> a = get(router, "/api/sessions/" + with.id());
            assertEquals(Boolean.TRUE, ((Map<?, ?>) a.get("available")).get("bookmarks"));
            assertEquals(2L, ((Number) ((Map<?, ?>) a.get("counts")).get("bookmarks")).longValue());

            Map<String, Object> b = get(router, "/api/sessions/" + without.id());
            assertEquals(Boolean.FALSE, ((Map<?, ?>) b.get("available")).get("bookmarks"),
                    "Bookmark toggle should report unavailable when no bookmarks exist");
        }
    }

    private Router routerFor(SessionManager sessions) {
        Router router = new Router();
        new SessionApi(sessions).register(router);
        return router;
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
