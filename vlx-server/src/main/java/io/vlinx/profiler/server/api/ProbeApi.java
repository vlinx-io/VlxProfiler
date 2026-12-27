package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.CallTree;
import io.vlinx.profiler.engine.ProbeBacktrace;
import io.vlinx.profiler.engine.ProbeCallTree;
import io.vlinx.profiler.engine.ProbeHotSpots;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.ControlObjectCursor;
import io.vlinx.profiler.snapshot.ProbeEventCursor;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.StringPool;
import io.vlinx.profiler.snapshot.ThreadTable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Probes API: probe list, event list, payload-grouped hot spots, and per-event stack traces.
 *
 * <p>Probe events answer what an external call did and how long it took -- for example, a SQL
 * statement recorded by the JDBC probe or an incoming request recorded by the HTTP probe.
 * Unlike CPU views (which measure where threads burned CPU cycles), probes capture wall-clock
 * call latency, including time spent waiting on a remote database or network socket where the
 * thread consumes almost no CPU.
 */
public final class ProbeApi {

    private static final int DEFAULT_LIMIT = 2000;
    private static final int GROUP_LIMIT = 200;

    private final SessionManager sessions;

    public ProbeApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/probes", this::list);
        router.get("/api/sessions/{id}/probes/events", this::events);
        router.get("/api/sessions/{id}/probes/hotspots", this::hotspots);
        router.get("/api/sessions/{id}/probes/backtrace", this::backtrace);
        router.get("/api/sessions/{id}/probes/splits", this::splits);
        router.get("/api/sessions/{id}/probes/telemetry", this::telemetry);
        router.get("/api/sessions/{id}/probes/controls", this::controls);
        router.get("/api/sessions/{id}/probes/events/{eventId}", this::eventDetail);
    }

    // ---------------- Probe List ----------------

    private HttpResponse list(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        JsonWriter w = new JsonWriter(4096);
        synchronized (session.lock()) {
            ProbeEventCursor events = session.reader().probeEvents();
            Probes probes = Probes.of(session);

            // Aggregate event count and total duration per probe ID. At most a few dozen probes exist,
            // so a flat array is simpler and faster than a hash map.
            int max = probes.maxId();
            for (int i = 0; i < events.count(); i++) {
                max = Math.max(max, events.probeIdAt(i));
            }
            long[] count = new long[max + 1];
            long[] total = new long[max + 1];
            long[] threw = new long[max + 1];
            for (int i = 0; i < events.count(); i++) {
                int id = events.probeIdAt(i);
                count[id]++;
                total[id] += events.durationAt(i);
                if (events.threwAt(i)) {
                    threw[id]++;
                }
            }

            w.beginObject();
            w.field("total", events.count());
            w.field("stackDepth", probes.stackDepth());
            w.name("probes").beginArray();
            for (int id = 0; id <= max; id++) {
                // Skip unused IDs that have neither registered metadata nor recorded events.
                if (count[id] == 0 && probes.nameOf(id).isEmpty()) {
                    continue;
                }
                w.beginObject();
                w.field("id", id);
                w.field("name", probes.nameOf(id));
                w.field("displayName", probes.displayNameOf(id));
                w.field("eventCount", count[id]);
                w.field("totalNanos", total[id]);
                w.field("threwCount", threw[id]);
                // Events dropped due to rate limiting. Omitting this would make a throttled spike
                // look like an idle period, hiding the exact burst that needed attention.
                w.field("throttledCount", probes.throttledOf(id));
                // Flag user-defined custom probes to distinguish built-in payload extractors
                // from user-configured ones.
                w.field("custom", probes.isCustom(id));
                // Overhead of resolving payload strings on custom probes, measured directly at runtime
                // since user-selected extractor methods have arbitrary cost.
                w.field("resolveNanos", probes.statLong(id, "resolveNanos"));
                w.field("resolveCalls", probes.statLong(id, "resolveCalls"));
                w.field("resolveFailures", probes.statLong(id, "resolveFailures"));
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    // ---------------- Event List ----------------

    private HttpResponse events(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        int probe = request.queryInt("probe", -1);
        int thread = request.queryInt("thread", -1);
        String keyword = request.query("q", "").trim().toLowerCase(Locale.ROOT);
        String split = request.query("split", "");
        String sort = request.query("sort", "time");
        long minNanos = parseLong(request.query("minNanos", "0"));
        int limit = clamp(request.queryInt("limit", DEFAULT_LIMIT), 1, 200_000);
        int offset = Math.max(0, request.queryInt("offset", 0));

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            ProbeEventCursor events = session.reader().probeEvents();
            Probes probes = Probes.of(session);
            Names names = Names.of(session);

            List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < events.count(); i++) {
                if (probe >= 0 && events.probeIdAt(i) != probe) {
                    continue;
                }
                if (thread >= 0 && events.threadIdAt(i) != thread) {
                    continue;
                }
                if (!split.isEmpty() && !split.equals(events.splitAt(i))) {
                    continue;
                }
                if (events.durationAt(i) < minNanos) {
                    continue;
                }
                if (!keyword.isEmpty()
                        && !events.payloadAt(i).toLowerCase(Locale.ROOT).contains(keyword)) {
                    continue;
                }
                ids.add(i);
            }
            if ("duration".equals(sort)) {
                ids.sort((a, b) -> Long.compare(events.durationAt(b), events.durationAt(a)));
            }

            w.beginObject();
            w.field("total", ids.size());
            w.name("events").beginArray();
            for (int i = offset; i < ids.size() && i < offset + limit; i++) {
                writeEvent(w, events, probes, names, ids.get(i));
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    private static void writeEvent(JsonWriter w, ProbeEventCursor events, Probes probes,
                                   Names names, int i) {
        w.beginObject();
        w.field("id", i);
        w.field("timeNanos", events.timeAt(i));
        w.field("durationNanos", events.durationAt(i));
        w.field("probeId", events.probeIdAt(i));
        w.field("probeName", probes.displayNameOf(events.probeIdAt(i)));
        w.field("eventType", events.eventTypeAt(i));
        w.field("eventTypeName", probes.eventTypeName(events.probeIdAt(i),
                events.eventTypeAt(i)));
        w.field("threadId", events.threadIdAt(i));
        w.field("threadName", names.thread(events.threadIdAt(i)));
        w.field("payload", events.payloadAt(i));
        w.field("threw", events.threwAt(i));
        w.field("hasStack", events.hasStackAt(i));
        w.field("stackTop", names.stackTop(events.stackIdAt(i)));
        w.field("split", events.splitAt(i));
        w.endObject();
    }

    // ---------------- Hot Spots Grouped by Payload ----------------

    private HttpResponse hotspots(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        int probe = request.queryInt("probe", -1);
        String sort = request.query("sort", "total");
        // Filter to events nested under a specific split context (e.g., drilling down from an HTTP
        // endpoint to its SQL queries so shared queries are separated per endpoint).
        String split = request.query("split", "");
        int limit = clamp(request.queryInt("limit", GROUP_LIMIT), 1, 5000);

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            ProbeEventCursor events = session.reader().probeEvents();
            Probes probes = Probes.of(session);

            // Grouping lives in the engine module so single-snapshot views and snapshot comparisons
            // share the exact same aggregation logic.
            //
            // Within a single snapshot, grouping by string-pool index avoids repeated string comparisons
            // because identical normalized SQL strings share one pool index. Cross-snapshot comparison
            // groups by text instead since each snapshot has its own string pool.
            ProbeHotSpots.Result result = ProbeHotSpots.byPayloadIndex(events, probe, split,
                    ProbeHotSpots.Sort.parse(sort));
            List<ProbeHotSpots.Group> list = result.groups();

            w.beginObject();
            // Total group count after filtering and before truncation (e.g. "showing top 200 of 1,630 groups").
            w.field("groupCount", list.size());
            w.field("totalNanos", result.totalNanos());
            w.field("split", split);
            w.field("hasSplits", events.hasSplits());
            w.name("groups").beginArray();
            for (int i = 0; i < list.size() && i < limit; i++) {
                ProbeHotSpots.Group g = list.get(i);
                w.beginObject();
                w.field("payload", g.payload());
                w.field("probeId", g.probeId());
                w.field("probeName", probes.displayNameOf(g.probeId()));
                w.field("count", g.count());
                w.field("totalNanos", g.totalNanos());
                w.field("avgNanos", g.avgNanos());
                w.field("minNanos", Math.max(0, g.minNanos()));
                w.field("maxNanos", g.maxNanos());
                w.field("threwCount", g.threwCount());
                w.field("sampleEventId", g.sampleEventId());
                // Concrete example text alongside a normalized template (e.g. actual parameter values
                // behind "where id = ?").
                w.field("sampleText", probes.sampleOf(g.payloadIdx()));
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    // ---------------- Backtrace for a Single Payload ----------------

    /**
     * Builds a merged backtrace (reverse call tree) across all events matching a given payload.
     *
     * <p>Inspecting a single sample event only reveals the stack trace of the slowest execution.
     * When the same SQL query is issued from multiple code paths (list endpoint, export job,
     * cache-miss fallback), merging all stacks into a backtrace exposes every caller and its share.
     *
     * <p>Serialized in the same flat-array-with-parent-index format as CPU backtraces so the UI
     * can reuse the same tree renderer.
     */
    private HttpResponse backtrace(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        String payload = request.query("payload", "");
        if (payload.isEmpty()) {
            throw HttpException.badRequest("Missing required query parameter: payload");
        }
        int probe = request.queryInt("probe", -1);
        String split = request.query("split", "");

        JsonWriter w = new JsonWriter(1 << 15);
        synchronized (session.lock()) {
            ProbeEventCursor events = session.reader().probeEvents();
            MethodTable methods = session.reader().methods();
            ProbeBacktrace.Result result = ProbeBacktrace.build(events, methods,
                    session.reader().stacks(), probe, split, payload);
            CallTree tree = result.tree();

            w.beginObject();
            w.field("payload", payload);
            w.field("eventCount", result.eventCount());
            w.field("totalNanos", result.totalNanos());
            // Report stackless events explicitly so users understand why tree counts may be lower
            // than the hot-spot group count (typically when recorded with probestack=0).
            w.field("noStackCount", result.noStackCount());
            w.field("stackDepth", Probes.of(session).stackDepth());
            // Use the tree's own total as the percentage denominator so stack-bearing paths sum to 100%.
            w.field("totalWeight", tree.totalTime());
            w.name("nodes").beginArray();
            writeTreeNodes(w, tree, methods);
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    /**
     * Serializes the backtrace as a flat pre-order array with parent indices so every parent
     * precedes its children and the frontend can index the tree in a single pass.
     */
    private static void writeTreeNodes(JsonWriter w, CallTree tree, MethodTable methods) {
        int n = tree.nodeCount();
        if (n == 0) {
            return;
        }
        // Re-number nodes in pre-order emission sequence so parent pointers reference output indices.
        int[] emitted = new int[n];
        java.util.Arrays.fill(emitted, -1);
        int[] stack = new int[n];
        int top = 0;
        int[] roots = tree.roots();
        // Push roots in reverse order so they pop in original order.
        for (int i = roots.length - 1; i >= 0; i--) {
            stack[top++] = roots[i];
        }
        int next = 0;
        while (top > 0) {
            int node = stack[--top];
            int parent = tree.parentOf(node);
            int id = next++;
            emitted[node] = id;
            int key = tree.keyOf(node);
            w.beginObject();
            w.field("id", id);
            w.field("parent", parent < 0 ? -1 : emitted[parent]);
            w.field("name", methods.dottedClassName(key) + "." + methods.methodName(key));
            w.field("sig", methods.signature(key));
            w.field("cls", methods.dottedClassName(key));
            w.field("total", tree.totalTime(node));
            w.field("self", tree.selfTime(node));
            w.field("count", tree.sampleCount(node));
            w.endObject();

            int[] children = tree.childrenOf(node);
            for (int i = children.length - 1; i >= 0; i--) {
                stack[top++] = children[i];
            }
        }
    }

    // ---------------- Split Context Ranking ----------------

    /**
     * Ranks split contexts (such as HTTP endpoints) by latency.
     *
     * <p>Measures the split probe's own events (e.g., end-to-end HTTP request duration), not the
     * sum of nested SQL queries underneath it. Request time also includes serialization, template
     * rendering, and lock contention; comparing request duration against nested probe time shows
     * immediately whether an endpoint is database-bound or slow elsewhere.
     *
     * <p>When {@code children=true}, includes the second-level breakdown of nested probe calls under
     * each split context so the UI tree view can compare multiple endpoints side by side without
     * shipping tens of thousands of child rows to flat list views that do not need them.
     */
    private HttpResponse splits(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        String sort = request.query("sort", "total");
        int limit = clamp(request.queryInt("limit", GROUP_LIMIT), 1, 5000);
        boolean withChildren = "true".equals(request.query("children", "false"));
        // Cap nested children per split so endpoints with thousands of microsecond tail queries
        // do not bloat the payload; truncation is signaled via childrenTruncated.
        int childLimit = clamp(request.queryInt("childLimit", 200), 1, 5000);

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            ProbeEventCursor events = session.reader().probeEvents();
            Probes probes = Probes.of(session);

            // Two-pass tree construction lives in the engine module and is shared across this list view,
            // the two-level tree view, and snapshot comparisons.
            ProbeCallTree.Tree tree = ProbeCallTree.build(events, probes::isSplitProbe);
            List<ProbeCallTree.Node> list = new ArrayList<>(tree.splits());
            if ("count".equals(sort)) {
                list.sort((a, b) -> Long.compare(b.count(), a.count()));
            } else if ("avg".equals(sort)) {
                list.sort((a, b) -> Long.compare(b.avgNanos(), a.avgNanos()));
            } else if ("max".equals(sort)) {
                list.sort((a, b) -> Long.compare(b.maxNanos(), a.maxNanos()));
            } else {
                list.sort((a, b) -> Long.compare(b.totalNanos(), a.totalNanos()));
            }

            w.beginObject();
            w.field("splitCount", list.size());
            w.field("hasSplits", events.hasSplits());
            // Report events executed outside any split context (schema init, data seeding, scheduled jobs)
            // so total counts reconcile cleanly.
            ProbeCallTree.Node outside = tree.outside();
            w.name("outside").beginObject()
                    .field("count", outside == null ? 0 : outside.nestedCount())
                    .field("totalNanos", outside == null ? 0 : outside.nestedNanos());
            if (withChildren) {
                // Include children on the fallback outside node so tree view counts match outside.count.
                w.field("name", ProbeCallTree.OUTSIDE);
                writeTreeChildren(w, probes, outside, childLimit);
            }
            w.endObject();
            w.name("splits").beginArray();
            for (int i = 0; i < list.size() && i < limit; i++) {
                ProbeCallTree.Node split = list.get(i);
                w.beginObject();
                w.field("name", split.label());
                w.field("probeId", split.probeId());
                w.field("probeName", probes.displayNameOf(split.probeId()));
                w.field("count", split.count());
                w.field("totalNanos", split.totalNanos());
                w.field("avgNanos", split.avgNanos());
                w.field("maxNanos", split.maxNanos());
                w.field("threwCount", split.threwCount());
                // Count and total duration of nested probe calls (such as SQL queries) under this split.
                w.field("nestedCount", split.nestedCount());
                w.field("nestedNanos", split.nestedNanos());
                if (withChildren) {
                    writeTreeChildren(w, probes, split, childLimit);
                }
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    /**
     * Writes the second-level child breakdown under a split node, pre-sorted by total duration descending.
     *
     * @param node null when the fallback outside node captured zero events, in which case an empty array is written
     */
    private static void writeTreeChildren(JsonWriter w, Probes probes, ProbeCallTree.Node node,
                                          int limit) {
        List<ProbeCallTree.Node> children = node == null ? List.of() : node.children();
        // Flag truncation explicitly so users know why child durations sum to less than nestedNanos.
        w.field("childrenTruncated", children.size() > limit);
        w.name("children").beginArray();
        for (int i = 0; i < children.size() && i < limit; i++) {
            ProbeCallTree.Node child = children.get(i);
            w.beginObject();
            w.field("name", child.label());
            w.field("probeId", child.probeId());
            w.field("probeName", probes.displayNameOf(child.probeId()));
            w.field("count", child.count());
            w.field("totalNanos", child.totalNanos());
            w.field("avgNanos", child.avgNanos());
            w.field("maxNanos", child.maxNanos());
            w.field("threwCount", child.threwCount());
            w.endObject();
        }
        w.endArray();
    }

    // ---------------- Probe Telemetry: Throughput & Average Latency ----------------

    /**
     * Time-bucketed throughput (events/sec) and average duration series for probes.
     *
     * <p>Computed on demand by bucketing the in-memory event cursor rather than storing a duplicate
     * pre-aggregated telemetry stream during recording. Exposes transient latency spikes that would
     * otherwise be averaged out in whole-recording hot-spot tables.
     */
    private HttpResponse telemetry(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        int probe = request.queryInt("probe", -1);
        String split = request.query("split", "");
        int buckets = clamp(request.queryInt("buckets", 120), 2, 2000);

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            ProbeEventCursor events = session.reader().probeEvents();
            long duration = SessionFacts.of(session).durationNanos();
            if (duration <= 0) {
                duration = 1;
            }
            long bucketNanos = Math.max(1, duration / buckets);

            long[] count = new long[buckets];
            long[] total = new long[buckets];
            for (int i = 0; i < events.count(); i++) {
                if (probe >= 0 && events.probeIdAt(i) != probe) {
                    continue;
                }
                if (!split.isEmpty() && !split.equals(events.splitAt(i))) {
                    continue;
                }
                int bucket = (int) (events.timeAt(i) / bucketNanos);
                if (bucket < 0 || bucket >= buckets) {
                    continue;
                }
                count[bucket]++;
                total[bucket] += events.durationAt(i);
            }

            w.beginObject();
            w.field("bucketNanos", bucketNanos);
            w.field("buckets", buckets);
            // Normalize counts to events per second so chart amplitude stays independent of bucket width.
            w.name("eventsPerSecond").beginArray();
            for (int i = 0; i < buckets; i++) {
                w.value(Math.round(count[i] * 1e9 / bucketNanos));
            }
            w.endArray();
            w.name("avgNanos").beginArray();
            for (int i = 0; i < buckets; i++) {
                w.value(count[i] == 0 ? 0 : total[i] / count[i]);
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    // ---------------- Control Objects: Leak Detection ----------------

    /**
     * Lists tracked control objects (such as JDBC connections) to surface resource leaks.
     *
     * <p>When {@code leaked=true}, filters to control objects that remained unclosed at the end of
     * the recording, each paired with the allocation/open stack trace that acquired it.
     */
    private HttpResponse controls(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        boolean leakedOnly = "true".equals(request.query("leaked", "false"));
        String sort = request.query("sort", "alive");
        int limit = clamp(request.queryInt("limit", DEFAULT_LIMIT), 1, 200_000);

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            ControlObjectCursor objects = session.reader().controlObjects();
            Probes probes = Probes.of(session);
            Names names = Names.of(session);
            long duration = SessionFacts.of(session).durationNanos();

            List<Integer> ids = new ArrayList<>();
            int leaked = 0;
            for (int i = 0; i < objects.count(); i++) {
                if (objects.isLeakedAt(i)) {
                    leaked++;
                }
                if (leakedOnly && !objects.isLeakedAt(i)) {
                    continue;
                }
                ids.add(i);
            }
            if ("alive".equals(sort)) {
                ids.sort((a, b) -> Long.compare(objects.aliveNanosAt(b, duration),
                        objects.aliveNanosAt(a, duration)));
            } else if ("open".equals(sort)) {
                ids.sort((a, b) -> Long.compare(objects.openNanosAt(a), objects.openNanosAt(b)));
            }

            w.beginObject();
            w.field("total", objects.count());
            w.field("leakedCount", leaked);
            w.field("matched", ids.size());
            w.name("objects").beginArray();
            for (int i = 0; i < ids.size() && i < limit; i++) {
                int idx = ids.get(i);
                w.beginObject();
                w.field("id", objects.idAt(idx));
                w.field("probeId", objects.probeIdAt(idx));
                w.field("probeName", probes.displayNameOf(objects.probeIdAt(idx)));
                w.field("name", objects.nameAt(idx));
                w.field("openNanos", objects.openNanosAt(idx));
                w.field("closeNanos", objects.closeNanosAt(idx));
                w.field("aliveNanos", objects.aliveNanosAt(idx, duration));
                w.field("leaked", objects.isLeakedAt(idx));
                w.field("threadId", objects.threadIdAt(idx));
                w.field("threadName", names.thread(objects.threadIdAt(idx)));
                w.field("openStackTop", names.stackTop(objects.openStackIdAt(idx)));
                w.name("openStack").beginArray();
                writeStack(w, session, objects.openStackIdAt(idx));
                w.endArray();
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    private static void writeStack(JsonWriter w, Session session, int stackId) {
        MethodTable methods = session.reader().methods();
        StackTree stacks = session.reader().stacks();
        if (stackId < 0 || stackId >= stacks.nodeCount()) {
            return;
        }
        for (int method : stacks.walkStack(stackId)) {
            if (method < 0 || method >= methods.size()) {
                continue;
            }
            w.beginObject();
            w.field("className", methods.dottedClassName(method));
            w.field("methodName", methods.methodName(method));
            w.field("signature", methods.signature(method));
            w.field("sourceFile", methods.sourceFile(method));
            w.endObject();
        }
    }

    // ---------------- Single Event: Full Stack Trace ----------------

    private HttpResponse eventDetail(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        int eventId = request.pathParamInt("eventId");

        JsonWriter w = new JsonWriter(1 << 14);
        synchronized (session.lock()) {
            ProbeEventCursor events = session.reader().probeEvents();
            if (eventId < 0 || eventId >= events.count()) {
                throw HttpException.notFound("Probe event #" + eventId + " not found in snapshot");
            }
            Probes probes = Probes.of(session);
            Names names = Names.of(session);
            MethodTable methods = session.reader().methods();
            StackTree stacks = session.reader().stacks();

            w.beginObject();
            writeEventFields(w, events, probes, names, eventId);
            w.name("stack").beginArray();
            int stackId = events.stackIdAt(eventId);
            if (stackId >= 0 && stackId < stacks.nodeCount()) {
                for (int method : stacks.walkStack(stackId)) {
                    if (method < 0 || method >= methods.size()) {
                        continue;
                    }
                    w.beginObject();
                    w.field("className", methods.dottedClassName(method));
                    w.field("methodName", methods.methodName(method));
                    w.field("signature", methods.signature(method));
                    w.field("sourceFile", methods.sourceFile(method));
                    w.endObject();
                }
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    private static void writeEventFields(JsonWriter w, ProbeEventCursor events, Probes probes,
                                         Names names, int i) {
        w.field("id", i);
        w.field("timeNanos", events.timeAt(i));
        w.field("durationNanos", events.durationAt(i));
        w.field("probeId", events.probeIdAt(i));
        w.field("probeName", probes.displayNameOf(events.probeIdAt(i)));
        w.field("eventType", events.eventTypeAt(i));
        w.field("eventTypeName", probes.eventTypeName(events.probeIdAt(i), events.eventTypeAt(i)));
        w.field("threadId", events.threadIdAt(i));
        w.field("threadName", names.thread(events.threadIdAt(i)));
        w.field("payload", events.payloadAt(i));
        w.field("threw", events.threwAt(i));
        w.field("hasStack", events.hasStackAt(i));
        w.field("sampleText", probes.sampleOf(events.payloadIdxAt(i)));
        w.field("split", events.splitAt(i));
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * Probe name and metadata table parsed from snapshot {@code META} entries.
     *
     * <p>Records in {@code PROBE_EVENTS} store only an integer probe ID; probe names live in
     * {@code probe.<id>.name} entries in {@code META} rather than a dedicated section.
     */
    static final class Probes {

        private final String[] names;
        private final String[] displayNames;
        private final int stackDepth;
        /** Whether each probe ID acts as a split probe. */
        private final boolean[] splitProbes;
        /** Template string-pool index -> concrete sample text resolved from the string pool. */
        private final Map<Integer, String> samples;
        /** Probe ID -> number of events dropped due to rate limiting. */
        private final Map<Integer, Long> throttled;
        /**
         * Additional probe statistics keyed by {@code <probeId>.<key>}.
         *
         * <p>Used by custom probes to report user-defined flags and payload resolution overhead
         * without requiring structural changes whenever a new diagnostic counter is added.
         */
        private final Map<String, String> stats;

        private Probes(String[] names, String[] displayNames, boolean[] splitProbes,
                       int stackDepth, Map<Integer, String> samples, Map<Integer, Long> throttled,
                       Map<String, String> stats) {
            this.throttled = throttled;
            this.stats = stats;
            this.names = names;
            this.displayNames = displayNames;
            this.splitProbes = splitProbes;
            this.stackDepth = stackDepth;
            this.samples = samples;
        }

        /** Returns true if this probe defines split contexts (such as incoming HTTP requests). */
        boolean isSplitProbe(int probeId) {
            return probeId >= 0 && probeId < splitProbes.length && splitProbes[probeId];
        }

        static Probes of(Session session) {
            return session.cached("probes.names", () -> {
                Map<String, String> meta = session.meta().entries();
                int max = -1;
                for (String key : meta.keySet()) {
                    int id = idOfKey(key, ".name");
                    if (id > max) {
                        max = id;
                    }
                }
                String[] names = new String[max + 1];
                String[] displayNames = new String[max + 1];
                boolean[] splitProbes = new boolean[max + 1];
                for (int i = 0; i <= max; i++) {
                    names[i] = meta.getOrDefault("probe." + i + ".name", "");
                    displayNames[i] = meta.getOrDefault("probe." + i + ".displayName", names[i]);
                    splitProbes[i] = "true".equals(meta.get("probe." + i + ".split"));
                }
                int depth = (int) session.meta().getLong("probe.stackDepth", 0);

                // Samples are stored in META as probe.sample.<templateIdx> = <sampleStringPoolIdx>
                // so sample text stays compressed inside the string pool section.
                Map<Integer, String> samples = new HashMap<>();
                StringPool strings = session.reader().strings();
                for (Map.Entry<String, String> entry : meta.entrySet()) {
                    int templateIdx = idOfKey(entry.getKey(), "");
                    if (templateIdx < 0 || !entry.getKey().startsWith("probe.sample.")) {
                        continue;
                    }
                    try {
                        samples.put(templateIdx, strings.get(Integer.parseInt(entry.getValue())));
                    } catch (NumberFormatException ignored) {
                        // Absent or malformed in older snapshots; optional sample text does not affect grouping.
                    }
                }
                Map<Integer, Long> throttled = new HashMap<>();
                for (int i = 0; i <= max; i++) {
                    long dropped = session.meta().getLong("probe." + i + ".throttled", 0);
                    if (dropped > 0) {
                        throttled.put(i, dropped);
                    }
                }
                // Extra stats: probe.<id>.<key> = <value> for keys not already handled above.
                Map<String, String> stats = new HashMap<>();
                for (Map.Entry<String, String> entry : meta.entrySet()) {
                    String key = entry.getKey();
                    if (!key.startsWith("probe.") || key.startsWith("probe.sample.")) {
                        continue;
                    }
                    String rest = key.substring("probe.".length());
                    int dot = rest.indexOf('.');
                    if (dot <= 0) {
                        continue;
                    }
                    String suffix = rest.substring(dot + 1);
                    if ("name".equals(suffix) || "displayName".equals(suffix)
                            || "split".equals(suffix) || "throttled".equals(suffix)) {
                        continue;
                    }
                    stats.put(rest, entry.getValue());
                }
                return new Probes(names, displayNames, splitProbes, depth, samples, throttled,
                        stats);
            });
        }

        /**
         * Extracts the numeric ID from keys like {@code probe.3.name} (3) or {@code probe.sample.462} (462),
         * returning -1 if the key does not match.
         */
        private static int idOfKey(String key, String suffix) {
            if (!key.startsWith("probe.") || !key.endsWith(suffix)) {
                return -1;
            }
            String middle = key.startsWith("probe.sample.")
                    ? key.substring("probe.sample.".length())
                    : key.substring("probe.".length(), key.length() - suffix.length());
            try {
                return Integer.parseInt(middle);
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        /** Number of events dropped due to rate limiting for this probe. */
        long throttledOf(int probeId) {
            return throttled.getOrDefault(probeId, 0L);
        }

        /** Returns true if this probe was defined by user configuration rather than built in. */
        boolean isCustom(int probeId) {
            return "true".equals(stats.get(probeId + ".custom"));
        }

        /** Reads a numeric diagnostic counter for this probe, defaulting to 0 when absent. */
        long statLong(int probeId, String key) {
            String value = stats.get(probeId + "." + key);
            if (value == null) {
                return 0;
            }
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        /** Concrete sample text for a normalized template index, or empty string if none was recorded. */
        String sampleOf(int templateIdx) {
            String sample = samples.get(templateIdx);
            return sample == null ? "" : sample;
        }

        int maxId() {
            return names.length - 1;
        }

        int stackDepth() {
            return stackDepth;
        }

        String nameOf(int probeId) {
            return probeId >= 0 && probeId < names.length ? names[probeId] : "";
        }

        /**
         * Resolves a probe ID by internal probe name, or -1 if not present.
         *
         * <p>Cross-snapshot filtering must match by name because numeric probe IDs are assigned
         * per snapshot and shift whenever built-in probes are added.
         */
        int idOfName(String name) {
            for (int i = 0; i < names.length; i++) {
                if (names[i].equals(name)) {
                    return i;
                }
            }
            return -1;
        }

        String displayNameOf(int probeId) {
            String name = probeId >= 0 && probeId < displayNames.length ? displayNames[probeId] : "";
            // Fall back to "Probe <id>" rather than an empty string when metadata is missing.
            return name.isEmpty() ? "Probe " + probeId : name;
        }

        /**
         * Human-readable name for a probe event type code.
         *
         * <p>Custom probes declare their event type labels in {@code META} via {@code <id>.event.<type>}.
         * Built-in probe event types are mapped below, falling back to {@code "Type <eventType>"}.
         */
        String eventTypeName(int probeId, int eventType) {
            // Custom probe event type labels are written into META by the agent per rule index.
            String declared = stats.get(probeId + ".event." + eventType);
            if (declared != null && !declared.isEmpty()) {
                return declared;
            }
            if ("jdbc".equals(nameOf(probeId))) {
                switch (eventType) {
                    case 0:
                        return "Query";
                    case 1:
                        return "Update";
                    case 2:
                        return "Batch";
                    case 3:
                        return "Connect";
                    default:
                        break;
                }
            }
            if ("http".equals(nameOf(probeId)) && eventType == 0) {
                return "Request";
            }
            if ("httpclient".equals(nameOf(probeId)) && eventType == 0) {
                return "Request";
            }
            if ("jpa".equals(nameOf(probeId))) {
                switch (eventType) {
                    case 0:
                        return "Query";
                    case 1:
                        return "Find by ID";
                    case 2:
                        return "Flush";
                    case 3:
                        return "Lazy Load";
                    default:
                        break;
                }
            }
            if ("redis".equals(nameOf(probeId))) {
                switch (eventType) {
                    case 0:
                        return "Command";
                    case 1:
                        return "Connect";
                    default:
                        break;
                }
            }
            if ("mongodb".equals(nameOf(probeId)) && eventType == 0) {
                return "Operation";
            }
            if ("kafka".equals(nameOf(probeId))) {
                switch (eventType) {
                    case 0:
                        return "Await Ack";
                    case 1:
                        return "Poll";
                    default:
                        break;
                }
            }
            if ("grpc".equals(nameOf(probeId))) {
                switch (eventType) {
                    case 0:
                        return "Unary Call";
                    // Streaming server events count individual messages rather than whole streams:
                    // a 10-message upload produces ten "Message Received" events plus one "Stream Complete".
                    case 2:
                        return "Message Received";
                    case 3:
                        return "Stream Complete";
                    default:
                        break;
                }
            }
            if ("grpcclient".equals(nameOf(probeId))) {
                switch (eventType) {
                    case 0:
                        return "Unary Call";
                    // Types 2..5 represent client streaming calls; each stream records one event from start to end.
                    case 2:
                        return "Server Stream";
                    case 3:
                        return "Client Stream";
                    case 4:
                        return "Bidi Stream";
                    case 5:
                        return "Server Stream (Blocking)";
                    default:
                        break;
                }
            }
            if ("jms".equals(nameOf(probeId))) {
                switch (eventType) {
                    case 0:
                        return "Send";
                    case 1:
                        return "Receive";
                    default:
                        break;
                }
            }
            if ("cassandra".equals(nameOf(probeId))) {
                switch (eventType) {
                    case 0:
                        return "Request";
                    case 1:
                        return "Prepare";
                    case 2:
                        // executeAsync round-trip latency paired across threads, kept distinct from synchronous execute.
                        return "Async Request";
                    default:
                        break;
                }
            }
            if ("webservices".equals(nameOf(probeId))) {
                switch (eventType) {
                    case 0:
                        return "Client Call";
                    case 1:
                        return "Server Dispatch";
                    case 2:
                        return "Async Client Call";
                    default:
                        break;
                }
            }
            if ("ai".equals(nameOf(probeId))) {
                switch (eventType) {
                    case 0:
                        return "Chat Completion";
                    case 1:
                        return "Embedding";
                    case 2:
                        return "Streaming Chat Completion";
                    default:
                        break;
                }
            }
            return "Type " + eventType;
        }
    }

    /** Cached thread-name and top-frame lookup helper for a session. */
    private static final class Names {

        private final ThreadTable threads;
        private final MethodTable methods;
        private final StackTree stacks;

        private Names(ThreadTable threads, MethodTable methods, StackTree stacks) {
            this.threads = threads;
            this.methods = methods;
            this.stacks = stacks;
        }

        static Names of(Session session) {
            return session.cached("probes.names.lookup", () -> new Names(session.reader().threads(),
                    session.reader().methods(), session.reader().stacks()));
        }

        String thread(int threadId) {
            return threadId >= 0 && threadId < threads.size() ? threads.name(threadId) : "";
        }

        String stackTop(int stackId) {
            if (stackId < 0 || stackId >= stacks.nodeCount()) {
                return "";
            }
            int method = stacks.topMethod(stackId);
            if (method < 0 || method >= methods.size()) {
                return "";
            }
            return methods.dottedClassName(method) + "." + methods.methodName(method);
        }
    }
}
