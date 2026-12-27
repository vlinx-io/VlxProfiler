package io.vlinx.profiler.server.api;

import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for thread dump stack grouping, lock ownership metadata, and two-dump diffing.
 *
 * <p>Assertions verify the exact hand-calculated counts and stack transitions produced by
 * {@link TestSnapshotFactory#writeThreadDumpSnapshot(Path)}.
 */
class ThreadDumpsApiTest {

    @TempDir
    Path dir;

    @Test
    void groupsThreadsWithIdenticalStacksAndMatchesCounts() throws Exception {
        Path snapshot = TestSnapshotFactory.writeThreadDumpSnapshot(dir.resolve("dump.vlxsnap"));
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            Map<String, Object> list = get(router, base + "/threads/dumps");
            assertEquals(2L, num(list.get("count")));
            List<?> dumps = (List<?>) list.get("dumps");
            Map<?, ?> first = (Map<?, ?>) dumps.get(0);
            String firstLabel = (String) first.get("label");
            assertNotNull(firstLabel);
            assertFalse(firstLabel.isBlank());
            assertEquals(6L, num(first.get("threadCount")));
            assertEquals(4L, num(first.get("groupCount")), "Six threads parked across four distinct stacks");
            assertEquals(7L, num(first.get("liveVirtualThreads")));
            assertEquals(Boolean.TRUE, first.get("hasLocks"));

            Map<String, Object> one = get(router, base + "/threads/dumps/0");
            assertEquals(firstLabel, one.get("label"));
            List<?> groups = (List<?>) one.get("groups");
            assertEquals(4, groups.size());
            // Largest group comes first: three pool threads sharing the exact same stack.
            Map<?, ?> biggest = (Map<?, ?>) groups.get(0);
            assertEquals(3L, num(biggest.get("count")));
            assertEquals("com.example.util.Json.parse", biggest.get("stackTop"));
            assertEquals(List.of("com.example.util.Json.parse", "com.example.Service.handle",
                    "com.example.App.main"), biggest.get("frames"));
            assertEquals(Boolean.FALSE, biggest.get("threadsTruncated"));
            List<?> members = (List<?>) biggest.get("threads");
            assertEquals(3, members.size());
            assertEquals("pool-1", ((Map<?, ?>) members.get(0)).get("name"));
        }
    }

    @Test
    void exposesHeldMonitorsAndContendedWaitOwners() throws Exception {
        Path snapshot = TestSnapshotFactory.writeThreadDumpSnapshot(dir.resolve("dump.vlxsnap"));
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            Map<String, Object> one = get(router, base + "/threads/dumps/0");
            Map<?, ?> main = findThread(one, "main");
            List<?> held = (List<?>) main.get("held");
            assertEquals(1, held.size());
            assertEquals("java.util.ArrayList#3", ((Map<?, ?>) held.get(0)).get("monitor"));

            Map<?, ?> worker = findThread(one, "worker-1");
            assertEquals("java.util.ArrayList#3", worker.get("waitMonitor"));
            assertEquals("main", worker.get("waitOwnerThreadName"));
            // Threads not waiting on a monitor must omit waitMonitor fields rather than emitting 0/-1.
            assertFalse(main.containsKey("waitMonitor"));
        }
    }

    @Test
    void diffReportsAddedRemovedAndChangedThreadsAccurately() throws Exception {
        Path snapshot = TestSnapshotFactory.writeThreadDumpSnapshot(dir.resolve("dump.vlxsnap"));
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            Map<String, Object> dump0 = get(router, base + "/threads/dumps/0");
            Map<String, Object> dump1 = get(router, base + "/threads/dumps/1");
            Map<String, Object> diff = get(router, base + "/threads/dumps/diff?a=0&b=1");
            Map<?, ?> counts = (Map<?, ?>) diff.get("counts");
            assertEquals(1L, num(counts.get("added")));
            assertEquals(1L, num(counts.get("removed")));
            assertEquals(1L, num(counts.get("changed")));
            assertEquals(4L, num(counts.get("same")));

            String addedName = (String) ((Map<?, ?>) ((List<?>) diff.get("added")).get(0)).get("name");
            String removedName = (String) ((Map<?, ?>) ((List<?>) diff.get("removed")).get(0)).get("name");
            assertFalse(addedName.isBlank());
            assertFalse(removedName.isBlank());
            assertNotEquals(addedName, removedName);
            assertTrue(hasThread(dump1, addedName) && !hasThread(dump0, addedName));
            assertTrue(hasThread(dump0, removedName) && !hasThread(dump1, removedName));

            Map<?, ?> changed = (Map<?, ?>) ((List<?>) diff.get("changed")).get(0);
            assertEquals("worker-1", changed.get("name"));
            assertEquals("com.example.Repo.query", changed.get("fromStackTop"));
            assertEquals("com.example.util.Json.parse", changed.get("toStackTop"));

            // Platform-only diffs report live virtual thread counts on both sides explicitly.
            Map<?, ?> virtual = (Map<?, ?>) diff.get("virtualThreads");
            assertEquals(7L, num(virtual.get("liveAtA")));
            assertEquals(9L, num(virtual.get("liveAtB")));
        }
    }

    @Test
    void reverseDiffSwapsAddedAndRemovedThreads() throws Exception {
        Path snapshot = TestSnapshotFactory.writeThreadDumpSnapshot(dir.resolve("dump.vlxsnap"));
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            // Swapping dumps a and b must swap added and removed threads symmetrically.
            Map<String, Object> forward = get(router, base + "/threads/dumps/diff?a=0&b=1");
            Map<String, Object> reverse = get(router, base + "/threads/dumps/diff?a=1&b=0");
            Map<?, ?> counts = (Map<?, ?>) reverse.get("counts");
            assertEquals(1L, num(counts.get("added")));
            assertEquals(1L, num(counts.get("removed")));

            String forwardAdded = (String) ((Map<?, ?>) ((List<?>) forward.get("added")).get(0)).get("name");
            String forwardRemoved = (String) ((Map<?, ?>) ((List<?>) forward.get("removed")).get(0)).get("name");
            assertEquals(forwardRemoved, ((Map<?, ?>) ((List<?>) reverse.get("added")).get(0)).get("name"));
            assertEquals(forwardAdded, ((Map<?, ?>) ((List<?>) reverse.get("removed")).get(0)).get("name"));
        }
    }

    @Test
    void snapshotWithoutThreadDumpsReturnsEmptyListAnd404OnIndexLookup() throws Exception {
        Path snapshot = TestSnapshotFactory.writeCpuSnapshot(dir.resolve("cpu.vlxsnap"));
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            Map<String, Object> list = get(router, base + "/threads/dumps");
            assertEquals(0L, num(list.get("count")));
            assertTrue(((List<?>) list.get("dumps")).isEmpty());

            // Requesting a non-existent dump index returns 404 with the total dump count.
            HttpException e = assertThrows(HttpException.class,
                    () -> get(router, base + "/threads/dumps/0"));
            assertEquals(404, e.status());
            assertTrue(e.getMessage().contains("total: 0"), e.getMessage());
        }
    }

    @Test
    void threadsWithoutJavaFramesFormTheirOwnGroup() throws Exception {
        Path snapshot = dir.resolve("native.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            int m = w.internMethod("Demo", "run", "()V", "Demo.java", 0);
            int stack = w.internStack(new int[]{m}, new int[]{0});
            w.addThread("with-stack", "main", 1, 0, 0);
            w.addThread("native-only-1", "main", 2, 0, 0);
            w.addThread("native-only-2", "main", 3, 0, 0);
            try (SnapshotWriter.ThreadDumpWriter d = w.beginThreadDumps()) {
                d.beginDump(0, w.internString("single-dump"), 0, 0);
                d.addEntry(0, stack, 0, 0, 0, -1, -1, null, null);
                d.addEntry(1, -1, 0, 0, 0, -1, -1, null, null);
                d.addEntry(2, -1, 0, 0, 0, -1, -1, null, null);
                d.endDump();
            }
        }
        try (SessionManager sessions = new SessionManager()) {
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + sessions.open(snapshot.toString()).id();

            Map<String, Object> one = get(router, base + "/threads/dumps/0");
            List<?> groups = (List<?>) one.get("groups");
            assertEquals(2, groups.size());
            Map<?, ?> nativeGroup = (Map<?, ?>) groups.get(0);
            assertEquals(2L, num(nativeGroup.get("count")));
            assertEquals("", nativeGroup.get("stackTop"), "Stackless native group must report an empty stackTop");
            assertTrue(((List<?>) nativeGroup.get("frames")).isEmpty());
        }
    }

    // ---------------- Helpers ----------------

    private static Router routerFor(SessionManager sessions) {
        Router router = new Router();
        new ThreadDumpsApi(sessions).register(router);
        return router;
    }

    private static boolean hasThread(Map<String, Object> dump, String name) {
        for (Object rawGroup : (List<?>) dump.get("groups")) {
            for (Object rawThread : (List<?>) ((Map<?, ?>) rawGroup).get("threads")) {
                if (name.equals(((Map<?, ?>) rawThread).get("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<?, ?> findThread(Map<String, Object> dump, String name) {
        for (Object rawGroup : (List<?>) dump.get("groups")) {
            for (Object rawThread : (List<?>) ((Map<?, ?>) rawGroup).get("threads")) {
                Map<?, ?> thread = (Map<?, ?>) rawThread;
                if (name.equals(thread.get("name"))) {
                    return thread;
                }
            }
        }
        throw new AssertionError("Thread not found in dump: " + name);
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
