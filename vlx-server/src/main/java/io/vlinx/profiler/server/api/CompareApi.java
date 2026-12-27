package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.AggregationLevel;
import io.vlinx.profiler.engine.CallTree;
import io.vlinx.profiler.engine.CallTreeBuilder;
import io.vlinx.profiler.engine.ClassHistogram;
import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.HotSpot;
import io.vlinx.profiler.engine.HotSpotAnalyzer;
import io.vlinx.profiler.engine.ProbeCallTree;
import io.vlinx.profiler.engine.ProbeComparator;
import io.vlinx.profiler.engine.ProbeHotSpots;
import io.vlinx.profiler.engine.ReverseRefIndex;
import io.vlinx.profiler.engine.SnapshotComparator;
import io.vlinx.profiler.engine.TelemetryComparator;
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
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.TelemetrySeries;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Cross-snapshot comparison: compares before/after snapshots of the same application to surface
 * performance regressions and memory growth.
 *
 * <p>Comparison endpoints live under {@code /api/compare/...} rather than
 * {@code /api/sessions/{id}/...} because they read two snapshots at once (or two or more for
 * telemetries). Snapshots are specified by query parameters: {@code a} is the baseline ("before")
 * session ID, {@code b} is the target ("after") session ID, and {@code ids} accepts two or more
 * comma-separated session IDs for telemetries. All sessions must already be opened via
 * {@code POST /api/sessions/open}.
 *
 * <p>Items are paired by <b>name</b> (class name, normalized method display name, or probe payload)
 * because object IDs, method IDs, and probe IDs are local to each snapshot. Renamed symbols appear
 * as one removed entry and one added entry.
 */
public final class CompareApi {

    /** Analyze a much deeper hot spot list before pairing so single-sided presence flags are reliable. */
    private static final int HOTSPOT_ANALYSIS_FACTOR = 5;
    private static final int HOTSPOT_ANALYSIS_MIN = 500;

    /** Maximum number of nodes emitted in a single diff tree response. */
    private static final int TREE_NODE_LIMIT = 60_000;

    private final SessionManager sessions;

    public CompareApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/compare/objects", this::objects);
        router.get("/api/compare/hotspots", this::hotspots);
        router.get("/api/compare/tree", this::tree);
        router.get("/api/compare/telemetry", this::telemetry);
    }

    // ---------------- Objects: class histogram comparison ----------------

    private HttpResponse objects(HttpRequest request) {
        Session before = requireSession(request, "a");
        Session after = requireSession(request, "b");
        int limit = request.queryInt("limit", 500);
        String sort = request.query("sort", "shallow");

        ClassHistogram histogramBefore = histogram(before);
        ClassHistogram histogramAfter = histogram(after);
        if (histogramBefore == null || histogramAfter == null) {
            throw HttpException.badRequest("Both snapshots must contain heap data to compare class histograms "
                    + "(record with heap=true)");
        }

        List<SnapshotComparator.ClassDelta> deltas =
                SnapshotComparator.compareHistograms(histogramBefore, histogramAfter);
        Comparator<SnapshotComparator.ClassDelta> comparator = switch (sort) {
            case "shallow" -> byAbs(SnapshotComparator.ClassDelta::shallowDelta);
            case "instances" -> byAbs(SnapshotComparator.ClassDelta::instanceDelta);
            case "retained" -> byAbs(SnapshotComparator.ClassDelta::retainedDelta);
            case "name" -> Comparator.comparing(SnapshotComparator.ClassDelta::className);
            default -> throw HttpException.badRequest(
                    "sort must be shallow, instances, retained, or name; received " + sort);
        };
        deltas.sort(comparator);

        JsonWriter w = new JsonWriter(1 << 16);
        w.beginObject();
        writeSides(w, before, after);
        w.field("sort", sort);
        w.field("total", deltas.size());
        w.field("instancesBefore", histogramBefore.totalInstances());
        w.field("instancesAfter", histogramAfter.totalInstances());
        w.field("shallowBefore", histogramBefore.totalShallowSize());
        w.field("shallowAfter", histogramAfter.totalShallowSize());

        int n = limit > 0 ? Math.min(limit, deltas.size()) : deltas.size();
        // Scale inline bars against the maximum delta across the full result set rather than the
        // current page so bar widths stay consistent across pagination and limit changes.
        w.field("maxAbsInstanceDelta", maxAbs(deltas, SnapshotComparator.ClassDelta::instanceDelta));
        w.field("maxAbsShallowDelta", maxAbs(deltas, SnapshotComparator.ClassDelta::shallowDelta));
        w.field("maxAbsRetainedDelta", maxAbs(deltas, SnapshotComparator.ClassDelta::retainedDelta));
        w.name("classes").beginArray();
        for (int i = 0; i < n; i++) {
            SnapshotComparator.ClassDelta d = deltas.get(i);
            w.beginObject();
            w.field("name", d.className());
            w.field("presence", presenceOf(d));
            w.field("instancesBefore", d.instancesBefore());
            w.field("instancesAfter", d.instancesAfter());
            w.field("instanceDelta", d.instanceDelta());
            w.field("shallowBefore", d.shallowBefore());
            w.field("shallowAfter", d.shallowAfter());
            w.field("shallowDelta", d.shallowDelta());
            w.field("retainedBefore", d.retainedBefore());
            w.field("retainedAfter", d.retainedAfter());
            w.field("retainedDelta", d.retainedDelta());
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    private static String presenceOf(SnapshotComparator.ClassDelta d) {
        if (d.isNew()) {
            return "afterOnly";
        }
        return d.isGone() ? "beforeOnly" : "both";
    }

    // ---------------- Hot Spots / Allocation Hot Spots ----------------

    private HttpResponse hotspots(HttpRequest request) {
        Session before = requireSession(request, "a");
        Session after = requireSession(request, "b");
        String kind = kindOf(request);
        if ("probe".equals(kind)) {
            // Probe comparisons branch here: thread states, aggregation levels, and method filters
            // do not apply to discrete probe events, so skip TreeQuery parsing altogether.
            return probeHotspots(request, before, after);
        }
        TreeQuery query = TreeQuery.parse(request, defaultState(kind));
        int limit = request.queryInt("limit", 200);
        int analysisLimit = Math.max(limit * HOTSPOT_ANALYSIS_FACTOR, HOTSPOT_ANALYSIS_MIN);

        List<HotSpot> spotsBefore = hotspotsOf(before, kind, query, analysisLimit);
        List<HotSpot> spotsAfter = hotspotsOf(after, kind, query, analysisLimit);

        Map<String, String> sigBefore = new HashMap<>();
        Map<String, String> clsBefore = new HashMap<>();
        Map<String, String> sigAfter = new HashMap<>();
        Map<String, String> clsAfter = new HashMap<>();
        describe(before, spotsBefore, query, sigBefore, clsBefore);
        describe(after, spotsAfter, query, sigAfter, clsAfter);

        List<SnapshotComparator.HotSpotDelta> deltas = SnapshotComparator.compareHotSpots(
                spotsBefore, spotsAfter, sigBefore, clsBefore, sigAfter, clsAfter);

        JsonWriter w = new JsonWriter(1 << 16);
        w.beginObject();
        writeSides(w, before, after);
        w.field("kind", kind);
        w.field("unit", unitOf(kind));
        w.field("totalBefore", totalWeight(before, kind, query));
        w.field("totalAfter", totalWeight(after, kind, query));
        w.field("total", deltas.size());
        // Report truncation metadata so the UI can note when single-sided entries may simply have fallen below the cutoff
        w.field("analysisLimit", analysisLimit);
        w.field("truncatedBefore", spotsBefore.size() >= analysisLimit);
        w.field("truncatedAfter", spotsAfter.size() >= analysisLimit);
        w.field("maxAbsSelfDelta", maxAbs(deltas, SnapshotComparator.HotSpotDelta::selfDelta));
        w.field("maxAbsTotalDelta", maxAbs(deltas, SnapshotComparator.HotSpotDelta::totalDelta));

        int n = limit > 0 ? Math.min(limit, deltas.size()) : deltas.size();
        w.name("hotspots").beginArray();
        for (int i = 0; i < n; i++) {
            SnapshotComparator.HotSpotDelta d = deltas.get(i);
            w.beginObject();
            w.field("name", d.label());
            w.field("cls", d.className());
            w.field("sig", d.signature());
            w.field("presence", lower(d.presence()));
            w.field("selfBefore", d.selfBefore());
            w.field("selfAfter", d.selfAfter());
            w.field("selfDelta", d.selfDelta());
            w.field("totalBefore", d.totalBefore());
            w.field("totalAfter", d.totalAfter());
            w.field("totalDelta", d.totalDelta());
            w.field("countBefore", d.countBefore());
            w.field("countAfter", d.countAfter());
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    /** Collects method signatures and class names for method-level hot spots. */
    private void describe(Session session, List<HotSpot> spots, TreeQuery query,
                          Map<String, String> signatures, Map<String, String> classNames) {
        if (query.level() != AggregationLevel.METHOD) {
            return;
        }
        MethodTable methods = session.cached("methods", () -> session.reader().methods());
        for (HotSpot spot : spots) {
            // Key by normalized label so lookups match SnapshotComparator.HotSpotDelta.label().
            String label = SnapshotComparator.normalizeLabel(spot.label());
            signatures.put(label, methods.signature(spot.key()));
            classNames.put(label, methods.dottedClassName(spot.key()));
        }
    }

    // ---------------- Call Tree / Allocation Tree ----------------

    private HttpResponse tree(HttpRequest request) {
        Session before = requireSession(request, "a");
        Session after = requireSession(request, "b");
        String kind = kindOf(request);
        if ("probe".equals(kind)) {
            return probeTree(request, before, after);
        }
        TreeQuery query = TreeQuery.parse(request, defaultState(kind));
        long minWeight = queryLong(request, "minWeight", 0);

        CallTree treeBefore = callTree(before, kind, query);
        CallTree treeAfter = callTree(after, kind, query);
        SnapshotComparator.TreeDelta root =
                SnapshotComparator.compareCallTrees(treeBefore, treeAfter, minWeight);

        JsonWriter w = new JsonWriter(1 << 18);
        w.beginObject();
        writeSides(w, before, after);
        w.field("kind", kind);
        w.field("unit", unitOf(kind));
        w.field("totalBefore", root.totalBefore());
        w.field("totalAfter", root.totalAfter());
        w.field("minWeight", minWeight);
        w.name("nodes").beginArray();
        boolean truncated = writeTreeNodes(w, root);
        w.endArray();
        w.field("truncated", truncated);
        w.endObject();
        return HttpResponse.json(w);
    }

    /**
     * Flattens the diff tree into a parent-before-child array matching the CPU Call Tree layout
     * so the frontend can reuse the same tree indexing logic.
     *
     * <p>The synthetic root is omitted because it is only a container for top-level roots; its
     * totals are already exposed via {@code totalBefore} and {@code totalAfter}.
     *
     * <p>Uses an explicit DFS stack rather than recursion to avoid {@code StackOverflowError} on
     * deep production call stacks with thousands of frames.
     *
     * <p>Stops once {@link #TREE_NODE_LIMIT} nodes have been emitted and sets {@code truncated}.
     * Because children at each level are pre-sorted by descending delta magnitude, DFS visits the
     * largest regressions first.
     *
     * @return {@code true} if the output was truncated
     */
    private static boolean writeTreeNodes(JsonWriter w, SnapshotComparator.TreeDelta root) {
        record Item(SnapshotComparator.TreeDelta node, int parent) {
        }
        List<Item> stack = new ArrayList<>();
        List<SnapshotComparator.TreeDelta> roots = root.children();
        for (int i = roots.size() - 1; i >= 0; i--) {
            stack.add(new Item(roots.get(i), -1));
        }
        int emitted = 0;
        while (!stack.isEmpty()) {
            if (emitted >= TREE_NODE_LIMIT) {
                return true;
            }
            Item item = stack.remove(stack.size() - 1);
            int myIndex = emitted++;
            writeTreeNode(w, item.node(), myIndex, item.parent());
            List<SnapshotComparator.TreeDelta> children = item.node().children();
            // Push in reverse order so popped elements preserve original sort order
            for (int i = children.size() - 1; i >= 0; i--) {
                stack.add(new Item(children.get(i), myIndex));
            }
        }
        return false;
    }

    private static void writeTreeNode(JsonWriter w, SnapshotComparator.TreeDelta node,
                                      int id, int parent) {
        w.beginObject();
        w.field("id", id);
        w.field("parent", parent);
        w.field("name", node.label());
        w.field("presence", lower(node.presence()));
        w.field("totalBefore", node.totalBefore());
        w.field("totalAfter", node.totalAfter());
        w.field("totalDelta", node.totalDelta());
        w.field("selfBefore", node.selfBefore());
        w.field("selfAfter", node.selfAfter());
        w.field("selfDelta", node.selfDelta());
        w.field("countBefore", node.countBefore());
        w.field("countAfter", node.countAfter());
        w.endObject();
    }

    // ---------------- Probe comparison ----------------

    /**
     * Compares invocation counts and durations for identical probe payloads (such as SQL templates)
     * across two snapshots.
     *
     * <p>Database regressions often remain invisible in CPU views because threads waiting on socket
     * responses do not consume CPU cycles. Separating invocation count from total duration
     * distinguishes a slower query from an N+1 query regression.
     *
     * <p>Query parameters: {@code probe} filters by probe <b>name</b> (e.g. {@code jdbc},
     * {@code redis}), {@code split} restricts to events nested under an endpoint split, and
     * {@code limit} caps the returned rows.
     */
    private HttpResponse probeHotspots(HttpRequest request, Session before, Session after) {
        String probe = request.query("probe", "").trim();
        String split = request.query("split", "");
        int limit = request.queryInt("limit", 200);

        List<ProbeHotSpots.Group> groupsBefore = probeGroups(before, probe, split);
        List<ProbeHotSpots.Group> groupsAfter = probeGroups(after, probe, split);
        List<ProbeComparator.GroupDelta> deltas = ProbeComparator.compareHotSpots(
                groupsBefore, groupsAfter,
                probeNames(before, groupsBefore), probeNames(after, groupsAfter));

        JsonWriter w = new JsonWriter(1 << 16);
        w.beginObject();
        writeSides(w, before, after);
        w.field("kind", "probe");
        w.field("unit", unitOf("probe"));
        w.field("probe", probe);
        w.field("split", split);
        w.field("totalBefore", sumTotal(groupsBefore));
        w.field("totalAfter", sumTotal(groupsAfter));
        w.field("countBefore", sumCount(groupsBefore));
        w.field("countAfter", sumCount(groupsAfter));
        w.field("total", deltas.size());
        w.field("maxAbsTotalDelta", maxAbs(deltas, ProbeComparator.GroupDelta::totalDelta));
        w.field("maxAbsCountDelta", maxAbs(deltas, ProbeComparator.GroupDelta::countDelta));

        int n = limit > 0 ? Math.min(limit, deltas.size()) : deltas.size();
        w.name("groups").beginArray();
        for (int i = 0; i < n; i++) {
            ProbeComparator.GroupDelta d = deltas.get(i);
            w.beginObject();
            w.field("payload", d.payload());
            w.field("probeName", d.probeName());
            w.field("presence", lower(d.presence()));
            w.field("countBefore", d.countBefore());
            w.field("countAfter", d.countAfter());
            w.field("countDelta", d.countDelta());
            w.field("totalBefore", d.totalBefore());
            w.field("totalAfter", d.totalAfter());
            w.field("totalDelta", d.totalDelta());
            w.field("avgBefore", d.avgBefore());
            w.field("avgAfter", d.avgAfter());
            w.field("avgDelta", d.avgDelta());
            w.field("maxBefore", d.maxBefore());
            w.field("maxAfter", d.maxAfter());
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    /**
     * Two-level comparison of split endpoints and their nested probe operations (e.g. HTTP routes
     * and the SQL statements executed within them).
     *
     * <p>Endpoint duration reflects the outer request itself rather than the sum of nested SQL
     * calls; reporting both makes it clear how much of an endpoint regression came from downstream I/O.
     */
    private HttpResponse probeTree(HttpRequest request, Session before, Session after) {
        long minNanos = queryLong(request, "minWeight", 0);

        ProbeCallTree.Tree treeBefore = probeTreeOf(before);
        ProbeCallTree.Tree treeAfter = probeTreeOf(after);
        ProbeComparator.NodeDelta root =
                ProbeComparator.compareTrees(treeBefore, treeAfter, minNanos);

        JsonWriter w = new JsonWriter(1 << 18);
        w.beginObject();
        writeSides(w, before, after);
        w.field("kind", "probe");
        w.field("unit", unitOf("probe"));
        w.field("totalBefore", root.totalBefore());
        w.field("totalAfter", root.totalAfter());
        w.field("minWeight", minNanos);
        // Indicate whether split probes were active on each side so the UI can explain ungrouped roots
        w.field("hasSplitsBefore", treeBefore.hasSplits());
        w.field("hasSplitsAfter", treeAfter.hasSplits());
        w.name("nodes").beginArray();
        boolean truncated = writeProbeTreeNodes(w, root);
        w.endArray();
        w.field("truncated", truncated);
        w.endObject();
        return HttpResponse.json(w);
    }

    /**
     * Flattens the two-level probe diff tree into a parent-before-child array matching the CPU
     * diff tree layout.
     *
     * @return {@code true} if the output was truncated
     */
    private static boolean writeProbeTreeNodes(JsonWriter w, ProbeComparator.NodeDelta root) {
        record Item(ProbeComparator.NodeDelta node, int parent) {
        }
        List<Item> stack = new ArrayList<>();
        List<ProbeComparator.NodeDelta> roots = root.children();
        for (int i = roots.size() - 1; i >= 0; i--) {
            stack.add(new Item(roots.get(i), -1));
        }
        int emitted = 0;
        while (!stack.isEmpty()) {
            if (emitted >= TREE_NODE_LIMIT) {
                return true;
            }
            Item item = stack.remove(stack.size() - 1);
            int myIndex = emitted++;
            ProbeComparator.NodeDelta node = item.node();
            w.beginObject();
            w.field("id", myIndex);
            w.field("parent", item.parent());
            w.field("name", node.label());
            w.field("presence", lower(node.presence()));
            w.field("countBefore", node.countBefore());
            w.field("countAfter", node.countAfter());
            w.field("countDelta", node.countDelta());
            w.field("totalBefore", node.totalBefore());
            w.field("totalAfter", node.totalAfter());
            w.field("totalDelta", node.totalDelta());
            w.field("nestedCountBefore", node.nestedCountBefore());
            w.field("nestedCountAfter", node.nestedCountAfter());
            w.field("nestedNanosBefore", node.nestedNanosBefore());
            w.field("nestedNanosAfter", node.nestedNanosAfter());
            w.endObject();
            List<ProbeComparator.NodeDelta> children = node.children();
            // Push in reverse order so popped elements preserve original sort order
            for (int i = children.size() - 1; i >= 0; i--) {
                stack.add(new Item(children.get(i), myIndex));
            }
        }
        return false;
    }

    /**
     * Groups probe events in a snapshot by payload text.
     *
     * <p>Cross-snapshot grouping must key by payload text rather than string-pool indices, and
     * filter by probe name rather than snapshot-local probe IDs, because pool indices and probe
     * registration IDs vary independently per snapshot.
     */
    private List<ProbeHotSpots.Group> probeGroups(Session session, String probeName, String split) {
        return session.cached("probe.groups|" + probeName + "|" + split, () -> {
            ProbeApi.Probes probes = ProbeApi.Probes.of(session);
            int probeId = probeName.isEmpty() ? -1 : probes.idOfName(probeName);
            if (!probeName.isEmpty() && probeId < 0) {
                // Probe was not recorded in this snapshot; return empty so deltas appear as single-sided
                return List.of();
            }
            return ProbeHotSpots.byPayloadText(session.reader().probeEvents(), probeId, split,
                    ProbeHotSpots.Sort.TOTAL).groups();
        });
    }

    /** Maps each payload string to its probe display name for the comparison table. */
    private Map<String, String> probeNames(Session session, List<ProbeHotSpots.Group> groups) {
        if (groups.isEmpty()) {
            return Map.of();
        }
        // Probes.of uses the session cache shared with ProbeApi
        ProbeApi.Probes probes = ProbeApi.Probes.of(session);
        Map<String, String> names = new HashMap<>();
        for (ProbeHotSpots.Group g : groups) {
            names.put(g.payload(), probes.displayNameOf(g.probeId()));
        }
        return names;
    }

    /** Builds the two-level probe tree, cached separately from {@code /probes/splits}. */
    private ProbeCallTree.Tree probeTreeOf(Session session) {
        return session.cached("probe.tree", () -> {
            ProbeApi.Probes probes = ProbeApi.Probes.of(session);
            return ProbeCallTree.build(session.reader().probeEvents(), probes::isSplitProbe);
        });
    }

    private static long sumTotal(List<ProbeHotSpots.Group> groups) {
        long sum = 0;
        for (ProbeHotSpots.Group g : groups) {
            sum += g.totalNanos();
        }
        return sum;
    }

    private static long sumCount(List<ProbeHotSpots.Group> groups) {
        long sum = 0;
        for (ProbeHotSpots.Group g : groups) {
            sum += g.count();
        }
        return sum;
    }

    // ---------------- Telemetries: compares two or more snapshots ----------------

    private HttpResponse telemetry(HttpRequest request) {
        List<Session> chosen = requireSessions(request);
        int[] channels = parseChannels(request.query("channels"));
        TelemetryComparator.Measure measure;
        try {
            measure = TelemetryComparator.Measure.parse(request.query("measure"),
                    TelemetryComparator.Measure.LAST);
        } catch (IllegalArgumentException e) {
            throw HttpException.badRequest(e.getMessage());
        }

        List<TelemetrySeries> series = new ArrayList<>(chosen.size());
        for (Session session : chosen) {
            series.add(session.cached("telemetry.series", () -> session.reader().telemetry()));
        }
        List<TelemetryComparator.ChannelComparison> comparisons =
                TelemetryComparator.compare(series, channels);

        JsonWriter w = new JsonWriter(1 << 14);
        w.beginObject();
        w.field("measure", measure.lowerName());
        w.name("snapshots").beginArray();
        for (Session session : chosen) {
            w.beginObject();
            w.field("id", session.id());
            w.field("name", fileNameOf(session));
            w.field("path", pathOf(session));
            synchronized (session.lock()) {
                w.field("createdAt", session.meta().createdAtMillis());
                w.field("durationNanos", session.meta().durationNanos());
            }
            w.endObject();
        }
        w.endArray();

        w.name("channels").beginArray();
        for (TelemetryComparator.ChannelComparison c : comparisons) {
            w.beginObject();
            w.field("id", c.channelId());
            w.field("name", VlxFormat.telemetryChannelName(c.channelId()));
            w.field("unit", unitOf(c.channelId()));
            w.name("stats").beginArray();
            for (TelemetryComparator.Stat s : c.stats()) {
                w.beginObject();
                w.field("present", s.present());
                if (s.present()) {
                    w.field("points", s.pointCount());
                    w.field("min", s.min());
                    w.field("max", s.max());
                    w.field("avg", s.avg());
                    w.field("first", s.first());
                    w.field("last", s.last());
                }
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    /**
     * Unit of a telemetry channel, matching {@code SessionApi}.
     */
    private static String unitOf(int channel) {
        return switch (channel) {
            case VlxFormat.TELEMETRY_HEAP_USED,
                 VlxFormat.TELEMETRY_HEAP_COMMITTED,
                 VlxFormat.TELEMETRY_HEAP_MAX,
                 VlxFormat.TELEMETRY_NONHEAP_USED,
                 VlxFormat.TELEMETRY_NONHEAP_COMMITTED,
                 VlxFormat.TELEMETRY_RECORDED_BYTES -> "bytes";
            // Stored as integer basis points (1/10000) by the agent to avoid floats in snapshots
            case VlxFormat.TELEMETRY_CPU_LOAD_PROCESS,
                 VlxFormat.TELEMETRY_CPU_LOAD_SYSTEM -> "permyriad";
            case VlxFormat.TELEMETRY_GC_TIME_CUMULATIVE -> "nanos";
            default -> "count";
        };
    }

    private static int[] parseChannels(String text) {
        if (text == null || text.isBlank()) {
            return new int[0];
        }
        String[] parts = text.split(",");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                throw HttpException.badRequest("Invalid integer in channels: " + parts[i]);
            }
        }
        return out;
    }

    // ---------------- Shared helpers ----------------

    /**
     * Resolves one side of a two-snapshot comparison, failing with an actionable 400 error if omitted.
     */
    private Session requireSession(HttpRequest request, String param) {
        String id = request.query(param);
        if (id == null || id.isBlank()) {
            throw HttpException.badRequest("Specify two snapshots to compare: 'a' is the baseline session ID "
                    + "and 'b' is the target session ID");
        }
        return sessions.require(id.trim());
    }

    /** Resolves two or more sessions for telemetry comparison. */
    private List<Session> requireSessions(HttpRequest request) {
        String text = request.query("ids");
        if (text == null || text.isBlank()) {
            // Also accept a/b parameters for consistency with two-snapshot comparison endpoints
            String a = request.query("a");
            String b = request.query("b");
            if (a != null && b != null) {
                text = a + "," + b;
            }
        }
        if (text == null || text.isBlank()) {
            throw HttpException.badRequest("Specify snapshots to compare via comma-separated session IDs in 'ids' (at least two)");
        }
        List<Session> out = new ArrayList<>();
        for (String part : text.split(",")) {
            String id = part.trim();
            if (!id.isEmpty()) {
                out.add(sessions.require(id));
            }
        }
        if (out.size() < 2) {
            throw HttpException.badRequest("At least two snapshots are required for comparison; received " + out.size());
        }
        return out;
    }

    private static String kindOf(HttpRequest request) {
        String kind = request.query("kind", "cpu");
        if (!"cpu".equals(kind) && !"alloc".equals(kind) && !"probe".equals(kind)) {
            throw HttpException.badRequest("kind must be cpu, alloc, or probe; received " + kind);
        }
        return kind;
    }

    /**
     * Measurement unit for a comparison kind: bytes for allocations, nanoseconds for CPU and probes.
     */
    private static String unitOf(String kind) {
        return "alloc".equals(kind) ? "bytes" : "nanos";
    }

    private static long queryLong(HttpRequest request, String name, long defaultValue) {
        String text = request.query(name);
        if (text == null || text.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            throw HttpException.badRequest(name + " is not an integer: " + text);
        }
    }

    private static <T> Comparator<T> byAbs(java.util.function.ToLongFunction<T> value) {
        return Comparator.comparingLong((T t) -> Math.abs(value.applyAsLong(t))).reversed();
    }

    private static <T> long maxAbs(List<T> items, java.util.function.ToLongFunction<T> value) {
        long max = 0;
        for (T item : items) {
            long v = Math.abs(value.applyAsLong(item));
            if (v > max) {
                max = v;
            }
        }
        return max;
    }

    private static String lower(SnapshotComparator.Presence presence) {
        return switch (presence) {
            case BOTH -> "both";
            case BEFORE_ONLY -> "beforeOnly";
            case AFTER_ONLY -> "afterOnly";
        };
    }

    private void writeSides(JsonWriter w, Session before, Session after) {
        w.name("a").beginObject()
                .field("id", before.id())
                .field("name", fileNameOf(before))
                .field("path", pathOf(before))
                .endObject();
        w.name("b").beginObject()
                .field("id", after.id())
                .field("name", fileNameOf(after))
                .field("path", pathOf(after))
                .endObject();
    }

    private static String pathOf(Session session) {
        return session.path() == null ? "" : session.path().toString();
    }

    private static String fileNameOf(Session session) {
        if (session.path() == null || session.path().getFileName() == null) {
            return session.id();
        }
        return session.path().getFileName().toString();
    }

    // ---------------- Analysis helpers ----------------

    /**
     * Computes or retrieves the cached class histogram, sharing the cache key with {@link HeapApi}.
     * Returns {@code null} if the snapshot contains no heap data.
     */
    private ClassHistogram histogram(Session session) {
        HeapGraph graph = session.heapGraph();
        if (graph == null || graph.objectCount() == 0) {
            return null;
        }
        return session.cached("heap.histogram", () -> {
            ReverseRefIndex reverse = session.cachedCloseable("heap.reverse",
                    () -> ReverseRefIndex.build(graph));
            // Share disk-backed DominatorTree cache across single-session and comparison views.
            return ClassHistogram.compute(graph, HeapApi.dominators(session));
        });
    }

    private List<HotSpot> hotspotsOf(Session session, String kind, TreeQuery query, int limit) {
        return session.cached(kind + ".hotspots|" + query.cacheKey() + "|" + limit, () -> {
            HotSpotAnalyzer analyzer = new HotSpotAnalyzer(session.reader().methods(),
                    session.reader().stacks());
            return analyzer.analyze(samples(session, kind), query.toOptions(), limit);
        });
    }

    private CallTree callTree(Session session, String kind, TreeQuery query) {
        return session.cached(kind + ".tree|" + query.cacheKey(), () -> {
            CallTreeBuilder builder = new CallTreeBuilder(session.reader().methods(),
                    session.reader().stacks());
            CallTree tree = builder.build(samples(session, kind), query.toOptions());
            tree.sortChildren(query.metric());
            return tree;
        });
    }

    /** Remaining sample weight after thread/state filtering, used as percentage denominator. */
    private long totalWeight(Session session, String kind, TreeQuery query) {
        return session.cached(kind + ".total|" + query.cacheKey(), () -> {
            CpuSampleCursor cursor = samples(session, kind);
            io.vlinx.profiler.engine.CallTreeOptions options = query.toOptions();
            long sum = 0;
            int n = cursor.size();
            for (int i = 0; i < n; i++) {
                if (options.acceptsThread(cursor.threadIdAt(i))
                        && options.acceptsState(cursor.threadStateAt(i))) {
                    sum += cursor.weightAt(i);
                }
            }
            return sum;
        });
    }

    /**
     * Loads samples for {@code cpu} or wraps {@code alloc} samples into a byte-weighted
     * {@link CpuSampleCursor} using {@link AllocSampleCursor#scaledBytesAt(int)} and sharing
     * the session cache keys with {@link CpuApi}.
     */
    private CpuSampleCursor samples(Session session, String kind) {
        if ("cpu".equals(kind)) {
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

    /** CPU views default to RUNNABLE threads; allocation views do not filter by thread state. */
    private static int defaultState(String kind) {
        return "cpu".equals(kind) ? VlxFormat.THREAD_STATE_RUNNABLE : TreeQuery.ANY_STATE;
    }
}
