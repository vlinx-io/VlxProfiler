package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link InspectionsApi}.
 *
 * <p>Focuses on the closed loop between Inspections and the Heap Walker: passing a finding's
 * {@code steps} specification directly to the Heap Walker must resolve the exact same object set
 * so users can drill down seamlessly from any inspection finding.
 *
 * <p>The synthetic heap contains two 2 MB {@code byte[]} arrays and three 10%-filled
 * {@code Object[1000]} arrays, matching the hand-verified counts and byte totals in
 * {@code vlx-engine}'s {@code InspectionsTest}.
 */
class InspectionsApiTest {

    @TempDir
    Path dir;

    private static final long BIG = 2L * 1024 * 1024;
    private static final int SPARSE_COUNT = 3;
    private static final int SPARSE_CAPACITY = 1000;
    private static final int SPARSE_FILLED = 100;
    private static final long SPARSE_SHALLOW = 16 + (long) SPARSE_CAPACITY * 4;

    /*
     *   0 Holder(32) [GC root] -+-> 1 byte[](2 MB)   large array
     *                           +-> 2 byte[](2 MB)   large array
     *                           +-> 3,4,5 Object[1000] (100 slots filled each)   sparse arrays
     *                           +-> 6 Object[100] (full, baseline calibration)
     *   Elements of 3..6 point to 7..106 (100 Leaf(16) instances)
     *   107 String(24) included so duplicate-strings hits the "missing primitive data" path
     *                  rather than returning early due to zero String instances in the heap.
     */
    private Path writeHeap() throws IOException {
        Path file = dir.resolve("inspection.vlxsnap");
        int firstLeaf = 7;
        int oneString = firstLeaf + SPARSE_FILLED;
        int objectCount = oneString + 1;

        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21");
            int bytes = w.internClass("[B", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY | ClassTable.FLAG_PRIMITIVE_ARRAY);
            int array = w.internClass("[Ljava/lang/Object;", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY);
            int leaf = w.internClass("com/demo/Leaf", "app", 16, -1, 0);
            int holder = w.internClass("com/demo/Holder", "app", 32, -1, 0);
            int string = w.internClass("java/lang/String", "bootstrap", 24, -1, 0);

            int[] classOf = new int[objectCount];
            long[] shallow = new long[objectCount];
            int[][] refs = new int[objectCount][];

            classOf[0] = holder;
            shallow[0] = 32;
            refs[0] = new int[]{1, 2, 3, 4, 5, 6, oneString};
            classOf[1] = bytes;
            shallow[1] = BIG;
            refs[1] = new int[0];
            classOf[2] = bytes;
            shallow[2] = BIG;
            refs[2] = new int[0];

            int[] filled = new int[SPARSE_FILLED];
            for (int i = 0; i < SPARSE_FILLED; i++) {
                filled[i] = firstLeaf + i;
            }
            for (int i = 3; i <= 5; i++) {
                classOf[i] = array;
                shallow[i] = SPARSE_SHALLOW;
                refs[i] = filled;
            }
            classOf[6] = array;
            shallow[6] = 16 + (long) SPARSE_FILLED * 4;
            refs[6] = filled;
            for (int i = 0; i < SPARSE_FILLED; i++) {
                classOf[firstLeaf + i] = leaf;
                shallow[firstLeaf + i] = 16;
                refs[firstLeaf + i] = new int[0];
            }
            classOf[oneString] = string;
            shallow[oneString] = 24;
            refs[oneString] = new int[0];

            long totalRefs = 0;
            for (int[] out : refs) {
                totalRefs += out.length;
            }
            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(objectCount)) {
                long refStart = 0;
                for (int i = 0; i < objectCount; i++) {
                    ow.add(classOf[i], shallow[i], refStart, refs[i].length,
                            i == 0 ? HeapGraph.FLAG_GC_ROOT : 0);
                    refStart += refs[i].length;
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(totalRefs)) {
                for (int i = 0; i < objectCount; i++) {
                    boolean isArray = classOf[i] == array;
                    for (int to : refs[i]) {
                        rw.add(to, isArray ? VlxFormat.REF_ARRAY_ELEMENT : VlxFormat.REF_FIELD, 0);
                    }
                }
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, -1, -1);
            }
        }
        return file;
    }

    private interface Body {
        void run(Router router, String base) throws Exception;
    }

    private void onSession(Body body) throws Exception {
        Path snapshot = writeHeap();
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(snapshot.toString());
            Router router = new Router();
            new HeapApi(sessions).register(router);
            new HeapWalkerApi(sessions).register(router);
            new InspectionsApi(sessions).register(router);
            body.run(router, "/api/sessions/" + session.id());
        }
    }

    @Test
    void listsAllInspectionsWithEstimatedSavings() throws Exception {
        onSession((router, base) -> {
            Map<String, Object> body = get(router, base + "/inspections");
            List<?> list = (List<?>) body.get("inspections");
            // Six built-in inspections: large arrays, sparse arrays, retained thread locals,
            // duplicate strings, empty collections, and class loaders.
            // Unavailable inspections must still be listed so missing capture data is not mistaken for a clean heap.
            assertEquals(6, list.size(), "All six inspections should be listed, including unavailable ones");
            assertFalse((Boolean) body.get("heapPrimitives"), "Snapshot does not include heap primitives");

            Map<?, ?> large = byId(list, "large-arrays");
            assertTrue((Boolean) large.get("available"));
            assertEquals(2 * BIG, num(large, "savings"));
            assertEquals(1L, num(large, "findingCount"));

            // Total savings across the response must equal the sum of per-inspection savings.
            long sum = 0;
            for (Object raw : list) {
                sum += num((Map<?, ?>) raw, "savings");
            }
            assertEquals(sum, num(body, "totalSavings"));
        });
    }

    @Test
    void unavailableInspectionsExplainReasonAndReportZeroSavings() throws Exception {
        onSession((router, base) -> {
            List<?> list = (List<?>) get(router, base + "/inspections").get("inspections");
            for (String id : new String[]{"duplicate-strings", "empty-collections"}) {
                Map<?, ?> report = byId(list, id);
                assertFalse((Boolean) report.get("available"), id);
                assertTrue(((String) report.get("unavailableReason")).contains("heap.primitives"),
                        "Should explain which capture option to enable: " + report.get("unavailableReason"));
                assertEquals(0L, num(report, "savings"));
                assertEquals(0L, num(report, "findingCount"));
            }
        });
    }

    @Test
    void findingStepsResolveIdenticalObjectSetInHeapWalker() throws Exception {
        onSession((router, base) -> {
            List<?> list = (List<?>) get(router, base + "/inspections").get("inspections");
            int checked = 0;
            for (Object raw : list) {
                Map<?, ?> report = (Map<?, ?>) raw;
                Object rawFindings = report.get("findings");
                List<?> findings = rawFindings == null ? List.of() : (List<?>) rawFindings;
                for (Object rawFinding : findings) {
                    Map<?, ?> finding = (Map<?, ?>) rawFinding;
                    String steps = (String) finding.get("steps");
                    assertNotNull(steps);

                    Map<String, Object> chainBody =
                            get(router, base + "/heap/walker?steps=" + enc(steps));
                    List<?> chain = (List<?>) chainBody.get("chain");
                    assertEquals(1, chain.size(), steps);
                    Map<?, ?> step = (Map<?, ?>) chain.get(0);
                    assertEquals(num(finding, "listed"), num(step, "objects"), steps);
                    assertEquals(num(finding, "shallow"), num(step, "shallow"), steps);
                    assertEquals(finding.get("title"), step.get("title"),
                            "Breadcrumb step title should match the finding title");
                    checked++;
                }
            }
            assertTrue(checked >= 2, "Expected at least 2 findings to be verified, got " + checked);
        });
    }

    @Test
    void findingStepsSupportFurtherHeapWalkerRefinement() throws Exception {
        onSession((router, base) -> {
            // Sparse arrays finding -> incoming references holding those arrays
            String steps = "inspection:sparse-arrays/0|in";
            Map<String, Object> body = get(router, base + "/heap/walker?steps=" + enc(steps));
            List<?> chain = (List<?>) body.get("chain");
            assertEquals(2, chain.size());
            // All three sparse arrays are referenced by Holder
            assertEquals(1L, num((Map<?, ?>) chain.get(1), "objects"));
        });
    }

    @Test
    void repeatedRequestsReturnIdenticalInspectionOutput() throws Exception {
        onSession((router, base) -> {
            // Finding indices are embedded in URLs, so repeated queries on the same snapshot must be deterministic.
            String first = raw(router, base + "/inspections");
            String second = raw(router, base + "/inspections");
            assertEquals(first, second);
        });
    }

    @Test
    void detailEndpointMatchesListEntry() throws Exception {
        onSession((router, base) -> {
            Map<String, Object> single = get(router, base + "/inspections/large-arrays");
            Map<?, ?> inList = byId((List<?>) get(router, base + "/inspections").get("inspections"),
                    "large-arrays");
            assertEquals(inList.get("title"), single.get("title"));
            assertEquals(num(inList, "savings"), num(single, "savings"));
            assertEquals(((List<?>) inList.get("findings")).size(),
                    ((List<?>) single.get("findings")).size());
        });
    }

    @Test
    void unknownInspectionReturns404() throws Exception {
        onSession((router, base) -> assertEquals(404, status(router, base + "/inspections/no-such")));
    }

    // ---------------- Helpers ----------------

    private static Map<?, ?> byId(List<?> list, String id) {
        for (Object raw : list) {
            Map<?, ?> report = (Map<?, ?>) raw;
            if (id.equals(report.get("id"))) {
                return report;
            }
        }
        throw new AssertionError("Inspection not found in list: " + id);
    }

    private static String enc(String spec) {
        return URLEncoder.encode(spec, StandardCharsets.UTF_8);
    }

    private static long num(Map<?, ?> row, String key) {
        Object value = row.get(key);
        assertNotNull(value, "Missing field '" + key + "' in row: " + row);
        return ((Number) value).longValue();
    }

    private static String raw(Router router, String path) throws Exception {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
        Router.Handler handler = router.match(request);
        assertNotNull(handler, "No route matched: " + path);
        HttpResponse response = handler.handle(request);
        assertEquals(200, response.status(), path);
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private static Map<String, Object> get(Router router, String path) throws Exception {
        return JsonParser.parseObject(raw(router, path));
    }

    private static int status(Router router, String path) {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
        Router.Handler handler = router.match(request);
        if (handler == null) {
            return 404;
        }
        try {
            return handler.handle(request).status();
        } catch (io.vlinx.profiler.server.http.HttpException e) {
            return e.status();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
