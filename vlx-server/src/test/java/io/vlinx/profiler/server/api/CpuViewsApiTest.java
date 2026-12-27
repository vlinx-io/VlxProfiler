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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HTTP API verification for CPU Method Filters, view filtering, Call Graph, and Outliers.
 *
 * <p>Uses a synthetic web-application snapshot with six Spring framework frames above two
 * application methods plus an unwind pseudo-frame.
 */
class CpuViewsApiTest {

    @TempDir
    Path dir;

    private static final long MS = 1_000_000L;

    private static final String[] FRAMEWORK = {
            "org/springframework/boot/SpringApplication|run",
            "org/springframework/web/servlet/DispatcherServlet|doDispatch",
            "org/springframework/web/servlet/HandlerAdapter|handle",
            "org/springframework/web/method/InvocableHandlerMethod|invoke",
            "org/springframework/aop/framework/CglibAopProxy|intercept",
            "org/springframework/transaction/interceptor/TransactionInterceptor|invoke",
    };

    /** Six framework frames + two application methods + one sampler unwind pseudo-frame. */
    private Path writeWebAppSnapshot() throws Exception {
        Path file = dir.resolve("webapp.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            w.putMeta("recording.durationNanos", "1000000000");
            w.putMeta("sampling.intervalNanos", "10000000");
            int thread = w.addThread("http-nio-8080-exec-1", "main", 1, 0, 0);

            int main = w.internMethod("com/example/shop/ShopApplication", "main",
                    "([Ljava/lang/String;)V", "ShopApplication.java", 0);
            int[] fw = new int[FRAMEWORK.length];
            for (int i = 0; i < FRAMEWORK.length; i++) {
                String[] parts = FRAMEWORK[i].split("\\|");
                fw[i] = w.internMethod(parts[0], parts[1], "()V", "X.java", 0);
            }
            int settle = w.internMethod("com/example/shop/OrderService", "settle", "()V", "OrderService.java", 0);
            int price = w.internMethod("com/example/shop/PriceCalculator", "compute", "()J", "PriceCalculator.java", 0);
            int ghost = w.internMethod("vlx/Unwind", "unknownJavaState", "()V", null, 0);

            // Paths written bottom-to-top; reverse because internStack expects top-of-stack first
            int deep = w.internStack(reverse(new int[]{main, fw[0], fw[1], fw[2], fw[3], fw[4], fw[5], settle, price}),
                    new int[9]);
            int shallow = w.internStack(reverse(new int[]{main, fw[0], fw[1], settle}), new int[4]);
            int ghosted = w.internStack(reverse(new int[]{main, fw[0], ghost}), new int[3]);

            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                // 20 consecutive samples in price, a gap in shallow, then 2 more samples: two dwell episodes
                for (int i = 0; i < 20; i++) {
                    cpu.add(i * 10 * MS, thread, deep, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
                }
                for (int i = 20; i < 25; i++) {
                    cpu.add(i * 10 * MS, thread, shallow, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
                }
                for (int i = 25; i < 27; i++) {
                    cpu.add(i * 10 * MS, thread, deep, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
                }
                for (int i = 27; i < 30; i++) {
                    cpu.add(i * 10 * MS, thread, ghosted, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
                }
            }
        }
        return file;
    }

    private static int[] reverse(int[] a) {
        int[] out = new int[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = a[a.length - 1 - i];
        }
        return out;
    }

    private interface Check {
        void run(Router router, String base) throws Exception;
    }

    private void withSnapshot(Check check) throws Exception {
        Path file = writeWebAppSnapshot();
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(file.toString());
            Router router = new Router();
            new CpuApi(sessions).register(router);
            check.run(router, "/api/sessions/" + session.id());
        }
    }

    @Test
    void methodFiltersCollapseFrameworkFramesIntoSingleEntryNode() throws Exception {
        withSnapshot((router, base) -> {
            List<?> unfiltered = (List<?>) get(router, base + "/cpu/tree").get("nodes");
            assertTrue(names(unfiltered).stream().anyMatch(n -> n.startsWith("org.springframework")),
                    "All six framework frames should appear when unfiltered");
            assertEquals(6, names(unfiltered).stream()
                    .filter(n -> n.startsWith("org.springframework")).distinct().count());

            Map<String, Object> tree = get(router, base
                    + "/cpu/tree?filters=profiled:com.example;ignored:vlx.Unwind");
            assertEquals(Boolean.TRUE, tree.get("filtered"));
            List<String> names = names((List<?>) tree.get("nodes"));

            List<String> framework = names.stream()
                    .filter(n -> n.startsWith("org.springframework")).toList();
            assertEquals(1, framework.size(), "Six framework frames should collapse into one node, got " + framework);
            assertEquals("org.springframework.boot.SpringApplication.run", framework.get(0),
                    "Collapsed node should retain the first entry method into the framework");

            for (String n : names) {
                assertTrue(n.startsWith("com.example") || n.startsWith("org.springframework"),
                        "Only application code and the single collapsed framework entry should remain, got " + n);
            }
            assertFalse(names.stream().anyMatch(n -> n.startsWith("vlx.")), "Unwind pseudo-frame should be ignored");
        });
    }

    @Test
    void viewFilterSupportsAllFourMatchModes() throws Exception {
        withSnapshot((router, base) -> {
            String path = base + "/cpu/hotspots?aggregation=method&view=";
            assertTrue(hotspotNames(router, path + "PriceCalculator").stream()
                    .allMatch(n -> n.contains("PriceCalculator")), "Default match mode is substring contains");

            List<String> starts = hotspotNames(router, path + "com.example&viewMode=starts");
            assertFalse(starts.isEmpty());
            assertTrue(starts.stream().allMatch(n -> n.startsWith("com.example")));
            assertFalse(starts.stream().anyMatch(n -> n.startsWith("org.springframework")));

            List<String> ends = hotspotNames(router, path + ".settle&viewMode=ends");
            assertEquals(1, ends.size());
            assertEquals("com.example.shop.OrderService.settle", ends.get(0));

            List<String> equals = hotspotNames(router,
                    path + "com.example.shop.PriceCalculator.compute&viewMode=equals");
            assertEquals(1, equals.size());
            assertEquals("com.example.shop.PriceCalculator.compute", equals.get(0));

            List<String> nothing = hotspotNames(router, path + "com.example&viewMode=equals");
            assertTrue(nothing.isEmpty(), "Exact match must not accept prefixes");
        });
    }

    @Test
    void viewFilterPreservesAncestorPathsToMatchingTreeNodes() throws Exception {
        withSnapshot((router, base) -> {
            List<String> names = names((List<?>) get(router,
                    base + "/cpu/tree?view=PriceCalculator").get("nodes"));
            assertTrue(names.contains("com.example.shop.PriceCalculator.compute"));
            assertTrue(names.contains("com.example.shop.ShopApplication.main"),
                    "Ancestors on the path to matching nodes must be retained");
            assertFalse(names.contains("com.example.shop.OrderService.settle")
                            && names.stream().filter(n -> n.equals("com.example.shop.OrderService.settle")).count() > 1,
                    "Branches not leading to a matching node must be pruned");
        });
    }

    @Test
    void callGraphMergesDuplicateMethodsAndHidesLowWeightEdges() throws Exception {
        withSnapshot((router, base) -> {
            Map<String, Object> all = get(router, base + "/cpu/graph?minEdge=0");
            List<?> nodes = (List<?>) all.get("nodes");
            assertEquals(names(nodes).size(), names(nodes).stream().distinct().count(),
                    "Each method must appear at most once in the Call Graph");
            assertEquals(0L, ((Number) all.get("hiddenEdges")).longValue());

            // main -> framework carries 100%, framework -> unwind pseudo-frame carries 10%; pruned at minEdge=20
            Map<String, Object> pruned = get(router, base + "/cpu/graph?minEdge=20");
            assertTrue(((Number) pruned.get("hiddenEdges")).intValue() > 0);
            assertTrue(((Number) pruned.get("hiddenEdgeWeight")).longValue() > 0,
                    "Hidden edge weight should be reported");
            assertEquals(300 * MS, ((Number) all.get("totalWeight")).longValue());
            assertEquals(60 * MS, ((Number) pruned.get("minEdgeWeight")).longValue(),
                    "Threshold equals totalWeight * 20%");

            // Layer ordering: callers reside in higher layers (smaller layer numbers) than callees
            Map<String, Integer> layer = new java.util.HashMap<>();
            for (Object o : (List<?>) all.get("nodes")) {
                Map<?, ?> node = (Map<?, ?>) o;
                layer.put((String) node.get("name"), ((Number) node.get("layer")).intValue());
            }
            assertEquals(0, layer.get("com.example.shop.ShopApplication.main").intValue());
            assertTrue(layer.get("com.example.shop.PriceCalculator.compute")
                    > layer.get("com.example.shop.OrderService.settle"));
        });
    }

    @Test
    void outliersReportIncludesEstimationMetadataAndSortsByFactor() throws Exception {
        withSnapshot((router, base) -> {
            Map<String, Object> report = get(router, base + "/cpu/outliers");
            assertEquals(Boolean.TRUE, report.get("estimated"), "Outliers response must declare sample-based estimation");
            assertEquals(10 * MS, ((Number) report.get("intervalNanos")).longValue());
            assertTrue(((Number) report.get("gapNanos")).longValue() > 0);

            Map<?, ?> price = row((List<?>) report.get("methods"),
                    "com.example.shop.PriceCalculator.compute");
            // Two episodes of 20 samples and 2 samples separated by 5 shallow samples
            assertEquals(2L, ((Number) price.get("episodes")).longValue());
            assertEquals(200 * MS, ((Number) price.get("max")).longValue());
            assertEquals(20 * MS, ((Number) price.get("min")).longValue());
            assertEquals(110 * MS, ((Number) price.get("mean")).longValue());
            // (200 - 110) / 110
            assertEquals(0.818, ((Number) price.get("factor")).doubleValue(), 0.001);
            assertEquals(16, ((List<?>) price.get("histogram")).size());

            List<?> methods = (List<?>) report.get("methods");
            double previous = Double.MAX_VALUE;
            for (Object o : methods) {
                double factor = ((Number) ((Map<?, ?>) o).get("factor")).doubleValue();
                assertTrue(factor <= previous, "Outliers must be ordered by descending factor");
                previous = factor;
            }
        });
    }

    @Test
    void hotSpotsCanExpandIntoBacktraceCallers() throws Exception {
        withSnapshot((router, base) -> {
            List<?> spots = (List<?>) get(router, base + "/cpu/hotspots").get("hotspots");
            Map<?, ?> price = row(spots, "com.example.shop.PriceCalculator.compute");
            assertEquals(price.get("key"), price.get("methodId"), "key and methodId are aliases for the same ID");

            int key = ((Number) price.get("key")).intValue();
            Map<String, Object> backtrace = get(router, base + "/cpu/hotspots?method=" + key);
            List<?> nodes = (List<?>) backtrace.get("nodes");
            assertFalse(nodes.isEmpty());
            assertEquals("com.example.shop.PriceCalculator.compute",
                    ((Map<?, ?>) nodes.get(0)).get("name"), "Backtrace root must be the selected method");
            assertTrue(names(nodes).contains("com.example.shop.OrderService.settle"),
                    "Child nodes in backtrace represent callers");
        });
    }

    @Test
    void hotSpotsDefaultToSelfTimeAndSupportSortingAllColumns() throws Exception {
        withSnapshot((router, base) -> {
            assertDescending(spots(router, base + "/cpu/hotspots"), "self", "Default sort is descending self time");
            assertDescending(spots(router, base + "/cpu/hotspots?sort=total"), "total", "Sort by total time");
            assertDescending(spots(router, base + "/cpu/hotspots?sort=count"), "count", "Sort by sample count");

            List<?> byName = spots(router, base + "/cpu/hotspots?sort=name&order=asc");
            String previous = "";
            for (Object o : byName) {
                String name = (String) ((Map<?, ?>) o).get("name");
                assertTrue(name.compareTo(previous) >= 0, "Sort alphabetically A to Z");
                previous = name;
            }

            // Ascending sort must take minimums across the full list before applying limit
            long smallest = number(spots(router, base + "/cpu/hotspots?order=asc&limit=1").get(0), "self");
            long smallestOfTop = number(
                    spots(router, base + "/cpu/hotspots?limit=5&order=asc").get(0), "self");
            assertEquals(smallest, smallestOfTop, "First ascending entry must not depend on limit");
        });
    }

    @Test
    void invalidParametersReturn400InsteadOf500() throws Exception {
        withSnapshot((router, base) -> {
            assertEquals(400, status(router, base + "/cpu/tree?filters=com.example"));
            assertEquals(400, status(router, base + "/cpu/tree?filters=hidden:com.example"));
            assertEquals(400, status(router, base + "/cpu/hotspots?view=x&viewMode=regex"));
            assertEquals(400, status(router, base + "/cpu/graph?minEdge=200"));
            assertEquals(400, status(router, base + "/cpu/hotspots?method=abc"));
            assertEquals(400, status(router, base + "/cpu/hotspots?sort=invocations"));
            assertEquals(400, status(router, base + "/cpu/hotspots?order=up"));
        });
    }

    // ---------------- Test helpers ----------------

    private static List<?> spots(Router router, String path) throws Exception {
        return (List<?>) get(router, path).get("hotspots");
    }

    private static long number(Object row, String field) {
        return ((Number) ((Map<?, ?>) row).get(field)).longValue();
    }

    private static void assertDescending(List<?> rows, String field, String message) {
        long previous = Long.MAX_VALUE;
        for (Object row : rows) {
            long value = number(row, field);
            assertTrue(value <= previous, message);
            previous = value;
        }
    }

    private static List<String> names(List<?> rows) {
        return rows.stream().map(o -> (String) ((Map<?, ?>) o).get("name")).toList();
    }

    private static List<String> hotspotNames(Router router, String path) throws Exception {
        return names((List<?>) get(router, path).get("hotspots"));
    }

    private static Map<?, ?> row(List<?> rows, String name) {
        for (Object o : rows) {
            if (name.equals(((Map<?, ?>) o).get("name"))) {
                return (Map<?, ?>) o;
            }
        }
        throw new AssertionError("Did not find " + name + "; actual entries: " + names(rows));
    }

    private static Map<String, Object> get(Router router, String path) throws Exception {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
        Router.Handler handler = router.match(request);
        assertNotNull(handler, "No route matched: " + path);
        HttpResponse response = handler.handle(request);
        assertEquals(200, response.status(), path + " should return 200");
        return JsonParser.parseObject(new String(response.body(), StandardCharsets.UTF_8));
    }

    private static int status(Router router, String path) throws Exception {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), new byte[0]);
        Router.Handler handler = router.match(request);
        assertNotNull(handler, "No route matched: " + path);
        try {
            return handler.handle(request).status();
        } catch (io.vlinx.profiler.server.http.HttpException e) {
            return e.status();
        }
    }
}
