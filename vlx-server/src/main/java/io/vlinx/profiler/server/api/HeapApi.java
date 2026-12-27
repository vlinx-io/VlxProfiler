package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.ClassHistogram;
import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.engine.RetainedOptions;
import io.vlinx.profiler.engine.DominatorTreeCache;
import io.vlinx.profiler.engine.GcRootPathFinder;
import io.vlinx.profiler.engine.LeakSuspectAnalyzer;
import io.vlinx.profiler.engine.objectset.ClassNames;
import io.vlinx.profiler.engine.inspection.EmptyCollectionInspection;
import io.vlinx.profiler.engine.inspection.InspectionContext;
import io.vlinx.profiler.engine.inspection.InspectionOptions;
import io.vlinx.profiler.engine.inspection.Inspections;
import io.vlinx.profiler.engine.objectset.ClassObjectIndex;
import io.vlinx.profiler.engine.objectset.HeapWalker;
import io.vlinx.profiler.engine.objectset.RefEdgeCodec;
import io.vlinx.profiler.engine.ReverseRefIndex;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.HeapPrimitives;
import io.vlinx.profiler.snapshot.HeapRoots;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Heap analysis endpoints: class histogram, Dominator Tree, object details and references,
 * GC root paths, and Leak Suspects.
 *
 * <p>The Dominator Tree, reverse reference index, and class histogram are computed once per
 * session and cached so large heaps with tens of millions of objects are not re-analyzed on
 * subsequent queries.
 *
 * <p>The Dominator Tree endpoint expands lazily one parent at a time (defaulting to 100 direct
 * children per page).
 */
public final class HeapApi {

    private final SessionManager sessions;

    public HeapApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/heap/classes", this::classes);
        router.get("/api/sessions/{id}/heap/dominators", this::dominators);
        router.get("/api/sessions/{id}/heap/objects/{oid}", this::object);
        router.get("/api/sessions/{id}/heap/objects/{oid}/refs/out", this::refsOut);
        router.get("/api/sessions/{id}/heap/objects/{oid}/refs/in", this::refsIn);
        router.get("/api/sessions/{id}/heap/objects/{oid}/gcroot", this::gcRoot);
        router.get("/api/sessions/{id}/heap/leaks", this::leaks);
    }

    // ---------------- Class histogram ----------------

    private HttpResponse classes(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        ClassHistogram histogram = histogram(session);
        int limit = request.queryInt("limit", 1000);
        String sort = request.query("sort", "retained");
        // only=new restricts to classes with instances allocated after markHeap; reject if heap was never marked
        String only = request.query("only", "");
        final boolean marked = histogram.markPresent();
        if (!only.isEmpty() && !only.equals("new")) {
            throw HttpException.badRequest("only must be 'new'");
        }
        if (only.equals("new") && !marked) {
            throw HttpException.badRequest("Heap was not marked (markHeap) before capturing this snapshot; new instances cannot be distinguished");
        }

        List<ClassHistogram.Entry> entries = new ArrayList<>(
                only.equals("new") ? histogram.entriesWithNewInstances() : histogram.entries());
        Comparator<ClassHistogram.Entry> comparator = switch (sort) {
            case "retained" -> Comparator.comparingLong(ClassHistogram.Entry::retainedSizeSum).reversed();
            case "shallow" -> Comparator.comparingLong(ClassHistogram.Entry::shallowSize).reversed();
            case "count" -> Comparator.comparingLong(ClassHistogram.Entry::instanceCount).reversed();
            case "name" -> Comparator.comparing(ClassHistogram.Entry::className);
            case "new" -> Comparator.comparingLong(ClassHistogram.Entry::newInstances).reversed();
            default -> throw HttpException.badRequest("sort must be retained, shallow, count, name, or new");
        };
        entries.sort(comparator);

        JsonWriter w = new JsonWriter(1 << 16);
        w.beginObject();
        w.field("totalObjects", histogram.totalInstances());
        w.field("totalShallow", histogram.totalShallowSize());
        w.field("totalClasses", histogram.entries().size());
        w.field("marked", marked);
        if (marked) {
            w.field("newObjects", histogram.newInstances());
            w.field("newShallow", histogram.newShallowSize());
        }
        w.name("classes").beginArray();
        int n = limit > 0 ? Math.min(limit, entries.size()) : entries.size();
        for (int i = 0; i < n; i++) {
            ClassHistogram.Entry e = entries.get(i);
            w.beginObject();
            w.field("classId", e.classId());
            w.field("name", ClassNames.pretty(e.className()));
            w.field("count", e.instanceCount());
            w.field("shallow", e.shallowSize());
            w.field("retained", e.retainedSizeSum());
            if (marked) {
                w.field("newCount", e.newInstances());
                w.field("newShallow", e.newShallowSize());
            }
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    // ---------------- Dominator Tree ----------------

    private HttpResponse dominators(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapGraph graph = graph(session);
        DominatorTree tree = dominators(session);
        int parent = request.queryInt("parent", -1);
        int offset = Math.max(0, request.queryInt("offset", 0));
        int limit = request.queryInt("limit", 100);
        Set<Integer> leaked = leakObjectIds(session);

        int[] children;
        if (parent < 0) {
            children = tree.topLevelObjects();
        } else {
            checkObjectId(graph, parent);
            children = tree.childrenOf(parent);
        }

        JsonWriter w = new JsonWriter(1 << 14);
        w.beginObject();
        w.field("parent", parent);
        w.field("total", children.length);
        w.name("children").beginArray();
        int end = limit > 0 ? Math.min(children.length, offset + limit) : children.length;
        for (int i = offset; i < end; i++) {
            int oid = children[i];
            w.beginObject();
            w.field("oid", oid);
            w.field("className", className(graph, oid));
            w.field("shallow", graph.shallowSizeOf(oid));
            w.field("retained", tree.retainedSize(oid));
            w.field("childCount", tree.childCountOf(oid));
            w.field("label", leaked.contains(oid) ? "LEAKED" : "");
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    // ---------------- Single object details ----------------

    private HttpResponse object(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapGraph graph = graph(session);
        int oid = request.pathParamInt("oid");
        checkObjectId(graph, oid);
        DominatorTree tree = dominators(session);
        ReverseRefIndex reverse = reverse(session);
        Set<Integer> leaked = leakObjectIds(session);

        JsonWriter w = new JsonWriter(1024);
        w.beginObject();
        w.field("oid", oid);
        w.field("classId", graph.classIdOf(oid));
        w.field("className", describeObject(session, graph, oid));
        w.field("shallow", graph.shallowSizeOf(oid));
        w.field("retained", tree.retainedSize(oid));
        w.field("reachable", tree.isReachable(oid));
        w.field("gcRoot", graph.isGcRoot(oid));
        w.field("rootType", rootTypeOf(graph.roots(), oid));
        int idom = tree.idomOf(oid);
        w.field("dominator", idom);
        w.field("childCount", tree.childCountOf(oid));
        w.field("outRefs", graph.refCountOf(oid));
        w.field("inRefs", reverse.predecessorCount(oid));
        w.field("label", leaked.contains(oid) ? "LEAKED" : "");
        w.field("describe", graph.describe(oid));
        writeValueSummary(w, session, graph, oid);
        w.endObject();
        return HttpResponse.json(w);
    }

    /**
     * Writes the object value summary: array length, String character count, collection element
     * count, and sampled String content.
     *
     * <ul>
     *   <li>{@code valueKind}: {@code array}, {@code string}, {@code collection}, or {@code ""}
     *       when none applies;
     *   <li>{@code value}: numeric length/size, or {@code -1} when not recorded in the snapshot
     *       (kept distinct from {@code 0});
     *   <li>{@code text}: sampled String content;
     *   <li>{@code hasText}: distinguishes an empty String ({@code hasText=true, text=""}) from an
     *       unsampled String ({@code hasText=false, text=""}).
     * </ul>
     */
    private static void writeValueSummary(JsonWriter w, Session session, HeapGraph graph, int oid) {
        String kind = valueKindOf(graph, oid);
        w.field("valueKind", kind);
        if (kind.isEmpty()) {
            return;
        }
        HeapPrimitives primitives = session.heapPrimitives();
        w.field("value", primitives.valueOf(oid));
        if (!kind.equals("string")) {
            return;
        }
        // Only a bounded sample of distinct String hashes (<= 256 bytes) is retained in the snapshot
        String text = primitives.sampleOf(primitives.hashOf(oid));
        w.field("hasText", text != null);
        w.field("text", text == null ? "" : text);
    }

    /**
     * Classifies an object's primitive summary kind ({@code array}, {@code string},
     * {@code collection}, or {@code ""}), shared with {@link HeapWalkerApi}.
     */
    static String valueKindOf(HeapGraph graph, int oid) {
        int classId = graph.classIdOf(oid);
        if (classId < 0 || classId >= graph.classes().size()) {
            return "";
        }
        if (graph.classes().isArray(classId)) {
            return "array";
        }
        String jvmName = graph.classes().name(classId);
        if ("java/lang/String".equals(jvmName)) {
            return "string";
        }
        return EmptyCollectionInspection.recordsSize(jvmName) ? "collection" : "";
    }

    private HttpResponse refsOut(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapGraph graph = graph(session);
        DominatorTree tree = dominators(session);
        int oid = request.pathParamInt("oid");
        checkObjectId(graph, oid);
        int offset = Math.max(0, request.queryInt("offset", 0));
        int limit = request.queryInt("limit", 200);

        long start = graph.refStartOf(oid);
        int total = graph.refCountOf(oid);
        int end = limit > 0 ? Math.min(total, offset + limit) : total;
        RefEdgeCodec codec = codec(session);

        JsonWriter w = new JsonWriter(4096);
        w.beginObject();
        w.field("oid", oid);
        w.field("direction", "out");
        w.field("total", total);
        w.name("refs").beginArray();
        for (int i = offset; i < end; i++) {
            long edge = start + i;
            int target = graph.refTargetAt(edge);
            w.beginObject();
            w.field("oid", target);
            w.field("className", describeObject(session, graph, target));
            w.field("shallow", target >= 0 ? graph.shallowSizeOf(target) : 0);
            w.field("retained", target >= 0 ? tree.retainedSize(target) : 0);
            w.field("field", codec.nameAt(edge));
            w.field("kind", refKindName(codec.kindAt(edge)));
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    private HttpResponse refsIn(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapGraph graph = graph(session);
        DominatorTree tree = dominators(session);
        ReverseRefIndex reverse = reverse(session);
        int oid = request.pathParamInt("oid");
        checkObjectId(graph, oid);
        int offset = Math.max(0, request.queryInt("offset", 0));
        int limit = request.queryInt("limit", 200);

        int total = reverse.predecessorCount(oid);
        // Use long for edge index offsets so heaps with >2B reference edges do not overflow
        long from = reverse.predecessorStart(oid);
        RefEdgeCodec codec = codec(session);
        int end = limit > 0 ? Math.min(total, offset + limit) : total;

        JsonWriter w = new JsonWriter(4096);
        w.beginObject();
        w.field("oid", oid);
        w.field("direction", "in");
        w.field("total", total);
        w.name("refs").beginArray();
        for (int i = offset; i < end; i++) {
            int source = reverse.predecessorAt(from + i);
            long edge = graph.findEdge(source, oid);
            w.beginObject();
            w.field("oid", source);
            w.field("className", describeObject(session, graph, source));
            w.field("shallow", graph.shallowSizeOf(source));
            w.field("retained", tree.retainedSize(source));
            w.field("field", edge < 0 ? "" : codec.nameAt(edge));
            w.field("kind", edge < 0 ? "" : refKindName(codec.kindAt(edge)));
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    private HttpResponse gcRoot(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapGraph graph = graph(session);
        DominatorTree tree = dominators(session);
        int oid = request.pathParamInt("oid");
        checkObjectId(graph, oid);

        // Reuse the stateful BFS scratch buffers across requests under the session lock
        GcRootPathFinder finder = session.cached("heap.rootFinder",
                () -> new GcRootPathFinder(graph, reverse(session)));
        GcRootPathFinder.Path path;
        synchronized (session.lock()) {
            path = finder.shortestPathToRoot(oid);
        }

        JsonWriter w = new JsonWriter(4096);
        w.beginObject();
        w.field("oid", oid);
        w.field("found", path != null);
        w.name("path").beginArray();
        if (path != null) {
            int[] ids = path.objectIds();
            long[] edges = path.edges();
            for (int i = 0; i < ids.length; i++) {
                w.beginObject();
                w.field("oid", ids[i]);
                w.field("className", describeObject(session, graph, ids[i]));
                w.field("shallow", graph.shallowSizeOf(ids[i]));
                w.field("retained", tree.retainedSize(ids[i]));
                // Hop i is referenced from hop i-1 via edges[i-1]; the GC root at i=0 has no incoming edge
                w.field("field", i == 0 || edges[i - 1] < 0 ? "" : codec(session).nameAt(edges[i - 1]));
                w.field("root", i == 0);
                w.field("rootType", i == 0 ? rootTypeOf(graph.roots(), ids[i]) : "");
                w.endObject();
            }
        }
        w.endArray();
        w.field("text", path == null ? "" : finder.describe(path));
        w.endObject();
        return HttpResponse.json(w);
    }

    // ---------------- Leak Suspects ----------------

    private HttpResponse leaks(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapGraph graph = graph(session);
        DominatorTree tree = dominators(session);
        List<LeakSuspectAnalyzer.Suspect> suspects = suspects(session);

        JsonWriter w = new JsonWriter(8192);
        w.beginObject();
        w.field("totalReachable", tree.totalReachableSize());
        w.field("reachableObjects", tree.reachableCount());
        w.field("threshold", LeakSuspectAnalyzer.DEFAULT_THRESHOLD);
        w.name("suspects").beginArray();
        for (LeakSuspectAnalyzer.Suspect s : suspects) {
            w.beginObject();
            w.field("oid", s.objectId());
            w.field("className", className(graph, s.objectId()));
            w.field("description", s.description());
            w.field("retained", s.retainedSize());
            w.field("share", s.shareOfHeap());
            w.field("accumulationOid", s.accumulationObjectId());
            w.field("accumulationDescription", s.accumulationDescription());
            // Report total retained bytes of the accumulation point as the true denominator for topClasses shares
            w.field("accumulationRetained", tree.retainedSize(s.accumulationObjectId()));
            w.field("summary", s.summary());
            w.name("topClasses").beginArray();
            for (LeakSuspectAnalyzer.ClassShare share : s.topClasses()) {
                w.beginObject();
                w.field("className", share.className());
                w.field("retained", share.retainedBytes());
                w.field("count", share.instanceCount());
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    // ---------------- Shared computation & session caches ----------------

    /** Returns the snapshot's {@link HeapGraph}, throwing HTTP 404 if no heap data was captured. */
    static HeapGraph graph(Session session) {
        HeapGraph graph = session.heapGraph();
        if (graph == null || graph.objectCount() == 0) {
            throw HttpException.notFound("Snapshot contains no heap data");
        }
        return graph;
    }

    /**
     * Reverse reference index registered via {@code cachedCloseable} so temporary disk-backed pages
     * are deterministically released when the session closes.
     */
    static ReverseRefIndex reverse(Session session) {
        return session.cachedCloseable("heap.reverse", () -> ReverseRefIndex.build(graph(session)));
    }

    /**
     * Disk-cached Dominator Tree keyed by reference-strength mask and registered via
     * {@code cachedCloseable} so temporary files and page-cache budgets are deterministically freed.
     */
    static DominatorTree dominators(Session session) {
        RetainedOptions options = RetainedOptions.STRONG_ONLY;
        return session.cachedCloseable("heap.dominators." + options.mask(),
                () -> DominatorTreeCache.open(graph(session), session.storageFile(),
                        StorageMode.AUTO, options));
    }

    /**
     * Reference edge decoder cached per session (handles legacy native agent field-order detection;
     * see {@link RefEdgeCodec}).
     */
    static RefEdgeCodec codec(Session session) {
        return session.cached("heap.refCodec", () -> RefEdgeCodec.detect(graph(session)));
    }

    /**
     * Reverse lookup index for {@code java.lang.Class} instances so static-field holders identify
     * which class they represent.
     */
    static ClassObjectIndex classObjects(Session session) {
        return session.cached("heap.classObjects",
                () -> ClassObjectIndex.build(graph(session), codec(session)));
    }

    /** Formats an object's display name, annotating {@code java.lang.Class} objects with their target class. */
    static String describeObject(Session session, HeapGraph graph, int oid) {
        return classObjects(session).describe(graph, oid, className(graph, oid));
    }

    /**
     * Cached heap inspections instance so finding URLs ({@code inspection:large-arrays/0}) resolve
     * deterministically across page reloads and Heap Walker drill-downs.
     */
    static Inspections inspections(Session session) {
        return session.cached("heap.inspections", () -> new Inspections(new InspectionContext(
                graph(session), dominators(session), codec(session),
                InspectionOptions.defaults(), session.heapPrimitives())));
    }

    /**
     * Shared session {@link HeapWalker} configured with the {@link Inspections} finding resolver
     * and registered via {@code cachedCloseable} to release scratch buffers and disk pages on close.
     */
    static HeapWalker walker(Session session) {
        return session.cachedCloseable("heap.walker", () -> {
            HeapWalker walker = new HeapWalker(graph(session), dominators(session), reverse(session));
            walker.findingResolver(inspections(session));
            return walker;
        });
    }

    static ClassHistogram histogram(Session session) {
        return session.cached("heap.histogram",
                () -> ClassHistogram.compute(graph(session), dominators(session)));
    }

    private List<LeakSuspectAnalyzer.Suspect> suspects(Session session) {
        return session.cached("heap.leaks", () -> {
            HeapGraph graph = graph(session);
            return new LeakSuspectAnalyzer(graph, dominators(session))
                    .describer(oid -> describeObject(session, graph, oid))
                    .analyze();
        });
    }

    /** Object IDs marked as LEAKED in the Dominator Tree: each leak suspect and its accumulation point. */
    private Set<Integer> leakObjectIds(Session session) {
        return session.cached("heap.leakIds", () -> {
            Set<Integer> ids = new HashSet<>();
            for (LeakSuspectAnalyzer.Suspect s : suspects(session)) {
                ids.add(s.objectId());
                ids.add(s.accumulationObjectId());
            }
            return ids;
        });
    }

    static void checkObjectId(HeapGraph graph, int oid) {
        if (oid < 0 || oid >= graph.objectCount()) {
            throw HttpException.notFound("Object not found: " + oid + " (heap object count: " + graph.objectCount() + ")");
        }
    }

    static String className(HeapGraph graph, int oid) {
        if (oid < 0 || oid >= graph.objectCount()) {
            return "";
        }
        int classId = graph.classIdOf(oid);
        return classId >= 0 && classId < graph.classes().size()
                ? ClassNames.pretty(graph.classes().name(classId)) : "UnknownClass#" + classId;
    }

    /** Linear scan for single-object detail views to report whether an object is a GC root and its root type. */
    static String rootTypeOf(HeapRoots roots, int oid) {
        for (int i = 0; i < roots.count(); i++) {
            if (roots.objectIdAt(i) == oid) {
                return VlxFormat.rootTypeName(roots.rootTypeAt(i));
            }
        }
        return "";
    }

    static String refKindName(int kind) {
        return switch (kind) {
            case VlxFormat.REF_FIELD -> "Field";
            case VlxFormat.REF_ARRAY_ELEMENT -> "Array Element";
            case VlxFormat.REF_STATIC_FIELD -> "Static Field";
            case VlxFormat.REF_CLASS -> "Class";
            case VlxFormat.REF_CLASS_LOADER -> "Class Loader";
            case VlxFormat.REF_SIGNERS -> "Signers";
            case VlxFormat.REF_PROTECTION_DOMAIN -> "Protection Domain";
            case VlxFormat.REF_INTERFACE -> "Interface";
            case VlxFormat.REF_SUPERCLASS -> "Superclass";
            case VlxFormat.REF_CONSTANT_POOL -> "Constant Pool";
            default -> "Other(" + kind + ")";
        };
    }
}
