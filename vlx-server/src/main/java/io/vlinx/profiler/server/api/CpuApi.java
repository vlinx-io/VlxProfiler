package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.AggregationLevel;
import io.vlinx.profiler.engine.CallGraph;
import io.vlinx.profiler.engine.CallGraphBuilder;
import io.vlinx.profiler.engine.CallTree;
import io.vlinx.profiler.engine.CallTreeBuilder;
import io.vlinx.profiler.engine.FlameGraph;
import io.vlinx.profiler.engine.FlameGraphBuilder;
import io.vlinx.profiler.engine.HotSpot;
import io.vlinx.profiler.engine.HotSpotAnalyzer;
import io.vlinx.profiler.engine.InstrumentTree;
import io.vlinx.profiler.engine.InstrumentTuner;
import io.vlinx.profiler.engine.MethodFilter;
import io.vlinx.profiler.engine.MethodOutlier;
import io.vlinx.profiler.engine.OutlierAnalyzer;
import io.vlinx.profiler.engine.TimeMetric;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.AllocSampleCursor;
import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.MethodTable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * CPU, instrumentation, and allocation endpoints: Call Tree, Hot Spots, Flame Graph, Call Graph,
 * and Outliers.
 *
 * <p>CPU and allocation views share identical aggregation algorithms; only the sample weight unit
 * differs (nanoseconds vs. bytes). Allocation samples are wrapped into a byte-weighted
 * {@link CpuSampleCursor} so both views share a single engine implementation.
 */
public final class CpuApi {

    private final SessionManager sessions;

    public CpuApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/cpu/tree", r -> tree(r, "cpu"));
        router.get("/api/sessions/{id}/cpu/hotspots", r -> hotspots(r, "cpu"));
        router.get("/api/sessions/{id}/cpu/flame", r -> flame(r, "cpu"));
        router.get("/api/sessions/{id}/cpu/graph", r -> graph(r, "cpu"));
        // Outliers apply only to CPU samples; allocation weights are byte counts rather than dwell times
        router.get("/api/sessions/{id}/cpu/outliers", r -> outliers(r));
        // Instrumentation recording uses the same view structure over exact counted call trees,
        // exposed on distinct paths to keep sampled estimates separate from instrumented counts.
        router.get("/api/sessions/{id}/instrument/tree", r -> tree(r, "instrument"));
        router.get("/api/sessions/{id}/instrument/hotspots", r -> hotspots(r, "instrument"));
        router.get("/api/sessions/{id}/instrument/flame", r -> flame(r, "instrument"));
        router.get("/api/sessions/{id}/instrument/tuning", this::tuning);
        router.get("/api/sessions/{id}/alloc/tree", r -> tree(r, "alloc"));
        router.get("/api/sessions/{id}/alloc/hotspots", r -> hotspots(r, "alloc"));
        router.get("/api/sessions/{id}/alloc/flame", r -> flame(r, "alloc"));
        router.get("/api/sessions/{id}/alloc/graph", r -> graph(r, "alloc"));
    }

    // ---------------- Call Tree ----------------

    private HttpResponse tree(HttpRequest request, String source) {
        Session session = sessions.require(request.pathParam("id"));
        TreeQuery query = TreeQuery.parse(request, defaultState(source));
        CallTree tree = callTree(session, source, query);
        MethodTable methods = session.cached("methods", () -> session.reader().methods());
        boolean[] keep = keepMask(tree, query);
        if (WireNegotiation.wantsWire(request)) {
            return HttpResponse.wire(TreeWire.write(tree, methods, query, keep));
        }

        JsonWriter w = new JsonWriter(1 << 16);
        w.beginObject();
        w.field("totalWeight", tree.totalTime());
        w.field("filtered", query.methodFilter().isActive());
        w.field("viewFiltered", query.viewFilter().isActive());
        w.name("nodes").beginArray();
        writeNodes(w, tree, methods, query, keep);
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    /**
     * Computes which Call Tree nodes to retain under a view filter: matching nodes plus all
     * ancestors along the path from root to each matching node.
     *
     * <p>Returns {@code null} when no view filter is active so callers can skip masking entirely.
     */
    private static boolean[] keepMask(CallTree tree, TreeQuery query) {
        if (!query.viewFilter().isActive()) {
            return null;
        }
        int n = tree.nodeCount();
        boolean[] keep = new boolean[n];
        for (int i = 0; i < n; i++) {
            keep[i] = query.viewFilter().matches(tree.label(i));
        }
        // Parent nodes always have lower indices than their children, so one reverse pass propagates matches upward
        for (int i = n - 1; i >= 0; i--) {
            int parent = tree.parentOf(i);
            if (keep[i] && parent >= 0) {
                keep[parent] = true;
            }
        }
        return keep;
    }

    /**
     * Flattens the Call Tree into a parent-before-child array using an explicit DFS stack
     * to avoid recursion depth limits on deep call stacks.
     */
    private static void writeNodes(JsonWriter w, CallTree tree, MethodTable methods, TreeQuery query,
                                   boolean[] keep) {
        walkNodes(tree, query, keep, (node, id, parent) -> writeNode(w, tree, methods, node, id, parent));
    }

    /**
     * Callback invoked for each retained node in flattened DFS order.
     *
     * <p>{@code node} is the engine tree node index, {@code id} is the emitted array index,
     * and {@code parent} is the parent's emitted array index ({@code -1} for root nodes).
     */
    interface NodeSink {
        void accept(int node, int id, int parent);
    }

    /**
     * Shared traversal used by both JSON and binary wire encoders so pruning, view filtering,
     * and sibling ordering produce identical node sequences.
     */
    static void walkNodes(CallTree tree, TreeQuery query, boolean[] keep, NodeSink sink) {
        if (tree.nodeCount() == 0) {
            return;
        }
        // Resolve effective pruning threshold once total tree weight is known
        long minWeight = query.effectiveMinWeight(tree.totalTime());
        int maxDepth = query.maxDepth();
        int[] stack = new int[192];          // Triples of (node, emittedParentIndex, depth)
        int sp = 0;
        int[] roots = tree.roots();
        for (int i = roots.length - 1; i >= 0; i--) {
            if (tree.totalTime(roots[i]) < minWeight || (keep != null && !keep[roots[i]])) {
                continue;
            }
            stack = push(stack, sp, roots[i], -1, 1);
            sp += 3;
        }
        int[] children = new int[32];
        int emitted = 0;
        while (sp > 0) {
            int depth = stack[--sp];
            int outParent = stack[--sp];
            int node = stack[--sp];
            int myIndex = emitted++;
            sink.accept(node, myIndex, outParent);

            // Emit the node at maxDepth itself and truncate its children so depth=1 returns top-level roots
            if (maxDepth != TreeQuery.UNLIMITED_DEPTH && depth >= maxDepth) {
                continue;
            }

            int count = 0;
            for (int c = tree.firstChildOf(node); c >= 0; c = tree.nextSiblingOf(c)) {
                if (tree.totalTime(c) < minWeight || (keep != null && !keep[c])) {
                    continue;
                }
                if (count == children.length) {
                    children = java.util.Arrays.copyOf(children, count * 2);
                }
                children[count++] = c;
            }
            for (int i = count - 1; i >= 0; i--) {
                stack = push(stack, sp, children[i], myIndex, depth + 1);
                sp += 3;
            }
        }
    }

    private static int[] push(int[] stack, int sp, int node, int outParent, int depth) {
        if (sp + 3 > stack.length) {
            stack = java.util.Arrays.copyOf(stack, stack.length * 2);
        }
        stack[sp] = node;
        stack[sp + 1] = outParent;
        stack[sp + 2] = depth;
        return stack;
    }

    private static void writeNode(JsonWriter w, CallTree tree, MethodTable methods,
                                  int node, int id, int parent) {
        int key = tree.keyOf(node);
        w.beginObject();
        w.field("id", id);
        w.field("parent", parent);
        if (tree.level() == AggregationLevel.METHOD) {
            w.field("name", methods.dottedClassName(key) + "." + methods.methodName(key));
            w.field("sig", methods.signature(key));
            w.field("cls", methods.dottedClassName(key));
        } else {
            String label = tree.label(node);
            w.field("name", label);
            w.field("sig", "");
            w.field("cls", tree.level() == AggregationLevel.CLASS ? label : "");
        }
        w.field("total", tree.totalTime(node));
        w.field("self", tree.selfTime(node));
        w.field("count", tree.sampleCount(node));
        w.endObject();
    }

    // ---------------- Hot Spots ----------------

    private HttpResponse hotspots(HttpRequest request, String source) {
        Session session = sessions.require(request.pathParam("id"));
        TreeQuery query = TreeQuery.parse(request, defaultState(source));

        // When 'method' is provided, return the backtrace tree of callers for that hot spot
        String methodText = request.query("method");
        if (methodText != null && !methodText.isEmpty()) {
            return backtrace(session, source, query, methodText);
        }

        int limit = request.queryInt("limit", 100);
        // Cache the full, unfiltered hot spot list so typing in the view filter does not recompute samples
        List<HotSpot> spots = session.cached(source + ".hotspots|" + query.cacheKey(), () -> {
            if ("instrument".equals(source)) {
                // Aggregate instrumented hot spots directly from the built Call Tree to keep self-time consistent
                return InstrumentTree.hotSpots(callTree(session, source, query), query.metric(),
                        Integer.MAX_VALUE);
            }
            HotSpotAnalyzer analyzer = new HotSpotAnalyzer(session.reader().methods(), session.reader().stacks());
            return analyzer.analyze(samples(session, source), query.toOptions(), 0);
        });
        MethodTable methods = session.cached("methods", () -> session.reader().methods());

        // Sort defaults to descending self time; fall back to 'measure' for backward compatibility
        String sortKey = request.query("sort", request.query("measure", "self"));
        String order = request.query("order", "desc");
        if (!"desc".equals(order) && !"asc".equals(order)) {
            throw HttpException.badRequest("order must be desc or asc; received " + order);
        }
        Comparator<HotSpot> ascending = switch (sortKey) {
            case "self" -> Comparator.comparingLong(HotSpot::selfTime);
            case "total" -> Comparator.comparingLong(HotSpot::totalTime);
            case "count" -> Comparator.comparingLong(HotSpot::sampleCount);
            case "name" -> Comparator.comparing((HotSpot spot) -> displayName(methods, query, spot));
            default -> throw HttpException.badRequest(
                    "sort must be self, total, count, or name; received " + sortKey);
        };
        // Sort across the full list before applying limit so ascending order returns true minimums
        spots = new ArrayList<>(spots);
        spots.sort(("desc".equals(order) ? ascending.reversed() : ascending)
                .thenComparingInt(HotSpot::key));

        long totalWeight = filteredTotalWeight(session, source, query);

        JsonWriter w = new JsonWriter(1 << 14);
        w.beginObject();
        w.field("totalWeight", totalWeight);
        w.field("total", spots.size());
        w.name("hotspots").beginArray();
        int written = 0;
        for (HotSpot spot : spots) {
            if (limit > 0 && written >= limit) {
                break;
            }
            String name = displayName(methods, query, spot);
            if (!query.viewFilter().matches(name)) {
                continue;
            }
            written++;
            w.beginObject();
            w.field("key", spot.key());
            // Keep methodId as an alias of key for frontend compatibility
            w.field("methodId", spot.key());
            w.field("name", name);
            if (query.level() == AggregationLevel.METHOD) {
                w.field("sig", methods.signature(spot.key()));
                w.field("cls", methods.dottedClassName(spot.key()));
            } else {
                w.field("sig", "");
                w.field("cls", query.level() == AggregationLevel.CLASS ? spot.label() : "");
            }
            w.field("self", spot.selfTime());
            w.field("total", spot.totalTime());
            w.field("count", spot.sampleCount());
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    /** Formats hot spot display name: ClassName.methodName at method level, or aggregated label at class/package level. */
    private static String displayName(MethodTable methods, TreeQuery query, HotSpot spot) {
        return query.level() == AggregationLevel.METHOD
                ? methods.dottedClassName(spot.key()) + "." + methods.methodName(spot.key())
                : spot.label();
    }

    /** Backtrace tree rooted at the target method with callers expanded downward. */
    private HttpResponse backtrace(Session session, String source, TreeQuery query, String methodText) {
        int key;
        try {
            key = Integer.parseInt(methodText.trim());
        } catch (NumberFormatException e) {
            throw HttpException.badRequest("method is not an integer: " + methodText);
        }
        CallTree tree = session.cached(source + ".backtrace|" + query.cacheKey() + "|" + key, () -> {
            HotSpotAnalyzer analyzer = new HotSpotAnalyzer(session.reader().methods(), session.reader().stacks());
            CallTree bt = analyzer.backtrace(samples(session, source), query.toOptions(), key);
            bt.sortChildren(TimeMetric.TOTAL);
            return bt;
        });
        MethodTable methods = session.cached("methods", () -> session.reader().methods());

        JsonWriter w = new JsonWriter(1 << 14);
        w.beginObject();
        w.field("totalWeight", tree.totalTime());
        w.name("nodes").beginArray();
        // Do not apply view filtering to a backtrace tree; callers of the selected method should remain intact
        writeNodes(w, tree, methods, query, null);
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    // ---------------- Call Graph ----------------

    /**
     * Call Graph with one node per method and weighted call edges.
     *
     * <p>{@code minEdge} specifies the edge pruning threshold as a percentage of total weight
     * (default {@code 1}%). Pass {@code 0} to include all edges.
     */
    private HttpResponse graph(HttpRequest request, String source) {
        Session session = sessions.require(request.pathParam("id"));
        TreeQuery query = TreeQuery.parse(request, defaultState(source));
        double minEdgePercent = parsePercent(request.query("minEdge"),
                CallGraphBuilder.DEFAULT_MIN_EDGE_RATIO * 100);
        double ratio = minEdgePercent / 100.0;

        CallTree tree = callTree(session, source, query);
        CallGraph graph = session.cached(
                source + ".graph|" + query.cacheKey() + "|" + ratio + "|" + query.viewFilter(),
                () -> CallGraphBuilder.build(tree, ratio, query.viewFilter()));
        MethodTable methods = session.cached("methods", () -> session.reader().methods());

        JsonWriter w = new JsonWriter(1 << 16);
        w.beginObject();
        w.field("totalWeight", graph.totalWeight());
        w.field("minEdgePercent", minEdgePercent);
        w.field("minEdgeWeight", graph.minEdgeWeight());
        w.field("hiddenEdges", graph.hiddenEdgeCount());
        w.field("hiddenEdgeWeight", graph.hiddenEdgeWeight());
        w.field("hiddenNodes", graph.hiddenNodeCount());
        w.field("layerCount", graph.layerCount());
        w.name("nodes").beginArray();
        for (int n = 0; n < graph.nodeCount(); n++) {
            int key = graph.keyOf(n);
            w.beginObject();
            w.field("id", n);
            w.field("key", key);
            if (query.level() == AggregationLevel.METHOD) {
                w.field("name", methods.dottedClassName(key) + "." + methods.methodName(key));
                w.field("cls", methods.dottedClassName(key));
            } else {
                w.field("name", graph.labelOf(n));
                w.field("cls", query.level() == AggregationLevel.CLASS ? graph.labelOf(n) : "");
            }
            w.field("self", graph.selfTime(n));
            w.field("total", graph.totalTime(n));
            w.field("in", graph.incomingWeight(n));
            w.field("out", graph.outgoingWeight(n));
            w.field("layer", graph.layerOf(n));
            w.field("order", graph.orderInLayer(n));
            w.endObject();
        }
        w.endArray();
        w.name("edges").beginArray();
        for (int e = 0; e < graph.edgeCount(); e++) {
            w.beginObject();
            w.field("from", graph.edgeFrom(e));
            w.field("to", graph.edgeTo(e));
            w.field("weight", graph.edgeWeight(e));
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    // ---------------- Outliers ----------------

    /**
     * Outliers: per-method dwell-time episode distribution ordered by descending outlier factor.
     *
     * <p>Includes {@code estimated=true} and the sampling interval so the UI clearly distinguishes
     * sample-derived dwell estimates from exact instrumentation counts.
     */
    private HttpResponse outliers(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        TreeQuery query = TreeQuery.parse(request, defaultState("cpu"));
        int limit = request.queryInt("limit", 200);

        OutlierAnalyzer.Report report = session.cached("cpu.outliers|" + query.cacheKey(), () -> {
            OutlierAnalyzer analyzer = new OutlierAnalyzer(session.reader().methods(), session.reader().stacks());
            return analyzer.analyze(samples(session, "cpu"), query.toOptions(), 0);
        });
        MethodTable methods = session.cached("methods", () -> session.reader().methods());

        JsonWriter w = new JsonWriter(1 << 16);
        w.beginObject();
        w.field("estimated", true);
        w.field("intervalNanos", report.intervalNanos());
        w.field("gapNanos", report.gapNanos());
        w.field("totalEpisodes", report.totalEpisodes());
        w.field("buckets", OutlierAnalyzer.BUCKETS);
        w.field("total", report.methods().size());
        w.name("methods").beginArray();
        int written = 0;
        for (MethodOutlier o : report.methods()) {
            if (limit > 0 && written >= limit) {
                break;
            }
            String name = query.level() == AggregationLevel.METHOD
                    ? methods.dottedClassName(o.key()) + "." + methods.methodName(o.key())
                    : o.label();
            if (!query.viewFilter().matches(name)) {
                continue;
            }
            written++;
            w.beginObject();
            w.field("key", o.key());
            w.field("name", name);
            w.field("cls", query.level() == AggregationLevel.METHOD
                    ? methods.dottedClassName(o.key()) : "");
            w.field("episodes", o.episodes());
            w.field("samples", o.samples());
            w.field("total", o.totalNanos());
            w.field("max", o.maxNanos());
            w.field("min", o.minNanos());
            w.field("mean", Math.round(o.meanNanos()));
            w.field("factor", o.outlierFactor());
            w.name("histogram").beginArray();
            for (long c : o.histogram()) {
                w.value(c);
            }
            w.endArray();
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    /** Parses a percentage parameter in [0, 100], rejecting out-of-range values with 400. */
    private static double parsePercent(String text, double defaultValue) {
        if (text == null || text.isEmpty()) {
            return defaultValue;
        }
        double value;
        try {
            value = Double.parseDouble(text.trim());
        } catch (NumberFormatException e) {
            throw HttpException.badRequest("minEdge is not a number: " + text);
        }
        if (value < 0 || value > 100) {
            throw HttpException.badRequest("minEdge percentage must be between 0 and 100; received " + text);
        }
        return value;
    }

    // ---------------- Flame Graph ----------------

    /**
     * Label of the synthetic root frame spanning the entire Flame Graph width, shared by JSON and wire encoders.
     */
    static final String FLAME_ROOT_LABEL = "All";

    /** Reported maximum Flame Graph depth, including the synthetic root frame at depth 0. */
    static int flameMaxDepth(FlameGraph flame) {
        return flame.rectCount() == 0 ? 1 : flame.maxDepth() + 1;
    }

    private HttpResponse flame(HttpRequest request, String source) {
        Session session = sessions.require(request.pathParam("id"));
        TreeQuery query = TreeQuery.parse(request, defaultState(source));
        FlameGraph flame = session.cached(source + ".flame|" + query.cacheKey(), () -> {
            CallTree tree = callTree(session, source, query);
            return FlameGraphBuilder.build(tree, query.metric());
        });
        MethodTable methods = session.cached("methods", () -> session.reader().methods());
        CallTree tree = flame.tree();
        if (WireNegotiation.wantsWire(request)) {
            return HttpResponse.wire(FlameWire.write(flame, tree, methods));
        }

        JsonWriter w = new JsonWriter(1 << 16);
        w.beginObject();
        w.field("totalWeight", flame.totalWidth());
        w.field("maxDepth", flameMaxDepth(flame));
        w.name("frames").beginArray();
        // Synthetic root frame spanning the full width (nodeId -1) used as the zoom-reset anchor
        w.beginObject();
        w.field("depth", 0);
        w.field("start", 0);
        w.field("width", flame.totalWidth());
        w.field("name", FLAME_ROOT_LABEL);
        w.field("nodeId", -1);
        w.endObject();
        int n = flame.rectCount();
        for (int i = 0; i < n; i++) {
            int node = flame.nodeOf(i);
            w.beginObject();
            w.field("depth", flame.depthOf(i) + 1);
            w.field("start", flame.startOf(i));
            w.field("width", flame.widthOf(i));
            if (tree.level() == AggregationLevel.METHOD) {
                int key = flame.keyOf(i);
                w.field("name", methods.dottedClassName(key) + "." + methods.methodName(key));
            } else {
                w.field("name", flame.labelOf(i));
            }
            w.field("nodeId", node);
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    // ---------------- Shared helpers ----------------

    private CallTree callTree(Session session, String source, TreeQuery query) {
        return session.cached(source + ".tree|" + query.cacheKey(), () -> {
            CallTree tree;
            if ("instrument".equals(source)) {
                InstrumentTree builder = new InstrumentTree(session.reader().methods(),
                        session.reader().stacks());
                tree = builder.build(session.reader().instrumentCalls(), query.toOptions());
            } else {
                CallTreeBuilder builder = new CallTreeBuilder(session.reader().methods(),
                        session.reader().stacks());
                tree = builder.build(samples(session, source), query.toOptions());
            }
            // Sort children descending so heavy branches appear first in trees and on the left in flame graphs
            tree.sortChildren(query.metric());
            return tree;
        });
    }

    /**
     * Computes total remaining sample weight after thread, state, time-range, and method filtering.
     */
    private long filteredTotalWeight(Session session, String source, TreeQuery query) {
        return session.cached(source + ".total|" + query.cacheKey(), () -> {
            if ("instrument".equals(source)) {
                return callTree(session, source, query).totalTime();
            }
            // Delegate to CallTreeBuilder so ignored-method filter rules exclude dropped samples from the denominator
            CallTreeBuilder builder = new CallTreeBuilder(session.reader().methods(), session.reader().stacks());
            return builder.filteredWeight(samples(session, source), query.toOptions());
        });
    }

    /**
     * Loads CPU samples or wraps allocation samples into a byte-weighted {@link CpuSampleCursor}
     * using {@link AllocSampleCursor#scaledBytesAt(int)}.
     */
    private CpuSampleCursor samples(Session session, String source) {
        if ("cpu".equals(source)) {
            return session.cached("cpu.samples", () -> session.reader().cpuSamples());
        }
        return session.cached("alloc.samples", () -> {
            AllocSampleCursor alloc = session.reader().allocSamples();
            int n = alloc.count();
            long[] time = new long[n];
            int[] thread = new int[n];
            int[] stack = new int[n];
            byte[] state = new byte[n];
            long[] weight = new long[n];
            for (int i = 0; i < n; i++) {
                time[i] = alloc.timeAt(i);
                thread[i] = alloc.threadIdAt(i);
                stack[i] = alloc.stackIdAt(i);
                state[i] = VlxFormat.THREAD_STATE_RUNNABLE;
                weight[i] = alloc.scaledBytesAt(i);
            }
            return new CpuSampleCursor(time, thread, stack, state, weight);
        });
    }

    /**
     * CPU views default to RUNNABLE threads; allocation and instrumentation views do not filter by thread state.
     */
    private static int defaultState(String source) {
        return "cpu".equals(source) ? VlxFormat.THREAD_STATE_RUNNABLE : TreeQuery.ANY_STATE;
    }

    /**
     * Instrumentation overhead tuning suggestions: identifies high-frequency classes where
     * instrumentation overhead dominates self time and recommends ignore filter rules.
     */
    private HttpResponse tuning(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        InstrumentTuner.Result result = session.cached("instrument.tuning", () -> {
            try {
                return InstrumentTuner.analyze(session.reader());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        MethodTable methods = session.cached("methods", () -> session.reader().methods());

        JsonWriter w = new JsonWriter(1 << 13);
        w.beginObject();
        // When usable is false, calibrated per-call overhead was not recorded in the snapshot
        w.field("usable", result.usable());
        w.field("nanosPerCall", result.nanosPerCall());
        w.field("totalInvocations", result.totalInvocations());
        w.field("totalSelfNanos", result.totalSelfNanos());
        w.field("totalOverheadNanos", result.totalOverheadNanos());
        w.field("overheadShare", result.overheadShare());
        w.field("suggestedFilter", result.suggestedFilter());
        w.name("advice").beginArray();
        for (InstrumentTuner.Advice advice : result.advice()) {
            w.beginObject();
            w.field("className", advice.className());
            w.field("hottestMethod", advice.hottestMethod());
            w.field("methodCount", advice.methodCount());
            w.field("invocations", advice.invocations());
            w.field("selfNanos", advice.selfNanos());
            w.field("overheadNanos", advice.overheadNanos());
            w.field("overheadShare", advice.overheadShare());
            w.field("suggestedRule", advice.suggestedRule());
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }
}
