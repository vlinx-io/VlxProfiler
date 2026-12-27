package io.vlinx.profiler.server.api;

import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.ThreadTable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Monitor contention events, aggregated statistics across three dimensions, contention history graph, and deadlock cycles. */
public final class MonitorsApi {

    private static final int DEFAULT_LIMIT = 2000;
    private static final int STAT_LIMIT = 200;
    /** Maximum edges returned in a monitor history graph response to keep visual rendering legible. */
    private static final int GRAPH_EDGE_LIMIT = 300;

    private final SessionManager sessions;

    public MonitorsApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/monitors/events", this::events);
        router.get("/api/sessions/{id}/monitors/stats", this::stats);
        router.get("/api/sessions/{id}/monitors/graph", this::graph);
    }

    /**
     * Half-open time interval {@code [from, to)} in nanoseconds relative to recording start; defaults to the full session.
     *
     * <p><b>Events are bucketed by their start timestamp rather than by interval overlap.</b>
     * Start-time attribution is additive: partitioning a range into adjacent sub-intervals produces
     * counts and durations whose sum equals the whole range, whereas overlap attribution would double-count
     * events straddling a boundary. Using a right-open interval prevents boundary timestamps from falling
     * into two adjacent slices.
     */
    private record Window(long from, long to) {

        static Window of(HttpRequest request) {
            long from = Math.max(0, request.queryLong("from", 0));
            long to = request.queryLong("to", Long.MAX_VALUE);
            if (to < from) {
                throw new HttpException(400, "'to' must not be less than 'from': from=" + from + ", to=" + to);
            }
            return new Window(from, to);
        }

        boolean contains(long timeNanos) {
            return timeNanos >= from && timeNanos < to;
        }

        boolean isWholeRange() {
            return from == 0 && to == Long.MAX_VALUE;
        }
    }

    // ---------------- Event List ----------------

    private HttpResponse events(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        String kind = request.query("kind", "all");
        int thread = request.queryInt("thread", -1);
        String sort = request.query("sort", "time");
        int limit = clamp(request.queryInt("limit", DEFAULT_LIMIT), 1, 200_000);
        int offset = Math.max(0, request.queryInt("offset", 0));
        Window window = Window.of(request);

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            MonitorEvents events = MonitorEvents.of(session);
            Names names = Names.of(session);

            List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < events.count(); i++) {
                if (!window.contains(events.timeAt(i))) {
                    continue;
                }
                if ("blocked".equals(kind) && !events.isBlockedAt(i)) {
                    continue;
                }
                if ("waited".equals(kind) && events.isBlockedAt(i)) {
                    continue;
                }
                if (thread >= 0 && events.threadIdAt(i) != thread) {
                    continue;
                }
                ids.add(i);
            }
            if ("duration".equals(sort)) {
                ids.sort((a, b) -> Long.compare(events.durationAt(b), events.durationAt(a)));
            }

            w.beginObject();
            w.field("total", ids.size());
            writeRecorded(w, events);
            w.name("events").beginArray();
            for (int i = offset; i < ids.size() && i < offset + limit; i++) {
                writeEvent(w, events, names, ids.get(i));
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    private static void writeEvent(JsonWriter w, MonitorEvents events, Names names, int i) {
        w.beginObject();
        w.field("id", i);
        w.field("timeNanos", events.timeAt(i));
        w.field("durationNanos", events.durationAt(i));
        w.field("kind", events.isBlockedAt(i) ? "blocked" : "waited");
        w.field("threadId", events.threadIdAt(i));
        w.field("threadName", names.thread(events.threadIdAt(i)));
        w.field("ownerThreadId", events.ownerThreadIdAt(i));
        w.field("ownerThreadName", names.thread(events.ownerThreadIdAt(i)));
        w.field("monitorClass", names.clazz(events.monitorClassIdAt(i)));
        w.field("monitorIdentity", events.monitorIdentityAt(i));
        w.field("stackTop", names.stackTop(events.stackIdAt(i)));
        w.endObject();
    }

    // ---------------- Statistics & Deadlocks ----------------

    private HttpResponse stats(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        int limit = clamp(request.queryInt("limit", STAT_LIMIT), 1, 10_000);
        Window window = Window.of(request);

        JsonWriter w = new JsonWriter(1 << 15);
        synchronized (session.lock()) {
            MonitorEvents events = MonitorEvents.of(session);
            Names names = Names.of(session);
            ThreadTable threads = session.reader().threads();

            int total = 0;
            int blocked = 0;
            int waited = 0;
            long totalNanos = 0;
            for (int i = 0; i < events.count(); i++) {
                if (!window.contains(events.timeAt(i))) {
                    continue;
                }
                total++;
                if (events.isBlockedAt(i)) {
                    blocked++;
                } else {
                    waited++;
                }
                totalNanos += events.durationAt(i);
            }

            w.beginObject();
            w.field("fromNanos", window.from());
            w.field("wholeRange", window.isWholeRange());
            w.field("totalEvents", total);
            w.field("blockedEvents", blocked);
            w.field("waitedEvents", waited);
            w.field("totalDurationNanos", totalNanos);
            writeRecorded(w, events);

            writeGroup(w, "byMonitor", group(events, window, i -> names.monitor(
                    events.monitorClassIdAt(i), events.monitorIdentityAt(i))), limit);
            writeGroup(w, "byClass", group(events, window,
                    i -> names.clazz(events.monitorClassIdAt(i))), limit);
            writeGroup(w, "byThread", group(events, window,
                    i -> names.thread(events.threadIdAt(i))), limit);

            // Deadlocks are always evaluated across the full session rather than filtered by the time window.
            // A deadlock represents threads still blocked at the end of capture; filtering out cycle edges
            // whose wait started before the selected window would make an active deadlock disappear.
            writeDeadlocks(w, session, events, names, threads);
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    // ---------------- Monitor Contention Graph ----------------

    /**
     * Builds a bipartite contention history graph between threads and monitors over the selected window.
     *
     * <h2>Edge Kinds</h2>
     *
     * <ul>
     *   <li><b>blocked</b>: thread -&gt; monitor. The thread attempted to enter a synchronized monitor held by another thread.</li>
     *   <li><b>waited</b>: thread -&gt; monitor. The thread called {@code Object.wait()}, releasing the monitor while awaiting notification.</li>
     *   <li><b>held</b>: monitor -&gt; thread. The thread owned the monitor while at least one other thread was blocked on it.</li>
     * </ul>
     *
     * <h2>How Held Edges Are Derived</h2>
     *
     * <p>Snapshots do not log every uncontended monitor enter/exit pair, which would impose prohibitive overhead.
     * Instead, {@code held} edges are inferred from the {@code ownerThreadId} field of {@code blocked} events:
     * whenever thread A is blocked on monitor M owned by thread B, a {@code held} edge is recorded for B on M.
     *
     * <p>Consequently, <b>uncontended monitors never appear in this graph</b>. If a single thread acquires a lock
     * repeatedly without blocking any other thread, no contention event is emitted. Uncontended lock ownership
     * at a point in time belongs in Thread Dumps rather than the contention history graph.
     *
     * <p>Edge weights measure contention duration: {@code blocked} weight is the total time the thread spent
     * waiting to enter the monitor, and {@code held} weight is the total blocking time inflicted on other threads
     * while this thread held the monitor - directly highlighting critical-section bottlenecks.
     */
    private HttpResponse graph(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        Window window = Window.of(request);
        int limit = clamp(request.queryInt("limit", GRAPH_EDGE_LIMIT), 1, 20_000);

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            MonitorEvents events = MonitorEvents.of(session);
            Names names = Names.of(session);

            Map<String, Edge> edges = new LinkedHashMap<>();
            Map<Integer, ThreadNode> threadNodes = new LinkedHashMap<>();
            Map<String, MonitorNode> monitorNodes = new LinkedHashMap<>();
            int inWindow = 0;
            long firstNanos = Long.MAX_VALUE;
            long lastNanos = 0;

            for (int i = 0; i < events.count(); i++) {
                long time = events.timeAt(i);
                if (!window.contains(time)) {
                    continue;
                }
                inWindow++;
                firstNanos = Math.min(firstNanos, time);
                lastNanos = Math.max(lastNanos, time + events.durationAt(i));

                final int idx = i;
                String monitorKey = monitorKeyOf(events, idx);
                String monitorLabel = names.monitor(events.monitorClassIdAt(idx),
                        events.monitorIdentityAt(idx));
                long duration = events.durationAt(idx);
                boolean blocked = events.isBlockedAt(idx);

                MonitorNode monitor = monitorNodes.computeIfAbsent(monitorKey, k -> {
                    MonitorNode n = new MonitorNode();
                    n.key = k;
                    n.label = monitorLabel;
                    n.className = names.clazz(events.monitorClassIdAt(idx));
                    n.identity = events.monitorIdentityAt(idx);
                    return n;
                });
                monitor.count++;
                monitor.totalNanos += duration;

                int threadId = events.threadIdAt(i);
                ThreadNode thread = threadNodes.computeIfAbsent(threadId, k -> {
                    ThreadNode n = new ThreadNode();
                    n.id = k;
                    n.name = names.thread(k);
                    return n;
                });
                if (blocked) {
                    thread.blockedCount++;
                    thread.blockedNanos += duration;
                } else {
                    thread.waitedCount++;
                    thread.waitedNanos += duration;
                }

                addEdge(edges, blocked ? "blocked" : "waited", threadId, monitor, duration);

                int owner = events.ownerThreadIdAt(i);
                if (blocked && owner >= 0) {
                    ThreadNode ownerNode = threadNodes.computeIfAbsent(owner, k -> {
                        ThreadNode n = new ThreadNode();
                        n.id = k;
                        n.name = names.thread(k);
                        return n;
                    });
                    ownerNode.heldCount++;
                    ownerNode.causedNanos += duration;
                    addEdge(edges, "held", owner, monitor, duration);
                }
            }

            List<Edge> ordered = new ArrayList<>(edges.values());
            // Sort by total duration descending, breaking ties by event count (essential when durations are not recorded).
            ordered.sort((a, b) -> {
                int byTotal = Long.compare(b.totalNanos, a.totalNanos);
                if (byTotal != 0) {
                    return byTotal;
                }
                int byCount = Integer.compare(b.count, a.count);
                return byCount != 0 ? byCount : a.key().compareTo(b.key());
            });

            long blockedEdges = ordered.stream().filter(e -> e.kind.equals("blocked")).count();
            long waitedEdges = ordered.stream().filter(e -> e.kind.equals("waited")).count();
            long heldEdges = ordered.stream().filter(e -> e.kind.equals("held")).count();

            w.beginObject();
            w.field("fromNanos", window.from());
            w.field("toNanos", window.isWholeRange()
                    ? SessionFacts.of(session).durationNanos() : window.to());
            w.field("wholeRange", window.isWholeRange());
            w.field("eventCount", inWindow);
            w.field("firstEventNanos", inWindow == 0 ? 0 : firstNanos);
            w.field("lastEventEndNanos", lastNanos);
            writeRecorded(w, events);
            w.name("edgeCounts").beginObject()
                    .field("blocked", blockedEdges)
                    .field("waited", waitedEdges)
                    .field("held", heldEdges)
                    .endObject();
            w.field("totalEdges", ordered.size());
            w.field("truncated", ordered.size() > limit);

            // Emit only nodes referenced by the retained top edges so truncated graphs do not render thousands of isolated nodes.
            Set<Integer> keptThreads = new HashSet<>();
            Set<String> keptMonitors = new HashSet<>();
            for (int i = 0; i < ordered.size() && i < limit; i++) {
                keptThreads.add(ordered.get(i).threadId);
                keptMonitors.add(ordered.get(i).monitorKey);
            }

            w.name("threads").beginArray();
            for (ThreadNode n : threadNodes.values()) {
                if (!keptThreads.contains(n.id)) {
                    continue;
                }
                w.beginObject();
                w.field("threadId", n.id);
                w.field("name", n.name);
                w.field("blockedCount", n.blockedCount);
                w.field("blockedNanos", n.blockedNanos);
                w.field("waitedCount", n.waitedCount);
                w.field("waitedNanos", n.waitedNanos);
                w.field("heldCount", n.heldCount);
                w.field("causedNanos", n.causedNanos);
                w.endObject();
            }
            w.endArray();

            w.name("monitors").beginArray();
            for (MonitorNode n : monitorNodes.values()) {
                if (!keptMonitors.contains(n.key)) {
                    continue;
                }
                w.beginObject();
                w.field("key", n.key);
                w.field("label", n.label);
                w.field("monitorClass", n.className);
                w.field("monitorIdentity", n.identity);
                w.field("count", n.count);
                w.field("totalDurationNanos", n.totalNanos);
                w.endObject();
            }
            w.endArray();

            w.name("edges").beginArray();
            for (int i = 0; i < ordered.size() && i < limit; i++) {
                Edge e = ordered.get(i);
                w.beginObject();
                w.field("kind", e.kind);
                w.field("threadId", e.threadId);
                w.field("threadName", names.thread(e.threadId));
                w.field("monitor", e.monitorKey);
                w.field("monitorLabel", e.monitorLabel);
                w.field("count", e.count);
                w.field("totalDurationNanos", e.totalNanos);
                w.field("maxDurationNanos", e.maxNanos);
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    private static void addEdge(Map<String, Edge> edges, String kind, int threadId,
                                MonitorNode monitor, long duration) {
        Edge edge = edges.computeIfAbsent(kind + "|" + threadId + "|" + monitor.key, k -> {
            Edge e = new Edge();
            e.kind = kind;
            e.threadId = threadId;
            e.monitorKey = monitor.key;
            e.monitorLabel = monitor.label;
            return e;
        });
        edge.count++;
        edge.totalNanos += duration;
        edge.maxNanos = Math.max(edge.maxNanos, duration);
    }

    /**
     * Graph node key for a monitor.
     *
     * <p>Uses {@code classId#identity} when monitor identities are recorded so distinct locks of the
     * same class appear as separate nodes, falling back to {@code class:classId} otherwise (reported via
     * {@code recorded.monitorIdentity} so the UI can note that same-class locks are merged).
     */
    private static String monitorKeyOf(MonitorEvents events, int i) {
        long identity = events.monitorIdentityAt(i);
        return identity != 0
                ? events.monitorClassIdAt(i) + "#" + identity
                : "class:" + events.monitorClassIdAt(i);
    }

    private static final class Edge {
        String kind;
        int threadId;
        String monitorKey;
        String monitorLabel;
        int count;
        long totalNanos;
        long maxNanos;

        String key() {
            return kind + "|" + threadId + "|" + monitorKey;
        }
    }

    private static final class ThreadNode {
        int id;
        String name;
        int blockedCount;
        long blockedNanos;
        int waitedCount;
        long waitedNanos;
        int heldCount;
        long causedNanos;
    }

    private static final class MonitorNode {
        String key;
        String label;
        String className;
        long identity;
        int count;
        long totalNanos;
    }

    /** Aggregated contention metrics: event counts, total duration, and single-event maximum duration. */
    private static final class Stat {
        String key;
        int count;
        int blockedCount;
        int waitedCount;
        long total;
        long max;
    }

    private interface KeyOf {
        String apply(int eventIndex);
    }

    private static List<Stat> group(MonitorEvents events, Window window, KeyOf keyOf) {
        Map<String, Stat> map = new HashMap<>();
        for (int i = 0; i < events.count(); i++) {
            if (!window.contains(events.timeAt(i))) {
                continue;
            }
            Stat stat = map.computeIfAbsent(keyOf.apply(i), k -> {
                Stat s = new Stat();
                s.key = k;
                return s;
            });
            stat.count++;
            if (events.isBlockedAt(i)) {
                stat.blockedCount++;
            } else {
                stat.waitedCount++;
            }
            long duration = events.durationAt(i);
            stat.total += duration;
            stat.max = Math.max(stat.max, duration);
        }
        List<Stat> list = new ArrayList<>(map.values());
        // Sort by total duration descending, breaking ties by event count when durations are zero or equal.
        list.sort((a, b) -> {
            int byTotal = Long.compare(b.total, a.total);
            if (byTotal != 0) {
                return byTotal;
            }
            int byCount = Integer.compare(b.count, a.count);
            return byCount != 0 ? byCount : a.key.compareTo(b.key);
        });
        return list;
    }

    private static void writeGroup(JsonWriter w, String name, List<Stat> stats, int limit) {
        w.name(name).beginArray();
        for (int i = 0; i < stats.size() && i < limit; i++) {
            Stat s = stats.get(i);
            w.beginObject();
            w.field("key", s.key);
            w.field("count", s.count);
            w.field("blockedCount", s.blockedCount);
            w.field("waitedCount", s.waitedCount);
            w.field("totalDurationNanos", s.total);
            w.field("maxDurationNanos", s.max);
            w.endObject();
        }
        w.endArray();
    }

    private static void writeDeadlocks(JsonWriter w, Session session, MonitorEvents events,
                                       Names names, ThreadTable threads) {
        List<DeadlockFinder.Cycle> cycles = session.cached("monitors.deadlocks",
                () -> DeadlockFinder.find(events, threads.size()));
        // Distinguish "cannot detect (missing owner data)" from "checked and found zero deadlocks".
        w.field("deadlockDetectable", events.hasOwner());
        w.name("deadlocks").beginArray();
        for (int i = 0; i < cycles.size(); i++) {
            DeadlockFinder.Cycle cycle = cycles.get(i);
            w.beginObject();
            w.field("id", i);
            w.field("detectedAtNanos", cycle.detectedAtNanos());
            w.name("links").beginArray();
            for (DeadlockFinder.Link link : cycle.links()) {
                w.beginObject();
                w.field("threadId", link.threadId());
                w.field("threadName", names.thread(link.threadId()));
                w.field("waitsForThreadId", link.waitsForThreadId());
                w.field("waitsForThreadName", names.thread(link.waitsForThreadId()));
                w.field("monitor", names.monitor(link.monitorClassId(), link.monitorIdentity()));
                w.field("monitorClass", names.clazz(link.monitorClassId()));
                w.field("monitorIdentity", link.monitorIdentity());
                w.field("sinceNanos", link.sinceNanos());
                w.field("durationNanos", link.durationNanos());
                w.field("stackTop", names.stackTop(link.stackId()));
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        w.endArray();
    }

    private static void writeRecorded(JsonWriter w, MonitorEvents events) {
        // Reports which optional fields were captured so the UI can hide unrecorded columns rather than
        // rendering misleading zeros. monitorIdentity indicates per-instance lock identity, not heap object lookup.
        w.name("recorded").beginObject()
                .field("owner", events.hasOwner())
                .field("monitorIdentity", events.hasMonitorIdentity())
                .field("duration", events.hasDuration())
                .endObject();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * Formats an internal JVM class name or array descriptor into human-readable Java syntax.
     *
     * <p>Replaces slashes with dots for ordinary classes and decodes array descriptors such as
     * {@code [I} ({@code int[]}) and {@code [Ljava/lang/String;} ({@code java.lang.String[]}),
     * which frequently appear as monitor types when code synchronizes on array instances.
     */
    static String readableClassName(String jvmName) {
        if (jvmName == null || jvmName.isEmpty()) {
            return "";
        }
        int dimensions = 0;
        while (dimensions < jvmName.length() && jvmName.charAt(dimensions) == '[') {
            dimensions++;
        }
        if (dimensions == 0) {
            return jvmName.replace('/', '.');
        }
        String element = jvmName.substring(dimensions);
        String base = switch (element.isEmpty() ? ' ' : element.charAt(0)) {
            case 'Z' -> "boolean";
            case 'B' -> "byte";
            case 'C' -> "char";
            case 'S' -> "short";
            case 'I' -> "int";
            case 'J' -> "long";
            case 'F' -> "float";
            case 'D' -> "double";
            case 'L' -> element.substring(1, element.endsWith(";") ? element.length() - 1 : element.length())
                    .replace('/', '.');
            default -> element.replace('/', '.');
        };
        return base + "[]".repeat(dimensions);
    }

    /** Session-cached name resolver for threads, classes, monitors, and top stack frames. */
    private static final class Names {

        private final ThreadTable threads;
        private final ClassTable classes;
        private final MethodTable methods;
        private final StackTree stacks;

        private Names(ThreadTable threads, ClassTable classes, MethodTable methods, StackTree stacks) {
            this.threads = threads;
            this.classes = classes;
            this.methods = methods;
            this.stacks = stacks;
        }

        static Names of(Session session) {
            return session.cached("monitors.names", () -> new Names(
                    session.reader().threads(), session.reader().classes(),
                    session.reader().methods(), session.reader().stacks()));
        }

        String thread(int threadId) {
            return threadId >= 0 && threadId < threads.size() ? threads.name(threadId) : "";
        }

        String clazz(int classId) {
            return classId >= 0 && classId < classes.size() ? readableClassName(classes.name(classId)) : "";
        }

        /**
         * Formats a monitor display label as {@code ClassName#identity}.
         *
         * <p>The trailing number is a runtime identity hash used to correlate events on the same lock,
         * not a heap object ID. When monitor identity was not recorded, all locks of the same class
         * collapse into a single row and the label indicates that instance identity is unavailable.
         */
        String monitor(int classId, long identity) {
            String name = clazz(classId);
            if (name.isEmpty()) {
                name = "UnknownClass";
            }
            return identity != 0 ? name + "#" + identity : name + " (identity not recorded)";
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
