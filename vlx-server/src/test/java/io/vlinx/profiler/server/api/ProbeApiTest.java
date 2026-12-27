package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.ProbeCallTree;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Probes API tests: probe list, event list, payload-grouped hot spots, splits, backtraces,
 * and per-event stack traces.
 *
 * <p>Focuses on two error-prone invariants: repeated executions of the same SQL template must
 * collapse into a single hot-spot group, and stackless events must report an empty stack rather
 * than accidentally pointing to stack tree node 0 (an unrelated real stack frame).
 */
class ProbeApiTest {

    private static final long MS = 1_000_000L;

    @TempDir
    Path dir;

    /**
     * Builds a snapshot with split probes: two HTTP endpoints and three SQL statements, one of
     * which is shared across both endpoints.
     *
     * <p>The shared SQL query verifies per-split isolation: without split filtering it collapses
     * into one row, whereas filtering by split attributes each endpoint's executions separately.
     *
     * <p>Call counts and per-call durations are inverted across the two endpoints:
     * {@code /reports/top} runs 2 times at 50 ms each (100 ms total), while {@code /orders/{}}
     * runs 10 times at 12 ms each (120 ms total), so sorting by average vs. total yields different leaders.
     */
    private Path writeSplitSnapshot() throws Exception {
        Path snapshot = dir.resolve("split.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("recording.durationNanos", "1000000000");
            w.putMeta("probe.0.name", "jdbc");
            w.putMeta("probe.0.displayName", "JDBC");
            w.putMeta("probe.1.name", "http");
            w.putMeta("probe.1.displayName", "HTTP Server");
            w.putMeta("probe.1.split", "true");

            int main = w.addThread("http-nio-1", "main", 100, 0, 0);
            int report = w.internString("GET /reports/top");
            int orders = w.internString("GET /orders/{}");
            int heavy = w.internString("select count(*) from orders");
            int light = w.internString("select amount from orders where id = ?");
            int shared = w.internString("select name from users where id = ?");

            try (SnapshotWriter.ProbeEventWriter p = w.beginProbeEvents()) {
                // /reports/top: called twice, each issuing one heavy query and one shared query.
                for (int i = 0; i < 2; i++) {
                    p.add((10 + i) * MS, 0, main, -1, 40 * MS, heavy, -1,
                            ProbeEventCursor.FLAG_NO_STACK, report);
                    p.add((11 + i) * MS, 0, main, -1, 1 * MS, shared, -1,
                            ProbeEventCursor.FLAG_NO_STACK, report);
                    // The HTTP endpoint's own event has no enclosing split (split = 0).
                    p.add((10 + i) * MS, 1, main, -1, 50 * MS, report, -1,
                            ProbeEventCursor.FLAG_NO_STACK);
                }
                // /orders/{}: called 10 times, each issuing one light query and one shared query.
                for (int i = 0; i < 10; i++) {
                    p.add((20 + i) * MS, 0, main, -1, 2 * MS, light, -1,
                            ProbeEventCursor.FLAG_NO_STACK, orders);
                    p.add((21 + i) * MS, 0, main, -1, 1 * MS, shared, -1,
                            ProbeEventCursor.FLAG_NO_STACK, orders);
                    // 12 ms per call (faster than /reports/top's 50 ms), but 10 calls total 120 ms
                    // (exceeding /reports/top's 100 ms) so sort=avg and sort=total rank different winners.
                    p.add((20 + i) * MS, 1, main, -1, 12 * MS, orders, -1,
                            ProbeEventCursor.FLAG_NO_STACK);
                }
                // Startup query executed outside any HTTP endpoint.
                p.add(1 * MS, 0, main, -1, 7 * MS, heavy, -1, ProbeEventCursor.FLAG_NO_STACK);
            }
        }
        return snapshot;
    }

    @Test
    void splitsRankEndpointsByAverageAndTotalLatency() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSplitSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/probes/splits";

            Map<String, Object> byAvg = get(router, base + "?sort=avg");
            assertEquals(Boolean.TRUE, byAvg.get("hasSplits"));
            assertEquals(2L, num(byAvg.get("splitCount")));

            List<?> splits = (List<?>) byAvg.get("splits");
            Map<?, ?> slowest = (Map<?, ?>) splits.get(0);
            assertEquals("GET /reports/top", slowest.get("name"),
                    "Sorting by average duration surfaces the low-frequency, high-latency endpoint");
            assertEquals(2L, num(slowest.get("count")));
            assertEquals(50 * MS, num(slowest.get("avgNanos")));

            // Sorting by total duration puts the high-frequency endpoint on top.
            List<?> byTotal = (List<?>) get(router, base + "?sort=total").get("splits");
            assertEquals("GET /orders/{}", ((Map<?, ?>) byTotal.get(0)).get("name"));
        }
    }

    @Test
    void splitLatencyMeasuresRequestItselfRatherThanSumOfNestedSql() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSplitSnapshot().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router,
                    "/api/sessions/" + session.id() + "/probes/splits?sort=avg");
            Map<?, ?> report = (Map<?, ?>) ((List<?>) body.get("splits")).get(0);

            // Each request takes 50 ms, while its two SQL queries take 40 + 1 = 41 ms.
            // Using SQL sum as endpoint duration would hide serialization, rendering, and lock wait.
            assertEquals(100 * MS, num(report.get("totalNanos")), "Two requests at 50 ms each");
            assertEquals(82 * MS, num(report.get("nestedNanos")), "Nested SQL queries total 82 ms");
            assertEquals(4L, num(report.get("nestedCount")));
        }
    }

    @Test
    void eventsOutsideAnySplitAreReportedExplicitly() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSplitSnapshot().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router,
                    "/api/sessions/" + session.id() + "/probes/splits");
            Map<?, ?> outside = (Map<?, ?>) body.get("outside");
            // Startup data-seeding query; reporting it keeps split totals consistent with overall events.
            assertEquals(1L, num(outside.get("count")));
            assertEquals(7 * MS, num(outside.get("totalNanos")));
        }
    }

    @Test
    void drillingDownFromSplitIntoHotSpotsSeparatesSharedSql() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSplitSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/probes/hotspots";

            // Unfiltered: the shared SQL query appears as a single group with 12 executions.
            Map<?, ?> sharedAll = group((List<?>) get(router, base).get("groups"),
                    "select name from users where id = ?");
            assertEquals(12L, num(sharedAll.get("count")));

            // Filtered by split: the shared SQL query shows each endpoint's own execution count.
            Map<String, Object> report = get(router, base + "?split=GET%20/reports/top");
            assertEquals("GET /reports/top", report.get("split"));
            assertEquals(2L, num(report.get("groupCount")), "Only two distinct SQL queries run under this endpoint");
            assertEquals(2L, num(group((List<?>) report.get("groups"),
                    "select name from users where id = ?").get("count")));

            Map<String, Object> orders = get(router, base + "?split=GET%20/orders/%7B%7D");
            assertEquals(10L, num(group((List<?>) orders.get("groups"),
                    "select name from users where id = ?").get("count")));
        }
    }

    @Test
    void snapshotWithoutSplitsReportsHasSplitsFalse() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router,
                    "/api/sessions/" + session.id() + "/probes/splits");
            assertEquals(Boolean.FALSE, body.get("hasSplits"),
                    "Snapshot has no split probes enabled so the UI can hide the split view");
            assertEquals(0L, num(body.get("splitCount")));
            // All events fall into the outside bucket.
            assertEquals(5L, num(((Map<?, ?>) body.get("outside")).get("count")));
        }
    }

    private Path writeSnapshot() throws Exception {
        Path snapshot = dir.resolve("probe.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("recording.durationNanos", "1000000000");
            w.putMeta("probe.0.name", "jdbc");
            w.putMeta("probe.0.displayName", "JDBC");
            w.putMeta("probe.stackDepth", "32");

            int main = w.addThread("main", "main", 100, 0, 0);
            int worker = w.addThread("worker-1", "main", 101, 0, 0);
            int execute = w.internMethod("org.h2.jdbc.JdbcStatement", "execute",
                    "(Ljava/lang/String;)Z", "JdbcStatement.java", 0);
            int caller = w.internMethod("shop.OrderService", "listOrders", "()V",
                    "OrderService.java", 0);
            int stack = w.internStack(new int[]{execute, caller}, new int[]{88, 12});

            // Normalized templates live in the string pool; META maps each template index
            // to a concrete sample string-pool index.
            int fast = w.internString("select name from users where id = ?");
            int slow = w.internString("select count(*) from orders");
            int broken = w.internString("select * from nonexistent_table");
            int fastSample = w.internString("select name from users where id = 42");
            w.putMeta("probe.sample." + fast, String.valueOf(fastSample));

            try (SnapshotWriter.ProbeEventWriter p = w.beginProbeEvents()) {
                // Three executions of the same fast query should group together.
                p.add(10 * MS, 0, main, stack, 2 * MS, fast, -1, 0);
                p.add(20 * MS, 0, main, stack, 3 * MS, fast, -1, 0);
                p.add(30 * MS, 0, worker, stack, 1 * MS, fast, -1, 0);
                // One slow query.
                p.add(40 * MS, 0, main, stack, 50 * MS, slow, -1, 0);
                // One failing query recorded without a stack trace.
                p.add(50 * MS, 0, worker, -1, 4 * MS, broken, -1,
                        ProbeEventCursor.FLAG_THREW | ProbeEventCursor.FLAG_NO_STACK);
            }
        }
        return snapshot;
    }

    @Test
    void probeListReportsCountsAndTotalDuration() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router, "/api/sessions/" + session.id() + "/probes");

            assertEquals(5L, num(body.get("total")));
            assertEquals(32L, num(body.get("stackDepth")));
            List<?> probes = (List<?>) body.get("probes");
            assertEquals(1, probes.size());
            Map<?, ?> jdbc = (Map<?, ?>) probes.get(0);
            assertEquals("jdbc", jdbc.get("name"));
            assertEquals("JDBC", jdbc.get("displayName"));
            assertEquals(5L, num(jdbc.get("eventCount")));
            assertEquals(60 * MS, num(jdbc.get("totalNanos")));
            assertEquals(1L, num(jdbc.get("threwCount")));
        }
    }

    @Test
    void repeatedExecutionsOfSameSqlGroupTogether() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router,
                    "/api/sessions/" + session.id() + "/probes/hotspots");

            assertEquals(3L, num(body.get("groupCount")), "Three distinct SQL templates");
            assertEquals(60 * MS, num(body.get("totalNanos")));

            List<?> groups = (List<?>) body.get("groups");
            Map<?, ?> top = (Map<?, ?>) groups.get(0);
            assertEquals("select count(*) from orders", top.get("payload"),
                    "Default sort orders by total duration descending");
            assertEquals("", top.get("sampleText"), "Templates without a recorded sample return empty string, not null");
            assertEquals(1L, num(top.get("count")));

            Map<?, ?> repeated = group(groups, "select name from users where id = ?");
            assertEquals(3L, num(repeated.get("count")));
            assertEquals(6 * MS, num(repeated.get("totalNanos")));
            assertEquals(2 * MS, num(repeated.get("avgNanos")));
            assertEquals(1 * MS, num(repeated.get("minNanos")));
            assertEquals(3 * MS, num(repeated.get("maxNanos")));
            assertEquals(1L, num(repeated.get("sampleEventId")), "Sample event ID should point to the slowest execution");
            assertEquals("select name from users where id = 42", repeated.get("sampleText"),
                    "Concrete sample statement should accompany the normalized SQL template");
        }
    }

    @Test
    void sortingByCountAndTotalDurationYieldsDifferentTopGroups() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/probes/hotspots";

            List<?> byTotal = (List<?>) get(router, base + "?sort=total").get("groups");
            List<?> byCount = (List<?>) get(router, base + "?sort=count").get("groups");
            assertEquals("select count(*) from orders", ((Map<?, ?>) byTotal.get(0)).get("payload"));
            assertEquals("select name from users where id = ?",
                    ((Map<?, ?>) byCount.get(0)).get("payload"));
        }
    }

    @Test
    void eventListSupportsFilteringByThreadKeywordAndMinDuration() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/probes/events";

            assertEquals(5L, num(get(router, base).get("total")));
            assertEquals(2L, num(get(router, base + "?thread=1").get("total")));
            assertEquals(3L, num(get(router, base + "?q=users").get("total")));
            assertEquals(2L, num(get(router, base + "?minNanos=" + (4 * MS)).get("total")),
                    "Matches the 50 ms and 4 ms events");

            Map<String, Object> sorted = get(router, base + "?sort=duration&limit=1");
            Map<?, ?> first = (Map<?, ?>) ((List<?>) sorted.get("events")).get(0);
            assertEquals(50 * MS, num(first.get("durationNanos")));
            assertEquals("Query", first.get("eventTypeName"));
            assertEquals("JDBC", first.get("probeName"));
        }
    }

    @Test
    void stacklessEventReportsNoStackInsteadOfPointingToNodeZero() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/probes";

            // Event 4 (0-indexed) threw an exception and was recorded without a stack trace.
            Map<String, Object> broken = get(router, base + "/events/4");
            assertEquals(Boolean.FALSE, broken.get("hasStack"));
            assertEquals(Boolean.TRUE, broken.get("threw"));
            assertTrue(((List<?>) broken.get("stack")).isEmpty(), "Stack array must be empty when hasStack is false");

            Map<String, Object> normal = get(router, base + "/events/0");
            assertEquals(Boolean.TRUE, normal.get("hasStack"));
            List<?> frames = (List<?>) normal.get("stack");
            assertEquals(2, frames.size());
            assertEquals("org.h2.jdbc.JdbcStatement", ((Map<?, ?>) frames.get(0)).get("className"));
            assertEquals("execute", ((Map<?, ?>) frames.get(0)).get("methodName"));
            assertEquals("shop.OrderService", ((Map<?, ?>) frames.get(1)).get("className"));
        }
    }

    @Test
    void snapshotWithoutProbeDataReturnsEmptyListsWithoutError() throws Exception {
        Path snapshot = dir.resolve("empty.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.addThread("main", "main", 1, 0, 0);
        }
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(snapshot.toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/probes";

            assertEquals(0L, num(get(router, base).get("total")));
            assertTrue(((List<?>) get(router, base).get("probes")).isEmpty());
            assertEquals(0L, num(get(router, base + "/events").get("total")));
            assertEquals(0L, num(get(router, base + "/hotspots").get("groupCount")));
        }
    }

    @Test
    void splitTreeViewReturnsBothLevelsInOneRequest() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSplitSnapshot().toString());
            Router router = routerFor(sessions);
            String base = "/api/sessions/" + session.id() + "/probes/splits";

            // Without children=true, omit the child layer so flat endpoint lists stay lightweight.
            Map<?, ?> plain = (Map<?, ?>) ((List<?>) get(router, base).get("splits")).get(0);
            assertEquals(null, plain.get("children"));

            Map<String, Object> body = get(router, base + "?sort=avg&children=true");
            Map<?, ?> report = (Map<?, ?>) ((List<?>) body.get("splits")).get(0);
            assertEquals("GET /reports/top", report.get("name"));

            List<?> children = (List<?>) report.get("children");
            assertEquals(2, children.size(), "Two distinct SQL queries under this endpoint");
            // Children are sorted by total duration descending.
            Map<?, ?> heavy = (Map<?, ?>) children.get(0);
            assertEquals("select count(*) from orders", heavy.get("name"));
            assertEquals(2L, num(heavy.get("count")));
            assertEquals(80 * MS, num(heavy.get("totalNanos")));

            // Sum of child durations must equal nestedNanos when untruncated.
            long sum = 0;
            for (Object raw : children) {
                sum += num(((Map<?, ?>) raw).get("totalNanos"));
            }
            assertEquals(num(report.get("nestedNanos")), sum);
            // The split row's own totalNanos still reflects request latency, not nested SQL sum.
            assertEquals(100 * MS, num(report.get("totalNanos")));
            assertEquals(Boolean.FALSE, report.get("childrenTruncated"));
        }
    }

    @Test
    void splitTreeViewAttachesOutsideEventsUnderFallbackRoot() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSplitSnapshot().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router,
                    "/api/sessions/" + session.id() + "/probes/splits?children=true");

            // splitCount excludes the fallback outside bucket.
            assertEquals(2L, num(body.get("splitCount")));
            Map<?, ?> outside = (Map<?, ?>) body.get("outside");
            assertEquals(ProbeCallTree.OUTSIDE, outside.get("name"));
            List<?> children = (List<?>) outside.get("children");
            assertEquals(1, children.size());
            assertEquals("select count(*) from orders", ((Map<?, ?>) children.get(0)).get("name"));
            assertEquals(7 * MS, num(((Map<?, ?>) children.get(0)).get("totalNanos")));
        }
    }

    @Test
    void splitChildrenCanBeTruncatedAndReportTruncationExplicitly() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSplitSnapshot().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router, "/api/sessions/" + session.id()
                    + "/probes/splits?sort=avg&children=true&childLimit=1");
            Map<?, ?> report = (Map<?, ?>) ((List<?>) body.get("splits")).get(0);

            assertEquals(1, ((List<?>) report.get("children")).size());
            assertEquals(Boolean.TRUE, report.get("childrenTruncated"));
        }
    }

    /**
     * Same SQL issued from two distinct callers: twice from the list endpoint and once from
     * an export job (which happens to be the slowest single execution).
     */
    private Path writeTwoCallerSnapshot() throws Exception {
        Path snapshot = dir.resolve("twocallers.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("recording.durationNanos", "1000000000");
            w.putMeta("probe.0.name", "jdbc");
            w.putMeta("probe.0.displayName", "JDBC");
            w.putMeta("probe.stackDepth", "32");

            int main = w.addThread("main", "main", 100, 0, 0);
            int execute = w.internMethod("org.h2.jdbc.JdbcStatement", "execute",
                    "(Ljava/lang/String;)Z", "JdbcStatement.java", 0);
            int repo = w.internMethod("shop.OrderRepository", "findById", "(J)V",
                    "OrderRepository.java", 0);
            int list = w.internMethod("shop.OrderController", "list", "()V",
                    "OrderController.java", 0);
            int export = w.internMethod("shop.ExportJob", "run", "()V", "ExportJob.java", 0);

            // internStack frames are ordered from top of stack to bottom.
            int fromList = w.internStack(new int[]{execute, repo, list}, new int[]{88, 20, 12});
            int fromExport = w.internStack(new int[]{execute, repo, export}, new int[]{88, 20, 31});

            int sql = w.internString("select * from orders where id = ?");
            int other = w.internString("select name from users where id = ?");

            try (SnapshotWriter.ProbeEventWriter p = w.beginProbeEvents()) {
                p.add(10 * MS, 0, main, fromList, 10 * MS, sql, -1, 0);
                p.add(20 * MS, 0, main, fromList, 10 * MS, sql, -1, 0);
                // Slowest execution comes from the export job.
                p.add(30 * MS, 0, main, fromExport, 25 * MS, sql, -1, 0);
                // Unrelated SQL statement that must not appear in this payload's backtrace.
                p.add(40 * MS, 0, main, fromList, 3 * MS, other, -1, 0);
                // Same SQL without a stack trace; counted separately in noStackCount.
                p.add(50 * MS, 0, main, -1, 4 * MS, sql, -1,
                        ProbeEventCursor.FLAG_NO_STACK);
            }
        }
        return snapshot;
    }

    @Test
    void backtraceMergesAllCallerPathsIssuingSameSql() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeTwoCallerSnapshot().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router, "/api/sessions/" + session.id()
                    + "/probes/backtrace?payload=select+*+from+orders+where+id+%3D+%3F");

            assertEquals(4L, num(body.get("eventCount")), "Four total executions of this SQL");
            assertEquals(49 * MS, num(body.get("totalNanos")));
            assertEquals(1L, num(body.get("noStackCount")));
            assertEquals(45 * MS, num(body.get("totalWeight")), "Tree includes the three stack-bearing events");

            List<?> nodes = (List<?>) body.get("nodes");
            // Both callers share the same top frame, producing a single root with parent = -1.
            assertEquals(-1L, num(((Map<?, ?>) nodes.get(0)).get("parent")));
            assertEquals("org.h2.jdbc.JdbcStatement.execute",
                    ((Map<?, ?>) nodes.get(0)).get("name"));
            assertEquals(45 * MS, num(((Map<?, ?>) nodes.get(0)).get("total")));
            assertEquals(3L, num(((Map<?, ?>) nodes.get(0)).get("count")));

            // Both caller branches appear and sum to the root total.
            Map<?, ?> fromList = treeNode(nodes, "shop.OrderController.list");
            Map<?, ?> fromExport = treeNode(nodes, "shop.ExportJob.run");
            assertEquals(2L, num(fromList.get("count")));
            assertEquals(20 * MS, num(fromList.get("total")));
            assertEquals(1L, num(fromExport.get("count")));
            assertEquals(25 * MS, num(fromExport.get("total")));
            assertEquals(45 * MS, num(fromList.get("total")) + num(fromExport.get("total")));

            for (Object raw : nodes) {
                assertTrue(!"shop.UserRepository.load".equals(((Map<?, ?>) raw).get("name")));
            }
        }
    }

    @Test
    void backtraceParentPointersReferenceOutputIndicesInTopologicalOrder() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeTwoCallerSnapshot().toString());
            Router router = routerFor(sessions);
            List<?> nodes = (List<?>) get(router, "/api/sessions/" + session.id()
                    + "/probes/backtrace?payload=select+*+from+orders+where+id+%3D+%3F")
                    .get("nodes");

            // Every parent must appear before its children so the frontend can build its index in one pass.
            for (int i = 0; i < nodes.size(); i++) {
                Map<?, ?> node = (Map<?, ?>) nodes.get(i);
                assertEquals((long) i, num(node.get("id")));
                long parent = num(node.get("parent"));
                assertTrue(parent < i, "Parent must precede child; node " + i + " has parent " + parent);
            }
        }
    }

    @Test
    void backtraceFilteredBySplitIncludesOnlyEventsUnderThatSplit() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSplitSnapshot().toString());
            Router router = routerFor(sessions);
            // Events in writeSplitSnapshot have no stacks, so the tree is empty while eventCount
            // and noStackCount still reflect the two calls under GET /reports/top.
            Map<String, Object> body = get(router, "/api/sessions/" + session.id()
                    + "/probes/backtrace?split=GET+%2Freports%2Ftop"
                    + "&payload=select+name+from+users+where+id+%3D+%3F");

            assertEquals(2L, num(body.get("eventCount")), "Two executions under this endpoint");
            assertEquals(2L, num(body.get("noStackCount")));
            assertTrue(((List<?>) body.get("nodes")).isEmpty());
        }
    }

    @Test
    void backtraceWithoutPayloadReturnsBadRequestInsteadOfMixedTree() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeTwoCallerSnapshot().toString());
            Router router = routerFor(sessions);
            String path = "/api/sessions/" + session.id() + "/probes/backtrace";
            HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
            Router.Handler handler = router.match(request);
            assertNotNull(handler);
            assertThrows(io.vlinx.profiler.server.http.HttpException.class,
                    () -> handler.handle(request));
        }
    }

    private static Map<?, ?> treeNode(List<?> nodes, String name) {
        for (Object raw : nodes) {
            Map<?, ?> row = (Map<?, ?>) raw;
            if (name.equals(row.get("name"))) {
                return row;
            }
        }
        throw new AssertionError("Node not found in backtrace tree: " + name);
    }

    private static Router routerFor(SessionManager sessions) {
        Router router = new Router();
        new ProbeApi(sessions).register(router);
        return router;
    }

    private static Map<?, ?> group(List<?> groups, String payload) {
        for (Object raw : groups) {
            Map<?, ?> row = (Map<?, ?>) raw;
            if (payload.equals(row.get("payload"))) {
                return row;
            }
        }
        throw new AssertionError("Group not found for payload: " + payload);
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
