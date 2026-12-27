package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.GcRootPathFinder;
import io.vlinx.profiler.engine.objectset.HeapWalker;
import io.vlinx.profiler.engine.objectset.RefEdgeCodec;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.HeapPrimitives;

import java.util.List;

/**
 * Heap Walker REST endpoints: current object set, selection step chain, merged reference views,
 * GC root paths, and class loaders.
 *
 * <h2>Stateless Selection Chain in the URL</h2>
 *
 * <p>Every endpoint accepts a {@code steps} parameter such as {@code class:12|in|ofclass:45}
 * representing the entire selection chain. Storing no per-tab cursor state on the server ensures
 * that refreshing, bookmarking, and sharing URLs reproduce the exact view.
 *
 * <p>Replaying the chain on each request is amortized by prefix caching inside {@link HeapWalker}:
 * stepping back from step 5 to step 3 reuses the first three cached steps without recomputation.
 *
 * <h2>Merged Reference Views Instead of Raw Reference Lists</h2>
 *
 * <p>Once tens of thousands of {@code byte[]} instances are selected, inspecting individual
 * referrers one by one is unhelpful. Aggregating outgoing, incoming, and dominating references by
 * class across the entire object set reveals which holder classes retain how much memory, and each
 * aggregated row can become the next selection step directly.
 */
public final class HeapWalkerApi {

    /** Maximum rows returned per response to keep payloads responsive in the browser. */
    private static final int MAX_ROWS = 2000;

    private final SessionManager sessions;

    public HeapWalkerApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/heap/walker", this::chain);
        router.get("/api/sessions/{id}/heap/walker/objects", this::objects);
        router.get("/api/sessions/{id}/heap/walker/classes", this::classes);
        router.get("/api/sessions/{id}/heap/walker/refs", this::refs);
        router.get("/api/sessions/{id}/heap/walker/gcroots", this::gcRoots);
        router.get("/api/sessions/{id}/heap/loaders", this::loaders);
    }

    // ---------------- Selection Chain ----------------

    private HttpResponse chain(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapGraph graph = HeapApi.graph(session);
        HeapWalker walker = walker(session);
        String spec = request.query("steps", "");
        List<HeapWalker.ChainStep> steps = describe(walker, spec);

        JsonWriter w = new JsonWriter(4096);
        w.beginObject();
        w.field("steps", spec);
        w.field("heapObjects", graph.objectCount());
        w.field("heapShallow", HeapApi.dominators(session).totalReachableSize());
        w.name("chain").beginArray();
        for (HeapWalker.ChainStep step : steps) {
            w.beginObject();
            w.field("index", step.index());
            w.field("spec", step.spec());
            w.field("kind", step.kind());
            w.field("title", step.title());
            w.field("objects", step.objectCount());
            w.field("shallow", step.shallowSize());
            w.field("retained", step.retainedSize());
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    // ---------------- Current Object Set Views ----------------

    private HttpResponse objects(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapWalker walker = walker(session);
        String spec = request.query("steps", "");
        int offset = Math.max(0, request.queryInt("offset", 0));
        int limit = clamp(request.queryInt("limit", 200));
        String sort = request.query("sort", "retained");
        if (!sort.equals("retained") && !sort.equals("shallow") && !sort.equals("id")) {
            throw HttpException.badRequest("sort must be retained, shallow, or id");
        }
        List<HeapWalker.ObjectRow> rows;
        long total;
        try {
            rows = walker.objects(spec, offset, limit, sort);
            total = totalOf(walker, spec);
        } catch (IllegalArgumentException e) {
            throw HttpException.badRequest(e.getMessage());
        }

        JsonWriter w = new JsonWriter(1 << 14);
        w.beginObject();
        w.field("steps", spec);
        w.field("total", total);
        w.field("offset", offset);
        // Populates the same value summary shown in object details: array length, String length, or collection size.
        // A single page has at most a few hundred rows, so one binary search per row is negligible.
        HeapGraph graph = HeapApi.graph(session);
        HeapPrimitives primitives = session.heapPrimitives();
        w.name("objects").beginArray();
        for (HeapWalker.ObjectRow row : rows) {
            w.beginObject();
            w.field("oid", row.objectId());
            w.field("classId", row.classId());
            w.field("className", row.className());
            w.field("shallow", row.shallowSize());
            w.field("retained", row.retainedSize());
            String valueKind = HeapApi.valueKindOf(graph, row.objectId());
            w.field("valueKind", valueKind);
            if (!valueKind.isEmpty()) {
                // -1 indicates primitive values were not recorded in this snapshot, distinct from a value of 0.
                w.field("value", primitives.valueOf(row.objectId()));
            }
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    private HttpResponse classes(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapWalker walker = walker(session);
        String spec = request.query("steps", "");
        int limit = clamp(request.queryInt("limit", MAX_ROWS));
        List<HeapWalker.ClassRow> rows;
        try {
            rows = walker.classBreakdown(spec, limit);
        } catch (IllegalArgumentException e) {
            throw HttpException.badRequest(e.getMessage());
        }

        JsonWriter w = new JsonWriter(1 << 14);
        w.beginObject();
        w.field("steps", spec);
        w.name("classes").beginArray();
        for (HeapWalker.ClassRow row : rows) {
            w.beginObject();
            w.field("classId", row.classId());
            w.field("name", row.className());
            w.field("count", row.objectCount());
            w.field("shallow", row.shallowSize());
            w.field("retained", row.retainedSizeSum());
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    /**
     * Merged references view where {@code direction} is {@code out}, {@code in}, or {@code dominating}.
     *
     * <p>The {@code retained} column sums individual retained sizes and is therefore an upper bound
     * rather than an exact union size: when one object dominates another within the group, the nested
     * subtree is counted more than once. It is intended for ranking suspects and labeled accordingly in the UI.
     */
    private HttpResponse refs(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapWalker walker = walker(session);
        String spec = request.query("steps", "");
        int limit = clamp(request.queryInt("limit", MAX_ROWS));
        String direction = request.query("direction", "in");
        HeapWalker.Direction dir = switch (direction) {
            case "out" -> HeapWalker.Direction.OUT;
            case "in" -> HeapWalker.Direction.IN;
            case "dominating" -> HeapWalker.Direction.DOMINATING;
            default -> throw HttpException.badRequest("direction must be out, in, or dominating");
        };
        List<HeapWalker.MergedRefRow> rows;
        try {
            rows = walker.mergedRefs(spec, dir, limit);
        } catch (IllegalArgumentException e) {
            throw HttpException.badRequest(e.getMessage());
        }

        JsonWriter w = new JsonWriter(1 << 14);
        w.beginObject();
        w.field("steps", spec);
        w.field("direction", direction);
        w.name("rows").beginArray();
        for (HeapWalker.MergedRefRow row : rows) {
            w.beginObject();
            w.field("classId", row.classId());
            w.field("name", row.className());
            w.field("count", row.objectCount());
            w.field("edges", row.edgeCount());
            w.field("shallow", row.shallowSize());
            w.field("retained", row.retainedSizeSum());
            w.name("fields").beginArray();
            for (String field : row.fields()) {
                w.value(field);
            }
            w.endArray();
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    /**
     * Shortest paths to GC roots for representative objects in the current object set.
     *
     * <p>Only the top few objects by retained size are queried because objects in the same selection
     * typically share near-identical paths to GC roots; returning thousands of duplicate paths adds
     * payload cost without extra signal.
     *
     * <p>Multiple distinct routes are returned per target object rather than only the single shortest
     * path. When an object is also temporarily referenced by a JNI local reference or stack frame,
     * the 1-hop path merely shows that it is currently a root, whereas an alternate path reveals the
     * long-lived static field holding it (for example, {@code DemoApp.LEAKED}).
     */
    private HttpResponse gcRoots(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapGraph graph = HeapApi.graph(session);
        DominatorTree tree = HeapApi.dominators(session);
        HeapWalker walker = walker(session);
        String spec = request.query("steps", "");
        int limit = Math.max(1, Math.min(20, request.queryInt("limit", 3)));
        int routes = Math.max(1, Math.min(10, request.queryInt("routes", 3)));

        int[] targets;
        try {
            targets = walker.topObjects(spec, limit);
        } catch (IllegalArgumentException e) {
            throw HttpException.badRequest(e.getMessage());
        }

        // GcRootPathFinder owns object-count-sized work arrays and is stateful; cache one instance
        // per session and serialize searches on the session lock.
        GcRootPathFinder finder = session.cached("heap.rootFinder",
                () -> new GcRootPathFinder(graph, HeapApi.reverse(session)));
        RefEdgeCodec codec = HeapApi.codec(session);

        JsonWriter w = new JsonWriter(1 << 14);
        w.beginObject();
        w.field("steps", spec);
        w.name("paths").beginArray();
        for (int oid : targets) {
            List<GcRootPathFinder.Path> found;
            synchronized (session.lock()) {
                found = finder.shortestPathsToRoot(oid, routes);
            }
            if (found.isEmpty()) {
                w.beginObject();
                w.field("oid", oid);
                w.field("className", HeapApi.describeObject(session, graph, oid));
                w.field("retained", tree.retainedSize(oid));
                w.field("route", 0);
                w.field("found", false);
                w.name("path").beginArray().endArray();
                w.endObject();
                continue;
            }
            for (int r = 0; r < found.size(); r++) {
                GcRootPathFinder.Path path = found.get(r);
                w.beginObject();
                w.field("oid", oid);
                w.field("className", HeapApi.describeObject(session, graph, oid));
                w.field("retained", tree.retainedSize(oid));
                w.field("route", r);
                w.field("found", true);
                w.name("path").beginArray();
                int[] ids = path.objectIds();
                long[] edges = path.edges();
                for (int i = 0; i < ids.length; i++) {
                    w.beginObject();
                    w.field("oid", ids[i]);
                    w.field("className", HeapApi.describeObject(session, graph, ids[i]));
                    w.field("shallow", graph.shallowSizeOf(ids[i]));
                    w.field("retained", tree.retainedSize(ids[i]));
                    // Node i is referenced from node i - 1 via edges[i - 1]; the root node has no incoming edge.
                    w.field("field", i == 0 || edges[i - 1] < 0 ? "" : codec.nameAt(edges[i - 1]));
                    w.field("kind", i == 0 || edges[i - 1] < 0
                            ? "" : HeapApi.refKindName(codec.kindAt(edges[i - 1])));
                    w.field("root", i == 0);
                    w.field("rootType", i == 0 ? HeapApi.rootTypeOf(graph.roots(), ids[i]) : "");
                    w.endObject();
                }
                w.endArray();
                w.endObject();
            }
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    // ---------------- Class Loaders ----------------

    private HttpResponse loaders(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapWalker walker = walker(session);
        List<HeapWalker.LoaderRow> rows = walker.loaders();

        JsonWriter w = new JsonWriter(4096);
        w.beginObject();
        w.name("loaders").beginArray();
        for (HeapWalker.LoaderRow row : rows) {
            w.beginObject();
            w.field("name", row.name());
            w.field("classes", row.classCount());
            w.field("instances", row.instanceCount());
            w.endObject();
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    // ---------------- Shared Helpers ----------------

    /** Returns the session-scoped {@link HeapWalker} shared with {@link HeapApi#walker(Session)}. */
    private HeapWalker walker(Session session) {
        return HeapApi.walker(session);
    }

    private static List<HeapWalker.ChainStep> describe(HeapWalker walker, String spec) {
        try {
            return walker.describe(spec);
        } catch (IllegalArgumentException e) {
            throw HttpException.badRequest(e.getMessage());
        }
    }

    private static long totalOf(HeapWalker walker, String spec) {
        List<HeapWalker.ChainStep> chain = walker.describe(spec);
        return chain.isEmpty() ? 0 : chain.get(chain.size() - 1).objectCount();
    }

    private static int clamp(int limit) {
        return limit <= 0 ? MAX_ROWS : Math.min(limit, MAX_ROWS);
    }
}
