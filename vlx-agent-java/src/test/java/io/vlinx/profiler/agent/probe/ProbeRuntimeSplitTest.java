package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies probe nesting and split context propagation (for example, SQL queries executed inside an
 * HTTP request).
 *
 * <p>Covers two key invariants:
 *
 * <p>First, <b>reentrancy depth is tracked independently per probe</b> so enabling an outer HTTP
 * probe never causes nested JDBC calls to be treated as reentrant and dropped.
 *
 * <p>Second, <b>nested probe events carry the enclosing split context</b> so views can break down
 * slow queries by the endpoint that triggered them.
 */
class ProbeRuntimeSplitTest {

    private static final int PROBE_HTTP = 0;
    private static final int PROBE_JDBC = 1;
    private static final int PROBE_JPA = 2;

    /** Captures events emitted to the runtime sink for test assertions. */
    private static final class RecordingSink implements ProbeRuntime.Sink {
        final List<long[]> events = new ArrayList<>();
        final Map<String, Integer> ids = new LinkedHashMap<>();
        final List<String> internCalls = new ArrayList<>();

        @Override
        public void record(int probeId, int flags, int payloadIdx, int splitIdx,
                           long durationNanos) {
            events.add(new long[]{probeId, flags, payloadIdx, splitIdx, durationNanos});
        }

        int idOf(String text) {
            Integer id = ids.get(text);
            return id == null ? -1 : id;
        }

        ProbePayloadCache.Interner interner() {
            return new ProbePayloadCache.Interner() {
                @Override
                public int intern(String template) {
                    internCalls.add(template);
                    return ids.computeIfAbsent(template, k -> ids.size() + 1);
                }

                @Override
                public void noteSample(int templateId, String rawExample) {
                }
            };
        }

        List<long[]> of(int probeId) {
            List<long[]> out = new ArrayList<>();
            for (long[] e : events) {
                if (e[0] == probeId) {
                    out.add(e);
                }
            }
            return out;
        }
    }

    private RecordingSink sink;

    @BeforeEach
    void setUp() {
        sink = new RecordingSink();
        ProbePayloadCache.reset();
        ProbePayloadCache.setInterner(sink.interner());
        ProbeRuntime.reset();
        ProbeRuntime.setSink(sink);
        // Probe 0 is a split probe (HTTP); probe 1 records payloads (JDBC)
        ProbeRuntime.setPayloadKinds(new int[]{ProbePayloadCache.KIND_URL,
                ProbePayloadCache.KIND_SQL});
        ProbeRuntime.setSplitProbes(new boolean[]{true, false});
        ProbeRuntime.setRecording(true);
    }

    @AfterEach
    void tearDown() {
        ProbeRuntime.setRecording(false);
        ProbeRuntime.setSink(null);
        ProbePayloadCache.setInterner(null);
        ProbeRuntime.reset();
        ProbePayloadCache.reset();
    }

    /** Simulates one HTTP request executing zero or more SQL queries inside service(). */
    private void oneRequest(String rawUrl, String... sqls) {
        long http = ProbeRuntime.onEnter(PROBE_HTTP, 0, rawUrl);
        for (String sql : sqls) {
            long jdbc = ProbeRuntime.onEnter(PROBE_JDBC, 0, sql);
            ProbeRuntime.onExit(PROBE_JDBC, 0, jdbc, false);
        }
        ProbeRuntime.onExit(PROBE_HTTP, 0, http, false);
    }

    @Test
    void nestedSqlInsideHttpRequestIsNotDroppedAsReentrant() {
        oneRequest("GET /orders/123", "select * from orders where id = 1",
                "select * from users where id = 2");

        assertEquals(1, sink.of(PROBE_HTTP).size(), "Expected one HTTP event");
        assertEquals(2, sink.of(PROBE_JDBC).size(),
                "Both nested SQL queries must be recorded rather than dropped by shared reentrancy counting");
    }

    @Test
    void intraProbeReentrancyRecordsOnlyOutermostCall() {
        // When a JDBC driver's execute() delegates to another execute() overload internally,
        // only the outermost call should be recorded to avoid double-counting.
        long outer = ProbeRuntime.onEnter(PROBE_JDBC, 0, "select 1");
        long inner = ProbeRuntime.onEnter(PROBE_JDBC, 0, "select 1");
        ProbeRuntime.onExit(PROBE_JDBC, 0, inner, false);
        ProbeRuntime.onExit(PROBE_JDBC, 0, outer, false);

        assertEquals(1, sink.of(PROBE_JDBC).size(), "Same-probe reentrancy must record only the outermost call");
    }

    @Test
    void sqlEventsRetainEnclosingEndpointSplitContext() {
        oneRequest("GET /orders/123", "select * from orders where id = 1");
        oneRequest("GET /users/9", "select * from users where id = 5");

        int ordersUrl = sink.idOf("GET /orders/{}");
        int usersUrl = sink.idOf("GET /users/{}");
        assertTrue(ordersUrl > 0 && usersUrl > 0, "Expected normalized URL templates: " + sink.ids.keySet());
        assertNotEquals(ordersUrl, usersUrl);

        List<long[]> sqls = sink.of(PROBE_JDBC);
        assertEquals(2, sqls.size());
        assertEquals(ordersUrl, (int) sqls.get(0)[3], "First SQL query should be attributed to /orders/{}");
        assertEquals(usersUrl, (int) sqls.get(1)[3], "Second SQL query should be attributed to /users/{}");
    }

    @Test
    void splitEventRecordsEnclosingSplitRatherThanItself() {
        oneRequest("GET /orders/123", "select 1");
        long[] http = sink.of(PROBE_HTTP).get(0);
        assertEquals(0, (int) http[3],
                "Top-level HTTP split event has no enclosing split and must record 0 rather than itself");
    }

    @Test
    void sqlOutsideRequestHasZeroSplitContext() {
        long jdbc = ProbeRuntime.onEnter(PROBE_JDBC, 0, "select * from t where id = 1");
        ProbeRuntime.onExit(PROBE_JDBC, 0, jdbc, false);
        assertEquals(0, (int) sink.of(PROBE_JDBC).get(0)[3],
                "Background or startup SQL outside any endpoint should have split index 0");
    }

    @Test
    void splitContextRestoredCleanlyAfterExceptionExit() {
        long http = ProbeRuntime.onEnter(PROBE_HTTP, 0, "GET /boom");
        ProbeRuntime.onExit(PROBE_HTTP, 0, http, true);

        // Subsequent SQL on the same thread must not inherit the failed request's split context
        long jdbc = ProbeRuntime.onEnter(PROBE_JDBC, 0, "select 1");
        ProbeRuntime.onExit(PROBE_JDBC, 0, jdbc, false);
        assertEquals(0, (int) sink.of(PROBE_JDBC).get(0)[3]);
    }

    @Test
    void nestedSplitProbesComposeHierarchicalContext() {
        ProbeRuntime.setPayloadKinds(new int[]{ProbePayloadCache.KIND_URL,
                ProbePayloadCache.KIND_SQL, ProbePayloadCache.KIND_RAW});
        ProbeRuntime.setSplitProbes(new boolean[]{true, false, true});

        long http = ProbeRuntime.onEnter(PROBE_HTTP, 0, "GET /orders/9");
        long jpa = ProbeRuntime.onEnter(PROBE_JPA, 0, "Order.findByCity");
        long sql = ProbeRuntime.onEnter(PROBE_JDBC, 0, "select * from orders where city = 'x'");
        ProbeRuntime.onExit(PROBE_JDBC, 0, sql, false);
        ProbeRuntime.onExit(PROBE_JPA, 0, jpa, false);
        ProbeRuntime.onExit(PROBE_HTTP, 0, http, false);

        int combined = sink.idOf("GET /orders/{} › Order.findByCity");
        assertTrue(combined > 0, "Expected composed split context, actual keys: " + sink.ids.keySet());
        assertEquals(combined, (int) sink.of(PROBE_JDBC).get(0)[3],
                "SQL event should carry the composed two-level split context");
        // The JPA split event itself records its enclosing HTTP split context
        assertEquals(sink.idOf("GET /orders/{}"), (int) sink.of(PROBE_JPA).get(0)[3]);
    }

    @Test
    void sameJpaQueryUnderDifferentEndpointsProducesDistinctSplits() {
        ProbeRuntime.setPayloadKinds(new int[]{ProbePayloadCache.KIND_URL,
                ProbePayloadCache.KIND_SQL, ProbePayloadCache.KIND_RAW});
        ProbeRuntime.setSplitProbes(new boolean[]{true, false, true});

        for (String url : new String[]{"GET /a/1", "GET /b/2"}) {
            long http = ProbeRuntime.onEnter(PROBE_HTTP, 0, url);
            long jpa = ProbeRuntime.onEnter(PROBE_JPA, 0, "Order.findByCity");
            long sql = ProbeRuntime.onEnter(PROBE_JDBC, 0, "select 1");
            ProbeRuntime.onExit(PROBE_JDBC, 0, sql, false);
            ProbeRuntime.onExit(PROBE_JPA, 0, jpa, false);
            ProbeRuntime.onExit(PROBE_HTTP, 0, http, false);
        }

        List<long[]> sqls = sink.of(PROBE_JDBC);
        assertEquals(2, sqls.size());
        assertNotEquals(sqls.get(0)[3], sqls.get(1)[3],
                "Same JPA query invoked under distinct endpoints must retain distinct split contexts");
        assertTrue(sink.ids.containsKey("GET /a/{} › Order.findByCity"), sink.ids.keySet().toString());
        assertTrue(sink.ids.containsKey("GET /b/{} › Order.findByCity"), sink.ids.keySet().toString());
    }

    @Test
    void composedSplitContextIsNotReNormalized() {
        // Composed strings join already-normalized templates and must be interned as KIND_RAW
        // rather than passed through URL normalization again.
        ProbeRuntime.setPayloadKinds(new int[]{ProbePayloadCache.KIND_URL,
                ProbePayloadCache.KIND_SQL, ProbePayloadCache.KIND_RAW});
        ProbeRuntime.setSplitProbes(new boolean[]{true, false, true});

        long http = ProbeRuntime.onEnter(PROBE_HTTP, 0, "GET /reports/2024/top");
        long jpa = ProbeRuntime.onEnter(PROBE_JPA, 0, "Report.summary");
        ProbeRuntime.onExit(PROBE_JPA, 0, jpa, false);
        ProbeRuntime.onExit(PROBE_HTTP, 0, http, false);

        assertTrue(sink.ids.containsKey("GET /reports/{}/top › Report.summary"),
                "Composed context must remain intact, actual keys: " + sink.ids.keySet());
    }

    @Test
    void separateThreadsMaintainIndependentSplitContexts() throws Exception {
        oneRequest("GET /a/1", "select 1");
        int[] otherSplit = new int[1];
        Thread other = new Thread(() -> {
            oneRequest("GET /b/2", "select 2");
            otherSplit[0] = (int) sink.of(PROBE_JDBC).get(sink.of(PROBE_JDBC).size() - 1)[3];
        });
        other.start();
        other.join();

        assertEquals(sink.idOf("GET /a/{}"), (int) sink.of(PROBE_JDBC).get(0)[3]);
        assertEquals(sink.idOf("GET /b/{}"), otherSplit[0],
                "Split contexts are per-thread and must never bleed across threads");
    }
}
