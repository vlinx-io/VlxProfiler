package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end deadlock detection test: creates a real three-thread deadlock and verifies that
 * {@code /monitors/stats} detects and reports the cycle accurately.
 *
 * <p>Three daemon threads acquire three monitors in a cycle using a latch so every thread holds
 * its first lock before contending on the second. Once {@link ThreadMXBean} observes the deadlock,
 * the wait-for edges are written into a snapshot file and queried through {@link MonitorsApi}.
 *
 * <p>{@link ThreadMXBean} is used to capture the fixture because the native JVMTI agent currently
 * records contention only on {@code MonitorContendedEntered} (which deadlocked threads never reach)
 * with {@code ownerThreadId = -1}. This test validates the snapshot format and server-side cycle
 * detection end to end.
 *
 * <p>Leaves the generated snapshot at {@code target/deadlock-jmx.vlxsnap} for manual UI inspection.
 */
class MonitorsApiDeadlockTest {

    @Test
    void realDeadlockSnapshotReportsCycleWithParticipatingThreadsAndMonitors() throws Exception {
        Deadlock deadlock = Deadlock.create();
        Path snapshot = Path.of("target", "deadlock-jmx.vlxsnap");
        Files.createDirectories(snapshot.getParent());
        deadlock.writeSnapshot(snapshot);

        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(snapshot.toString());
            Router router = new Router();
            new MonitorsApi(sessions).register(router);
            new ThreadsApi(sessions).register(router);

            Map<String, Object> stats = get(router, "/api/sessions/" + session.id() + "/monitors/stats");
            assertEquals(Boolean.TRUE, stats.get("deadlockDetectable"),
                    "Deadlock should be detectable when owner data is present");

            List<?> deadlocks = (List<?>) stats.get("deadlocks");
            assertEquals(1, deadlocks.size(), "Three threads in one loop should form a single cycle, not three");

            Map<?, ?> cycle = (Map<?, ?>) deadlocks.get(0);
            List<?> links = (List<?>) cycle.get("links");
            assertEquals(deadlock.threadNames().size(), links.size());

            List<String> onCycle = new ArrayList<>();
            for (Object raw : links) {
                Map<?, ?> link = (Map<?, ?>) raw;
                onCycle.add((String) link.get("threadName"));
                // Every link must identify the contended monitor instance and the owner thread being waited on.
                assertNotNull(link.get("monitor"));
                assertTrue(((String) link.get("monitor")).contains("#"),
                        "Monitor label must include instance identity to distinguish locks of the same class: "
                                + link.get("monitor"));
                assertTrue(deadlock.threadNames().contains((String) link.get("waitsForThreadName")),
                        "waitsForThreadName should be another thread on the cycle: " + link.get("waitsForThreadName"));
            }
            assertTrue(onCycle.containsAll(deadlock.threadNames()),
                    "Cycle should contain all three deadlocked threads, got " + onCycle);

            // Event list must also report that owner and monitorIdentity fields are present.
            Map<String, Object> events = get(router, "/api/sessions/" + session.id() + "/monitors/events");
            Map<?, ?> recorded = (Map<?, ?>) events.get("recorded");
            assertEquals(Boolean.TRUE, recorded.get("owner"));
            assertEquals(Boolean.TRUE, recorded.get("monitorIdentity"));

            // Thread list must include all three deadlocked threads.
            Map<String, Object> threads = get(router, "/api/sessions/" + session.id() + "/threads");
            List<?> rows = (List<?>) threads.get("threads");
            List<String> names = new ArrayList<>();
            for (Object row : rows) {
                names.add((String) ((Map<?, ?>) row).get("name"));
            }
            assertTrue(names.containsAll(deadlock.threadNames()), "Thread list is missing cycle threads: " + names);
        }
    }

    private static Map<String, Object> get(Router router, String path) throws Exception {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
        Router.Handler handler = router.match(request);
        assertNotNull(handler, "No route matched: " + path);
        HttpResponse response = handler.handle(request);
        assertEquals(200, response.status(), path + " expected HTTP 200");
        return JsonParser.parseObject(new String(response.body(), StandardCharsets.UTF_8));
    }

    /**
     * Creates a real three-thread deadlock and extracts wait-for edges via {@link ThreadMXBean}.
     *
     * <p>Three daemon threads lock A->B, B->C, and C->A respectively, synchronized by a latch so
     * all three hold their first lock before attempting the second, guaranteeing a deterministic
     * cycle. Daemon threads allow the test JVM to exit cleanly afterward.
     */
    private static final class Deadlock {

        private final List<String> threadNames = new ArrayList<>();
        private final List<long[]> edges = new ArrayList<>();       // {thread tid, owner tid, lock identity}
        private final Map<Long, String> nameByTid = new HashMap<>();
        private final Map<Long, String> lockClassByHash = new HashMap<>();

        static Deadlock create() throws Exception {
            Object a = new Object();
            Object b = new Object();
            Object c = new Object();
            CountDownLatch held = new CountDownLatch(3);
            List<String> names = List.of("deadlock-thread-1", "deadlock-thread-2", "deadlock-thread-3");
            spawn(names.get(0), a, b, held);
            spawn(names.get(1), b, c, held);
            spawn(names.get(2), c, a, held);
            assertTrue(held.await(10, TimeUnit.SECONDS), "All three threads failed to acquire their first lock in time");

            ThreadMXBean bean = ManagementFactory.getThreadMXBean();
            long[] locked = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                locked = bean.findDeadlockedThreads();
                if (locked != null && locked.length == 3) {
                    break;
                }
                Thread.sleep(20);
            }
            assertNotNull(locked, "JVM ThreadMXBean did not detect the expected deadlock");
            assertEquals(3, locked.length);

            Deadlock deadlock = new Deadlock();
            for (ThreadInfo info : bean.getThreadInfo(locked)) {
                LockInfo lock = info.getLockInfo();
                assertNotNull(lock, "Deadlocked thread must be blocked on a lock");
                deadlock.threadNames.add(info.getThreadName());
                deadlock.nameByTid.put(info.getThreadId(), info.getThreadName());
                // identityHashCode provides a per-run lock identity token sufficient to correlate wait edges.
                // Stored in the snapshot's monitorObjectId column, it is not a heap object ID.
                long lockId = Integer.toUnsignedLong(lock.getIdentityHashCode());
                deadlock.lockClassByHash.put(lockId, lock.getClassName());
                deadlock.edges.add(new long[]{info.getThreadId(), info.getLockOwnerId(), lockId});
            }
            return deadlock;
        }

        private static void spawn(String name, Object first, Object second, CountDownLatch held) {
            Thread t = new Thread(() -> {
                synchronized (first) {
                    held.countDown();
                    try {
                        held.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    synchronized (second) {
                        throw new IllegalStateException("Unreachable: deadlock should prevent acquiring second lock");
                    }
                }
            }, name);
            t.setDaemon(true);
            t.start();
        }

        List<String> threadNames() {
            return threadNames;
        }

        /** Writes the deadlock cycle to a snapshot aligning with sections 3.5 and 3.11 of docs/snapshot-format.md. */
        void writeSnapshot(Path path) throws Exception {
            try (SnapshotWriter w = new SnapshotWriter(path)) {
                w.setBaseNanos(0);
                w.setCreatedAtMillis(System.currentTimeMillis());
                w.putMeta("jvm.version", System.getProperty("java.version"));
                w.putMeta("process.name", "MonitorsApiDeadlockTest");
                w.putMeta("recording.durationNanos", String.valueOf(TimeUnit.SECONDS.toNanos(10)));

                Map<Long, Integer> idByTid = new HashMap<>();
                for (long[] edge : edges) {
                    idByTid.computeIfAbsent(edge[0],
                            tid -> w.addThread(nameByTid.get(tid), "main", tid, 0, 0));
                }
                int method = w.internMethod("DeadlockDemo", "grabSecondLock", "()V", "DeadlockDemo.java", 0);
                int stack = w.internStack(new int[]{method}, new int[]{42});

                try (SnapshotWriter.MonitorEventWriter events = w.beginMonitorEvents()) {
                    long since = TimeUnit.SECONDS.toNanos(1);
                    long duration = TimeUnit.SECONDS.toNanos(9);
                    for (long[] edge : edges) {
                        String className = lockClassByHash.get(edge[2]);
                        int classId = w.internClass(className.replace('.', '/'), "bootstrap", 16, -1, 0);
                        events.add(since, VlxFormat.MONITOR_EVENT_BLOCKED,
                                idByTid.get(edge[0]), idByTid.get(edge[1]),
                                classId, edge[2], duration, stack);
                    }
                }
            }
        }
    }
}
