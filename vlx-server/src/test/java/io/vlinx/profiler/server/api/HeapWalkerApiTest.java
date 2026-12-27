package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpException;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link HeapWalkerApi}.
 *
 * <p>Verifies that encoding the full selection chain in the URL query string (including brackets
 * and pipe delimiters) round-trips cleanly through percent-encoding and produces identical metrics,
 * ensuring URL refresh and link sharing work reliably.
 *
 * <p>The synthetic heap mirrors a cache leak: a {@code Cache} holds an {@code ArrayList} whose
 * backing {@code Object[]} references three 4 KB {@code byte[]} arrays, alongside an unrelated
 * holder referencing a 1 KB {@code byte[]}. Dominator relationships and retained sizes match the
 * hand-verified fixture in {@code vlx-engine}'s {@code HeapWalkerTest}.
 */
class HeapWalkerApiTest {

    @TempDir
    Path dir;

    private static final int ARRAY_CLS = 2;

    private Path writeCacheHeap() throws IOException {
        Path file = dir.resolve("cache.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.1");
            int cache = w.internClass("com/demo/Cache", "app", 32, -1, 0);
            int list = w.internClass("java/util/ArrayList", "bootstrap", 24, -1, 0);
            int array = w.internClass("[Ljava/lang/Object;", "bootstrap", 0, -1, ClassTable.FLAG_ARRAY);
            int bytes = w.internClass("[B", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY | ClassTable.FLAG_PRIMITIVE_ARRAY);
            int other = w.internClass("com/demo/Unrelated", "app", 16, -1, 0);

            int itemsField = w.internString("items");
            int dataField = w.internString("elementData");
            int payloadField = w.internString("payload");

            int[] classOf = {cache, list, array, bytes, bytes, bytes, other, bytes};
            long[] shallow = {32, 24, 40, 4096, 4096, 4096, 16, 1024};
            int[][] refs = {{1}, {2}, {3, 4, 5}, {}, {}, {}, {7}, {}};

            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(classOf.length)) {
                long refStart = 0;
                for (int i = 0; i < classOf.length; i++) {
                    int flags = (i == 0 || i == 6) ? HeapGraph.FLAG_GC_ROOT : 0;
                    ow.add(classOf[i], shallow[i], refStart, refs[i].length, flags);
                    refStart += refs[i].length;
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(6)) {
                rw.add(1, VlxFormat.REF_FIELD, itemsField);
                rw.add(2, VlxFormat.REF_FIELD, dataField);
                rw.add(3, VlxFormat.REF_ARRAY_ELEMENT, 0);
                rw.add(4, VlxFormat.REF_ARRAY_ELEMENT, 0);
                rw.add(5, VlxFormat.REF_ARRAY_ELEMENT, 0);
                rw.add(7, VlxFormat.REF_FIELD, payloadField);
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
                rr.add(6, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
            }
        }
        return file;
    }

    private interface Body {
        void run(Router router, String base) throws Exception;
    }

    private void onSession(Body body) throws Exception {
        Path snapshot = writeCacheHeap();
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(snapshot.toString());
            Router router = new Router();
            new HeapApi(sessions).register(router);
            new HeapWalkerApi(sessions).register(router);
            body.run(router, "/api/sessions/" + session.id());
        }
    }

    @Test
    void encodedSelectionChainRoundTripsWithIdenticalMetrics() throws Exception {
        onSession((router, base) -> {
            String spec = "classname:byte[]|in:" + ARRAY_CLS + "|in";
            Map<String, Object> body = get(router, base + "/heap/walker?steps=" + enc(spec));
            assertEquals(spec, body.get("steps"), "Decoded chain must match the original spec");

            List<?> chain = (List<?>) body.get("chain");
            assertEquals(3, chain.size());

            Map<?, ?> first = (Map<?, ?>) chain.get(0);
            assertEquals("All instances of byte[]", first.get("title"));
            assertEquals(4L, num(first, "objects"));
            assertEquals(13312L, num(first, "shallow"));
            assertEquals(13312L, num(first, "retained"));

            Map<?, ?> second = (Map<?, ?>) chain.get(1);
            assertEquals(1L, num(second, "objects"));
            assertEquals(12328L, num(second, "retained"));
            assertEquals("Incoming references from java.lang.Object[]", second.get("title"));

            Map<?, ?> third = (Map<?, ?>) chain.get(2);
            assertEquals(1L, num(third, "objects"));
            assertEquals(12352L, num(third, "retained"));
        });
    }

    @Test
    void backtrackingTruncatesTrailingStepsWithoutChangingPrefixMetrics() throws Exception {
        onSession((router, base) -> {
            String deep = "classname:byte[]|in:" + ARRAY_CLS + "|in|retained";
            List<?> full = (List<?>) get(router, base + "/heap/walker?steps=" + enc(deep)).get("chain");
            assertEquals(4, full.size());

            String back = "classname:byte[]|in:" + ARRAY_CLS;
            List<?> shorter = (List<?>) get(router, base + "/heap/walker?steps=" + enc(back)).get("chain");
            assertEquals(2, shorter.size());
            for (int i = 0; i < 2; i++) {
                assertEquals(full.get(i), shorter.get(i), "Step " + i + " must remain identical after backtracking");
            }
        });
    }

    @Test
    void emptyChainIsValidAndSelectsNoObjects() throws Exception {
        onSession((router, base) -> {
            Map<String, Object> body = get(router, base + "/heap/walker");
            assertTrue(((List<?>) body.get("chain")).isEmpty());
            assertEquals(8L, num(body, "heapObjects"));
            assertTrue(((List<?>) get(router, base + "/heap/walker/objects").get("objects")).isEmpty());
        });
    }

    @Test
    void objectListSupportsPaginationAndSorting() throws Exception {
        onSession((router, base) -> {
            String spec = enc("classname:byte[]");
            Map<String, Object> page = get(router, base + "/heap/walker/objects?steps=" + spec + "&limit=2");
            assertEquals(4L, num(page, "total"), "total reflects the entire object set size, not the current page size");
            List<?> rows = (List<?>) page.get("objects");
            assertEquals(2, rows.size());
            assertEquals(4096L, num((Map<?, ?>) rows.get(0), "retained"));
            assertEquals("byte[]", ((Map<?, ?>) rows.get(0)).get("className"));

            Map<String, Object> second = get(router,
                    base + "/heap/walker/objects?steps=" + spec + "&limit=2&offset=2");
            assertEquals(2, ((List<?>) second.get("objects")).size());

            Map<String, Object> byId = get(router,
                    base + "/heap/walker/objects?steps=" + spec + "&sort=id");
            List<?> ids = (List<?>) byId.get("objects");
            assertEquals(3L, num((Map<?, ?>) ids.get(0), "oid"));
        });
    }

    @Test
    void mergedReferenceViewsAggregateByClass() throws Exception {
        onSession((router, base) -> {
            String bytes = enc("classname:byte[]");

            List<?> in = (List<?>) get(router,
                    base + "/heap/walker/refs?steps=" + bytes + "&direction=in").get("rows");
            Map<?, ?> array = row(in, "java.lang.Object[]");
            assertEquals(1L, num(array, "count"));
            assertEquals(3L, num(array, "edges"), "Three array element reference edges");
            assertEquals(12328L, num(array, "retained"));
            assertTrue(((List<?>) row(in, "com.demo.Unrelated").get("fields")).contains("payload"));

            List<?> dominating = (List<?>) get(router,
                    base + "/heap/walker/refs?steps=" + bytes + "&direction=dominating").get("rows");
            assertEquals(3L, num(row(dominating, "java.lang.Object[]"), "edges"));

            List<?> out = (List<?>) get(router,
                    base + "/heap/walker/refs?steps=" + enc("class:0") + "&direction=out").get("rows");
            Map<?, ?> list = row(out, "java.util.ArrayList");
            assertEquals(1L, num(list, "count"));
            assertTrue(((List<?>) list.get("fields")).contains("items"));
        });
    }

    @Test
    void dominatingViewSeparatesObjectsHeldDirectlyByGcRoots() throws Exception {
        onSession((router, base) -> {
            List<?> rows = (List<?>) get(router,
                    base + "/heap/walker/refs?steps=" + enc("objects:0,6") + "&direction=dominating").get("rows");
            assertEquals(1, rows.size());
            assertEquals("(Held directly by GC root)", ((Map<?, ?>) rows.get(0)).get("name"));
            assertEquals(-1L, num((Map<?, ?>) rows.get(0), "classId"), "GC root bucket does not correspond to a class");
        });
    }

    @Test
    void classBreakdownGroupsCurrentSetByClass() throws Exception {
        onSession((router, base) -> {
            List<?> rows = (List<?>) get(router,
                    base + "/heap/walker/classes?steps=" + enc("objects:0|retained")).get("classes");
            assertEquals(4, rows.size(), "Cache, ArrayList, Object[], byte[]");
            Map<?, ?> bytes = row(rows, "byte[]");
            assertEquals(3L, num(bytes, "count"));
            assertEquals(12288L, num(bytes, "shallow"));
        });
    }

    @Test
    void gcRootPathsIdentifyHolderChain() throws Exception {
        onSession((router, base) -> {
            Map<String, Object> body = get(router,
                    base + "/heap/walker/gcroots?steps=" + enc("classname:byte[]") + "&limit=1");
            List<?> paths = (List<?>) body.get("paths");
            assertEquals(1, paths.size());
            Map<?, ?> first = (Map<?, ?>) paths.get(0);
            assertEquals(Boolean.TRUE, first.get("found"));

            List<?> hops = (List<?>) first.get("path");
            // Root -> Cache -> ArrayList -> Object[] -> byte[]; the first hop is the root holder.
            assertEquals("com.demo.Cache", ((Map<?, ?>) hops.get(0)).get("className"));
            assertEquals(Boolean.TRUE, ((Map<?, ?>) hops.get(0)).get("root"));
            assertEquals("byte[]", ((Map<?, ?>) hops.get(hops.size() - 1)).get("className"));
            assertEquals("items", ((Map<?, ?>) hops.get(1)).get("field"));
        });
    }

    @Test
    void multipleRoutesToGcRootsReturnedWithoutFabricatingExtras() throws Exception {
        onSession((router, base) -> {
            // The three byte[] arrays hang under Object[] -> ArrayList -> Cache with only one root,
            // so only one route exists even when routes=5 is requested.
            Map<String, Object> body = get(router,
                    base + "/heap/walker/gcroots?steps=" + enc("classname:byte[]") + "&limit=1&routes=5");
            List<?> paths = (List<?>) body.get("paths");
            assertEquals(1, paths.size());
            assertEquals(0L, num((Map<?, ?>) paths.get(0), "route"));

            // When two roots each hold an object in the set, both routes must be returned.
            Map<String, Object> both = get(router,
                    base + "/heap/walker/gcroots?steps=" + enc("objects:3,7") + "&limit=2&routes=3");
            List<?> two = (List<?>) both.get("paths");
            assertEquals(2, two.size());
            assertEquals("com.demo.Cache", head((Map<?, ?>) two.get(0)));
            assertEquals("com.demo.Unrelated", head((Map<?, ?>) two.get(1)));
        });
    }

    @Test
    void classLoaderListIncludesClassAndInstanceCounts() throws Exception {
        onSession((router, base) -> {
            List<?> loaders = (List<?>) get(router, base + "/heap/loaders").get("loaders");
            assertEquals(2, loaders.size());
            Map<?, ?> bootstrap = row(loaders, "bootstrap");
            assertEquals(3L, num(bootstrap, "classes"));
            assertEquals(6L, num(bootstrap, "instances"));

            Map<String, Object> chain = get(router, base + "/heap/walker?steps=" + enc("loader:app"));
            Map<?, ?> step = (Map<?, ?>) ((List<?>) chain.get("chain")).get(0);
            assertEquals(2L, num(step, "objects"));
            assertEquals("All instances loaded by app", step.get("title"));
        });
    }

    @Test
    void classHistogramFormatsArrayClassesInJavaSourceSyntax() throws Exception {
        onSession((router, base) -> {
            List<?> classes = (List<?>) get(router, base + "/heap/classes").get("classes");
            assertNotNull(row(classes, "byte[]"), "JVM descriptor [B should be formatted as byte[]");
            assertNotNull(row(classes, "java.lang.Object[]"));
        });
    }

    @Test
    void invalidSelectionChainParametersReturnBadRequest() throws Exception {
        onSession((router, base) -> {
            assertEquals(400, status(router, base + "/heap/walker?steps=" + enc("nosuchstep")));
            assertEquals(400, status(router, base + "/heap/walker?steps=" + enc("in|class:1")),
                    "First step cannot be a relative refinement step");
            assertEquals(400, status(router, base + "/heap/walker?steps=" + enc("classname:com.nowhere.Nope")));
            assertEquals(400, status(router, base + "/heap/walker/refs?steps="
                    + enc("class:0") + "&direction=sideways"));
            assertEquals(400, status(router, base + "/heap/walker/objects?steps="
                    + enc("class:0") + "&sort=color"));
        });
    }

    @Test
    void endpointsReturnNotFoundWhenSnapshotHasNoHeapData() throws Exception {
        Path snapshot = dir.resolve("noheap.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.setBaseNanos(0);
            w.addThread("main", "main", 1, 0, 0);
        }
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(snapshot.toString());
            Router router = new Router();
            new HeapApi(sessions).register(router);
            new HeapWalkerApi(sessions).register(router);
            assertEquals(404, status(router, "/api/sessions/" + session.id() + "/heap/walker"));
        }
    }

    @Test
    void repeatedQueriesReuseCachedWalkerAndPrefixSteps() throws Exception {
        onSession((router, base) -> {
            String spec = enc("classname:byte[]|in");
            Map<String, Object> first = get(router, base + "/heap/walker?steps=" + spec);
            Map<String, Object> again = get(router, base + "/heap/walker?steps=" + spec);
            assertEquals(first, again);
            // Branching in another direction preserves the cached prefix step metrics.
            Map<String, Object> other = get(router, base + "/heap/walker?steps=" + enc("classname:byte[]|dom"));
            assertEquals(((List<?>) first.get("chain")).get(0), ((List<?>) other.get("chain")).get(0));
        });
    }

    /** Returns the class name of the first hop (the GC root object) in a path. */
    private static String head(Map<?, ?> path) {
        List<?> hops = (List<?>) path.get("path");
        return (String) ((Map<?, ?>) hops.get(0)).get("className");
    }

    private static String enc(String spec) {
        return URLEncoder.encode(spec, StandardCharsets.UTF_8);
    }

    private static long num(Map<?, ?> row, String key) {
        Object value = row.get(key);
        assertNotNull(value, "Missing field '" + key + "' in row: " + row);
        return ((Number) value).longValue();
    }

    private static Map<?, ?> row(List<?> rows, String name) {
        for (Object raw : rows) {
            Map<?, ?> row = (Map<?, ?>) raw;
            if (name.equals(row.get("name")) || name.equals(row.get("className"))) {
                return row;
            }
        }
        throw new AssertionError("No row matching '" + name + "' in: " + rows);
    }

    private static Map<String, Object> get(Router router, String path) throws Exception {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
        Router.Handler handler = router.match(request);
        assertNotNull(handler, "No route matched: " + path);
        HttpResponse response = handler.handle(request);
        assertEquals(200, response.status(), path + " expected HTTP 200, got "
                + new String(response.body(), StandardCharsets.UTF_8));
        return JsonParser.parseObject(new String(response.body(), StandardCharsets.UTF_8));
    }

    private static int status(Router router, String path) {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
        Router.Handler handler = router.match(request);
        assertNotNull(handler, "No route matched: " + path);
        HttpException e = assertThrows(HttpException.class, () -> handler.handle(request),
                path + " should have failed");
        assertFalse(e.getMessage() == null || e.getMessage().isBlank(), "Error message must not be blank");
        return e.status();
    }
}
