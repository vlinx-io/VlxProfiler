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
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Request Tracing API tests: trace list, trace detail, inferred span probe calls,
 * and cross-session trace lookup across open snapshots.
 */
class TraceApiTest {

    private static final long MS = 1_000_000L;

    /** Shared trace ID spanning the frontend caller snapshot and backend callee snapshot. */
    private static final long TRACE_HI = 0x4bf92f3577b34da6L;
    private static final long TRACE_LO = 0xa3ce929d0e0e4736L;
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final long FRONT_SPAN = 0x00f067aa0ba902b7L;
    private static final long BACK_SPAN = 0x1a2b3c4d5e6f7a8bL;

    @TempDir
    Path dir;

    /** Frontend snapshot: a root client span without a parent. */
    private Path writeFront() throws Exception {
        Path file = dir.resolve("front.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("trace.enabled", "true");
            w.putMeta("trace.injected", "1");
            w.putMeta("trace.injectFailed", "2");
            w.putMeta("process.name", "front");
            int thread = w.addThread("main", "main", 1, 0, 0);
            int name = w.internString("GET http://back/orders/{}");
            writeSpans(w, new long[]{5 * MS}, new long[]{FRONT_SPAN}, new long[]{0},
                    new long[]{30 * MS}, new int[]{thread}, new int[]{name},
                    new int[]{VlxFormat.TRACE_KIND_CLIENT});
        }
        return file;
    }

    /** Backend snapshot: a server span whose parent span lives in the frontend snapshot. */
    private Path writeBack() throws Exception {
        Path file = dir.resolve("back.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("trace.enabled", "true");
            w.putMeta("process.name", "back");
            int thread = w.addThread("http-nio-1", "main", 2, 0, 0);
            int name = w.internString("GET /orders/{}");
            writeSpans(w, new long[]{6 * MS}, new long[]{BACK_SPAN}, new long[]{FRONT_SPAN},
                    new long[]{20 * MS}, new int[]{thread}, new int[]{name},
                    new int[]{VlxFormat.TRACE_KIND_SERVER});
        }
        return file;
    }

    /** Encodes 11 varints per span record matching the C++ writer layout. */
    private static void writeSpans(SnapshotWriter w, long[] time, long[] span, long[] parent,
                                   long[] duration, int[] thread, int[] name, int[] kind)
            throws Exception {
        writeSpans(w, time, span, parent, duration, null, thread, name, kind);
    }

    private static void writeSpans(SnapshotWriter w, long[] time, long[] span, long[] parent,
                                   long[] duration, long[] wait, int[] thread, int[] name,
                                   int[] kind) throws Exception {
        try (SnapshotWriter.SectionBuffer section =
                     w.beginSection(VlxFormat.SECTION_TRACE_SPANS)) {
            long last = 0;
            for (int i = 0; i < time.length; i++) {
                section.varint(time[i] - last);
                last = time[i];
                section.varint(TRACE_HI);
                section.varint(TRACE_LO);
                section.varint(span[i]);
                section.varint(parent[i]);
                section.varint(duration[i]);
                section.varint(wait == null ? 0 : wait[i]);
                section.varint(thread[i] + 1L);
                section.varint(name[i]);
                section.varint(kind[i]);
                section.varint(1);
                section.endRecord();
            }
        }
    }

    @Test
    void traceListExposesPropagationAccountingAndTraceSummary() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeFront().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router,
                    "/api/sessions/" + session.id() + "/traces");

            assertEquals(Boolean.TRUE, body.get("enabled"));
            assertEquals(1L, num(body.get("traceCount")));
            assertEquals(1L, num(body.get("spanCount")));
            // Surface failed header injections so users understand why downstream hops could not link back.
            assertEquals(2L, num(body.get("injectFailed")));

            List<?> traces = (List<?>) body.get("traces");
            Map<?, ?> first = (Map<?, ?>) traces.get(0);
            assertEquals(TRACE_ID, first.get("traceId"));
            assertEquals("GET http://back/orders/{}", first.get("rootName"));
            assertEquals("client", first.get("rootKind"));
        }
    }

    @Test
    void flagsSpanWhoseParentLivesInRemoteProcess() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeBack().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router,
                    "/api/sessions/" + session.id() + "/traces/" + TRACE_ID);

            List<?> spans = (List<?>) body.get("spans");
            Map<?, ?> span = (Map<?, ?>) spans.get(0);
            assertEquals("00f067aa0ba902b7", span.get("parentSpanId"));
            assertEquals(Boolean.TRUE, span.get("parentIsRemote"),
                    "Parent span ran in another process so parentIsRemote must be true");
            assertEquals("server", span.get("kind"));
            assertEquals("http-nio-1", span.get("threadName"));
        }
    }

    @Test
    void locatesSharedTraceAcrossBothOpenSessions() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session front = sessions.open(writeFront().toString());
            Session back = sessions.open(writeBack().toString());
            Router router = routerFor(sessions);

            Map<String, Object> body = get(router, "/api/traces/" + TRACE_ID);
            assertEquals(2L, num(body.get("found")));
            List<?> found = (List<?>) body.get("sessions");
            assertEquals(2, found.size());
            String ids = found.stream()
                    .map(row -> String.valueOf(((Map<?, ?>) row).get("sessionId")))
                    .sorted()
                    .reduce("", (a, b) -> a + b);
            assertTrue(ids.contains(front.id()) && ids.contains(back.id()),
                    "Both sessions participating in the trace must be returned");
        }
    }

    @Test
    void emptyThreadTableReturnsBlankThreadNameInsteadOfThrowingOutOfBounds() throws Exception {
        // ThreadTable.name uses an unchecked index; ensure out-of-range span threadIds return "" cleanly.
        Path file = dir.resolve("nothreads.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("trace.enabled", "true");
            int name = w.internString("GET /orders/{}");
            writeSpans(w, new long[]{1 * MS}, new long[]{BACK_SPAN}, new long[]{FRONT_SPAN},
                    new long[]{2 * MS}, new int[]{5}, new int[]{name},
                    new int[]{VlxFormat.TRACE_KIND_SERVER});
        }
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(file.toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router,
                    "/api/sessions/" + session.id() + "/traces/" + TRACE_ID);
            List<?> spans = (List<?>) body.get("spans");
            assertEquals("", ((Map<?, ?>) spans.get(0)).get("threadName"),
                    "Unresolved thread IDs must serialize as empty threadName");
        }
    }

    @Test
    void marksAllReenteringServerSpansAsHavingRemoteParents() throws Exception {
        // When an upstream gateway calls the same service twice within one trace, both server spans
        // have parents in the gateway snapshot and both must report parentIsRemote = true.
        Path file = dir.resolve("twice.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("trace.enabled", "true");
            int thread = w.addThread("http-nio-1", "main", 2, 0, 0);
            int name = w.internString("GET /orders/{}");
            writeSpans(w,
                    new long[]{1 * MS, 5 * MS},
                    new long[]{BACK_SPAN, BACK_SPAN + 1},
                    new long[]{FRONT_SPAN, FRONT_SPAN + 7},
                    new long[]{2 * MS, 2 * MS},
                    new int[]{thread, thread},
                    new int[]{name, name},
                    new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_SERVER});
        }
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(file.toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router,
                    "/api/sessions/" + session.id() + "/traces/" + TRACE_ID);
            List<?> spans = (List<?>) body.get("spans");
            assertEquals(2, spans.size());
            for (Object raw : spans) {
                assertEquals(Boolean.TRUE, ((Map<?, ?>) raw).get("parentIsRemote"),
                        "Both server spans have parents in a remote process");
            }
        }
    }

    @Test
    void unknownTraceIdReturns404InsteadOfEmptyObject() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeFront().toString());
            Router router = routerFor(sessions);
            HttpRequest request = new HttpRequest("GET",
                    "/api/sessions/" + session.id()
                            + "/traces/00000000000000000000000000000001",
                    Map.of(), new byte[0]);
            Router.Handler handler = router.match(request);
            assertNotNull(handler);
            try {
                HttpResponse response = handler.handle(request);
                assertEquals(404, response.status());
            } catch (RuntimeException expected) {
                assertTrue(expected.getMessage().contains("Trace not found"), expected.getMessage());
            }
        }
    }

    /**
     * Snapshot containing both a server span [10ms, 30ms) and probe events: two SQL calls inside
     * the span window on the same thread, one after the span ends, and one on another thread.
     */
    private Path writeSpanWithCalls() throws Exception {
        Path file = dir.resolve("calls.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("recording.durationNanos", "1000000000");
            w.putMeta("trace.enabled", "true");
            w.putMeta("probe.0.name", "jdbc");
            w.putMeta("probe.0.displayName", "JDBC");

            int http = w.addThread("http-nio-1", "main", 2, 0, 0);
            int other = w.addThread("pool-1-thread-1", "main", 3, 0, 0);
            int name = w.internString("GET /orders/{}");
            writeSpans(w, new long[]{10 * MS}, new long[]{BACK_SPAN}, new long[]{FRONT_SPAN},
                    new long[]{20 * MS}, new int[]{http}, new int[]{name},
                    new int[]{VlxFormat.TRACE_KIND_SERVER});

            int findOrder = w.internString("select * from orders where id = ?");
            int findUser = w.internString("select name from users where id = ?");
            int audit = w.internString("insert into audit_log values (?)");
            try (SnapshotWriter.ProbeEventWriter p = w.beginProbeEvents()) {
                p.add(12 * MS, 0, http, -1, 3 * MS, findOrder, -1,
                        io.vlinx.profiler.snapshot.ProbeEventCursor.FLAG_NO_STACK);
                p.add(20 * MS, 0, http, -1, 2 * MS, findUser, -1,
                        io.vlinx.profiler.snapshot.ProbeEventCursor.FLAG_NO_STACK);
                // Executed after the span ended; must be excluded.
                p.add(35 * MS, 0, http, -1, 1 * MS, audit, -1,
                        io.vlinx.profiler.snapshot.ProbeEventCursor.FLAG_NO_STACK);
                // Executed concurrently on a different thread; must be excluded.
                p.add(15 * MS, 0, other, -1, 9 * MS, audit, -1,
                        io.vlinx.profiler.snapshot.ProbeEventCursor.FLAG_NO_STACK);
            }
        }
        return file;
    }

    @Test
    void spanCallsCorrelatesProbeEventsOnSameThreadWithinSpanWindow() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSpanWithCalls().toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router, "/api/sessions/" + session.id()
                    + "/traces/" + TRACE_ID + "/spans/1a2b3c4d5e6f7a8b/calls");

            assertEquals(10 * MS, num(body.get("fromNanos")));
            assertEquals(30 * MS, num(body.get("toNanos")));
            assertEquals("http-nio-1", body.get("threadName"));
            assertEquals(Boolean.TRUE, body.get("inferred"));
            assertEquals(0L, num(body.get("overlappingSpanCount")));

            assertEquals(2L, num(body.get("callCount")),
                    "Events outside the span window or on other threads must be excluded");
            assertEquals(5 * MS, num(body.get("totalNanos")));
            List<?> calls = (List<?>) body.get("calls");
            assertEquals("select * from orders where id = ?",
                    ((Map<?, ?>) calls.get(0)).get("payload"));
            assertEquals("JDBC", ((Map<?, ?>) calls.get(0)).get("probeName"));
            assertEquals("select name from users where id = ?",
                    ((Map<?, ?>) calls.get(1)).get("payload"));
        }
    }

    @Test
    void reportsOverlappingSpanCountWhenNestedSpanSharesSameThread() throws Exception {
        Path file = dir.resolve("nested.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("trace.enabled", "true");
            int thread = w.addThread("http-nio-1", "main", 2, 0, 0);
            int server = w.internString("GET /orders/{}");
            int client = w.internString("GET http://stock/{}");
            writeSpans(w,
                    new long[]{10 * MS, 14 * MS},
                    new long[]{BACK_SPAN, BACK_SPAN + 1},
                    new long[]{FRONT_SPAN, BACK_SPAN},
                    new long[]{20 * MS, 4 * MS},
                    new int[]{thread, thread},
                    new int[]{server, client},
                    new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_CLIENT});
        }
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(file.toString());
            Router router = routerFor(sessions);
            Map<String, Object> body = get(router, "/api/sessions/" + session.id()
                    + "/traces/" + TRACE_ID + "/spans/1a2b3c4d5e6f7a8b/calls");
            assertEquals(1L, num(body.get("overlappingSpanCount")));
        }
    }

    @Test
    void unknownSpanIdReturns404() throws Exception {
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(writeSpanWithCalls().toString());
            Router router = routerFor(sessions);
            HttpRequest request = new HttpRequest("GET", "/api/sessions/" + session.id()
                    + "/traces/" + TRACE_ID + "/spans/0000000000000009/calls",
                    Map.of(), new byte[0]);
            Router.Handler handler = router.match(request);
            assertNotNull(handler);
            try {
                assertEquals(404, handler.handle(request).status());
            } catch (RuntimeException expected) {
                assertTrue(expected.getMessage().contains("Span not found"), expected.getMessage());
            }
        }
    }

    @Test
    void exactFieldsPreserveValuesBeyondJavascriptIntegerPrecision() throws Exception {
        long value = 9_007_199_254_740_993L;
        Path file = dir.resolve("exact.vlxsnap");
        try (SnapshotWriter writer = new SnapshotWriter(file)) {
            writer.putMeta("trace.continued", Long.toString(value));
            int name = writer.internString("work");
            try (var spans = writer.beginTraceSpans()) {
                spans.add(value, TRACE_HI, TRACE_LO, FRONT_SPAN, 0, value, 1,
                        -1, name, 0, VlxFormat.TRACE_FLAG_WAIT_MEASURED);
            }
        }
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(file.toString());
            Router router = routerFor(sessions);
            Map<String, Object> list = get(router, "/api/sessions/" + session.id() + "/traces");
            assertEquals(Long.toString(value), list.get("continuedExact"));
            Map<?, ?> row = (Map<?, ?>) ((List<?>) list.get("traces")).get(0);
            assertEquals(Long.toString(value), row.get("startNanosExact"));
            assertEquals(Long.toString(value), row.get("localSpanNanosExact"));
            Map<String, Object> detail = get(router, "/api/sessions/" + session.id() + "/traces/" + TRACE_ID);
            Map<?, ?> span = (Map<?, ?>) ((List<?>) detail.get("spans")).get(0);
            assertEquals(Long.toString(value), span.get("durationNanosExact"));
            assertEquals(Long.toString(value - 1), span.get("busyNanosExact"));
            assertEquals("1", span.get("waitNanosExact"));
        }
    }

    private static Router routerFor(SessionManager sessions) {
        Router router = new Router();
        new TraceApi(sessions).register(router);
        return router;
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
    @Test void waitSummaryPreservesAliasesAndExposesMissingMeasurements() throws Exception {
        int[] flags={0,VlxFormat.TRACE_FLAG_WAIT_MEASURED,VlxFormat.TRACE_FLAG_WAIT_MEASURED|VlxFormat.TRACE_FLAG_WAIT_INCOMPLETE};
        try(var sessions=new SessionManager()) {
            Router router=new Router();new TraceApi(sessions).register(router);
            for(int k=0;k<flags.length;k++) {
                Path file=dir.resolve("wait-state-"+k+".vlxsnap");
                try(var w=new SnapshotWriter(file)){int name=w.internString("work");try(var spans=w.beginTraceSpans()){spans.add(1,TRACE_HI,TRACE_LO,FRONT_SPAN,0,100,20,-1,name,0,flags[k]);}}
                Session session=sessions.open(file.toString());
                HttpRequest req=new HttpRequest("GET","/api/sessions/"+session.id()+"/traces/"+TRACE_ID,Map.of(),new byte[0]);
                Map<String,Object> detail=JsonParser.parseObject(new String(router.match(req).handle(req).body(),StandardCharsets.UTF_8));
                assertEquals(80L,detail.get("busyNanos"));assertEquals(20L,detail.get("waitNanos"));assertEquals(false,detail.get("cpuTimeMeasured"));
                assertEquals(k!=0,detail.get("waitMeasured"));assertEquals(k==1,detail.get("waitComplete"));
                assertEquals(k==1?"80":null,detail.get("uncoveredWallNanos"));
            }
        }
    }
}
