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
import io.vlinx.profiler.snapshot.ThreadDumps;
import io.vlinx.profiler.snapshot.ThreadTable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Thread Dumps API: inspects where every platform thread was parked or executing at a specific
 * point in time and diffs two thread dumps.
 *
 * <h2>How Thread Dumps Differ from the Thread Timeline</h2>
 *
 * <p>The thread timeline follows each thread longitudinally over time ("was this thread busy or
 * waiting?"), whereas a thread dump slices across all threads at a single instant ("where are all
 * 60 threads stuck right now?"). When an application deadlocks or stalls completely, CPU sampling
 * records little or nothing because no thread is running -- a thread dump is what exposes the stall.
 *
 * <h2>Grouping by Full Stack Trace</h2>
 *
 * <p>Reading dozens of threads one by one is tedious because most threads in a live service sit at
 * identical wait sites (worker pool waiting for tasks, connection pool waiting for connections).
 * Grouping identical full stack traces collapses dozens of threads into a handful of distinct
 * activities. Grouping uses the entire stack path rather than only the top frame so threads parked
 * in {@code Unsafe.park} for different reasons stay separated.
 *
 * <h2>Platform Thread Scope</h2>
 *
 * <p>Thread dumps contain platform threads only. JVMTI {@code GetAllStackTraces} does not include
 * unmounted virtual threads, so each dump records {@code liveVirtualThreads} to report how many
 * live virtual threads were omitted at capture time.
 */
public final class ThreadDumpsApi {

    /** Maximum stack frames returned per group to keep JSON responses bounded. */
    private static final int FRAME_LIMIT = 60;
    /** Maximum member threads listed per group; larger groups set {@code threadsTruncated}. */
    private static final int THREADS_PER_GROUP_LIMIT = 200;

    private final SessionManager sessions;

    public ThreadDumpsApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/threads/dumps", this::list);
        // Register /diff before /{index} because routes match linearly in registration order.
        router.get("/api/sessions/{id}/threads/dumps/diff", this::diff);
        router.get("/api/sessions/{id}/threads/dumps/{index}", this::one);
    }

    // ---------------- Thread Dump List ----------------

    private HttpResponse list(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));

        JsonWriter w = new JsonWriter(1 << 13);
        synchronized (session.lock()) {
            ThreadDumps dumps = session.reader().threadDumps();
            w.beginObject();
            w.field("count", dumps.count());
            w.name("dumps").beginArray();
            for (int i = 0; i < dumps.count(); i++) {
                ThreadDumps.Dump dump = dumps.get(i);
                w.beginObject();
                w.field("index", i);
                w.field("timeNanos", dump.timeNanos());
                w.field("label", dumps.label(i));
                w.field("threadCount", dump.entries().size());
                w.field("groupCount", groupCount(dump));
                w.field("hasLocks", dump.hasLocks());
                w.field("liveVirtualThreads", dump.liveVirtualThreads());
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    // ---------------- Single Thread Dump ----------------

    private HttpResponse one(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        int index = request.pathParamInt("index");

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            ThreadDumps dumps = session.reader().threadDumps();
            requireIndex(dumps, index);
            ThreadDumps.Dump dump = dumps.get(index);
            Names names = Names.of(session);

            List<Group> groups = groupsOf(dump);
            w.beginObject();
            w.field("index", index);
            w.field("timeNanos", dump.timeNanos());
            w.field("label", dumps.label(index));
            w.field("threadCount", dump.entries().size());
            w.field("groupCount", groups.size());
            w.field("hasLocks", dump.hasLocks());
            w.field("liveVirtualThreads", dump.liveVirtualThreads());
            w.name("groups").beginArray();
            for (Group group : groups) {
                writeGroup(w, names, group);
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    private static void writeGroup(JsonWriter w, Names names, Group group) {
        w.beginObject();
        w.field("stackId", group.stackId);
        w.field("count", group.entries.size());
        w.field("stackTop", names.stackTop(group.stackId));
        w.name("frames").beginArray();
        for (String frame : names.frames(group.stackId, FRAME_LIMIT)) {
            w.value(frame);
        }
        w.endArray();
        // Threads sharing the same stack can still differ in thread state (e.g. RUNNABLE vs. WAITING),
        // so state is reported per thread entry rather than hoisted to the group level.
        w.name("threads").beginArray();
        int shown = Math.min(group.entries.size(), THREADS_PER_GROUP_LIMIT);
        for (int i = 0; i < shown; i++) {
            writeEntry(w, names, group.entries.get(i));
        }
        w.endArray();
        w.field("threadsTruncated", group.entries.size() > shown);
        w.endObject();
    }

    private static void writeEntry(JsonWriter w, Names names, ThreadDumps.Entry e) {
        w.beginObject();
        w.field("threadId", e.threadId());
        w.field("name", names.thread(e.threadId()));
        w.field("state", e.state());
        w.field("daemon", e.isDaemon());
        w.field("virtual", e.isVirtual());
        if (e.waitObjectId() != 0) {
            w.field("waitMonitor", names.monitor(e.waitClassId(), e.waitObjectId()));
            w.field("waitMonitorIdentity", e.waitObjectId());
            w.field("waitOwnerThreadId", e.waitOwnerThreadId());
            w.field("waitOwnerThreadName", names.thread(e.waitOwnerThreadId()));
        }
        if (!e.held().isEmpty()) {
            w.name("held").beginArray();
            for (ThreadDumps.HeldLock lock : e.held()) {
                w.beginObject();
                w.field("monitor", names.monitor(lock.classId(), lock.objectId()));
                w.field("monitorIdentity", lock.objectId());
                w.endObject();
            }
            w.endArray();
        }
        w.endObject();
    }

    // ---------------- Thread Dump Diff ----------------

    /**
     * Compares two thread dumps ({@code a} and {@code b}).
     *
     * <p>Categorizes threads into removed (present only in {@code a}), added (present only in
     * {@code b}), changed (present in both with a different stack or state), and unchanged.
     * Matching uses numeric {@code threadId} rather than thread names because pooled threads
     * frequently share duplicate names.
     */
    private HttpResponse diff(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        int a = request.queryInt("a", 0);
        int b = request.queryInt("b", 1);

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            ThreadDumps dumps = session.reader().threadDumps();
            requireIndex(dumps, a);
            requireIndex(dumps, b);
            Names names = Names.of(session);
            ThreadDumps.Dump before = dumps.get(a);
            ThreadDumps.Dump after = dumps.get(b);

            Map<Integer, ThreadDumps.Entry> beforeById = byThreadId(before);
            Map<Integer, ThreadDumps.Entry> afterById = byThreadId(after);

            List<ThreadDumps.Entry> removed = new ArrayList<>();
            List<ThreadDumps.Entry> added = new ArrayList<>();
            List<int[]> changed = new ArrayList<>();   // {threadId}
            int same = 0;
            for (Map.Entry<Integer, ThreadDumps.Entry> e : beforeById.entrySet()) {
                ThreadDumps.Entry other = afterById.get(e.getKey());
                if (other == null) {
                    removed.add(e.getValue());
                } else if (other.stackId() != e.getValue().stackId()
                        || other.state() != e.getValue().state()) {
                    changed.add(new int[]{e.getKey()});
                } else {
                    same++;
                }
            }
            for (Map.Entry<Integer, ThreadDumps.Entry> e : afterById.entrySet()) {
                if (!beforeById.containsKey(e.getKey())) {
                    added.add(e.getValue());
                }
            }
            removed.sort(Comparator.comparingInt(ThreadDumps.Entry::threadId));
            added.sort(Comparator.comparingInt(ThreadDumps.Entry::threadId));
            changed.sort(Comparator.comparingInt(x -> x[0]));

            w.beginObject();
            writeSide(w, "a", dumps, a);
            writeSide(w, "b", dumps, b);
            w.name("counts").beginObject()
                    .field("added", added.size())
                    .field("removed", removed.size())
                    .field("changed", changed.size())
                    .field("same", same)
                    .endObject();
            w.name("added").beginArray();
            for (ThreadDumps.Entry e : added) {
                writeEntry(w, names, e);
            }
            w.endArray();
            w.name("removed").beginArray();
            for (ThreadDumps.Entry e : removed) {
                writeEntry(w, names, e);
            }
            w.endArray();
            w.name("changed").beginArray();
            for (int[] pair : changed) {
                ThreadDumps.Entry from = beforeById.get(pair[0]);
                ThreadDumps.Entry to = afterById.get(pair[0]);
                w.beginObject();
                w.field("threadId", pair[0]);
                w.field("name", names.thread(pair[0]));
                w.field("fromState", from.state());
                w.field("toState", to.state());
                w.field("fromStackTop", names.stackTop(from.stackId()));
                w.field("toStackTop", names.stackTop(to.stackId()));
                w.field("fromStackId", from.stackId());
                w.field("toStackId", to.stackId());
                w.endObject();
            }
            w.endArray();
            // Expose live virtual thread counts at both instants so users see what the platform-only diff omits.
            w.name("virtualThreads").beginObject()
                    .field("liveAtA", before.liveVirtualThreads())
                    .field("liveAtB", after.liveVirtualThreads())
                    .endObject();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    private static void writeSide(JsonWriter w, String key, ThreadDumps dumps, int index) {
        ThreadDumps.Dump dump = dumps.get(index);
        w.name(key).beginObject()
                .field("index", index)
                .field("timeNanos", dump.timeNanos())
                .field("label", dumps.label(index))
                .field("threadCount", dump.entries().size())
                .endObject();
    }

    // ---------------- Grouping ----------------

    private static final class Group {
        final int stackId;
        final List<ThreadDumps.Entry> entries = new ArrayList<>();

        Group(int stackId) {
            this.stackId = stackId;
        }
    }

    /**
     * Groups dump entries by full stack trace.
     *
     * <p>Identical call stacks already share the same interned {@code stackId} in the stack tree,
     * so integer equality suffices without frame-by-frame comparison. Threads without Java frames
     * (pure native threads) carry {@code stackId = -1} and form their own group.
     */
    private static List<Group> groupsOf(ThreadDumps.Dump dump) {
        Map<Integer, Group> map = new LinkedHashMap<>();
        for (ThreadDumps.Entry e : dump.entries()) {
            map.computeIfAbsent(e.stackId(), Group::new).entries.add(e);
        }
        List<Group> groups = new ArrayList<>(map.values());
        // Largest groups first so dominant wait sites surface at the top.
        groups.sort(Comparator.<Group>comparingInt(g -> g.entries.size()).reversed()
                .thenComparingInt(g -> g.stackId));
        return groups;
    }

    private static int groupCount(ThreadDumps.Dump dump) {
        Set<Integer> stacks = new HashSet<>();
        for (ThreadDumps.Entry e : dump.entries()) {
            stacks.add(e.stackId());
        }
        return stacks.size();
    }

    private static Map<Integer, ThreadDumps.Entry> byThreadId(ThreadDumps.Dump dump) {
        Map<Integer, ThreadDumps.Entry> map = new LinkedHashMap<>();
        for (ThreadDumps.Entry e : dump.entries()) {
            // Unregistered threads carry threadId = -1 and cannot be matched across dumps.
            if (e.threadId() >= 0) {
                map.put(e.threadId(), e);
            }
        }
        return map;
    }

    private static void requireIndex(ThreadDumps dumps, int index) {
        if (index < 0 || index >= dumps.count()) {
            throw new HttpException(404, "Thread dump #" + index + " not found in snapshot (total: "
                    + dumps.count() + ")");
        }
    }

    /** Per-session cached lookup for thread names, monitor labels, and stack frames. */
    private static final class Names {

        private final ThreadTable threads;
        private final ClassTable classes;
        private final MethodTable methods;
        private final StackTree stacks;
        private final Map<Integer, List<String>> frameCache = new HashMap<>();

        private Names(ThreadTable threads, ClassTable classes, MethodTable methods,
                      StackTree stacks) {
            this.threads = threads;
            this.classes = classes;
            this.methods = methods;
            this.stacks = stacks;
        }

        static Names of(Session session) {
            return session.cached("threadDumps.names", () -> new Names(
                    session.reader().threads(), session.reader().classes(),
                    session.reader().methods(), session.reader().stacks()));
        }

        String thread(int threadId) {
            if (threadId < 0 || threadId >= threads.size()) {
                // -1 means unregistered thread; return empty string rather than formatting "#-1".
                return "";
            }
            return threads.name(threadId);
        }

        String monitor(int classId, long identity) {
            String name = classId >= 0 && classId < classes.size()
                    ? MonitorsApi.readableClassName(classes.name(classId)) : "";
            if (name.isEmpty()) {
                name = "UnknownClass";
            }
            return identity != 0 ? name + "#" + identity : name;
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

        /** Walks frames from top of stack to bottom, caching formatted frame lists by {@code stackId}. */
        List<String> frames(int stackId, int limit) {
            if (stackId < 0 || stackId >= stacks.nodeCount()) {
                return List.of();
            }
            List<String> cached = frameCache.get(stackId);
            if (cached != null) {
                return cached;
            }
            List<String> out = new ArrayList<>();
            int[] path = stacks.walkStack(stackId);
            for (int i = 0; i < path.length && out.size() < limit; i++) {
                int method = path[i];
                if (method >= 0 && method < methods.size()) {
                    out.add(methods.dottedClassName(method) + "." + methods.methodName(method));
                }
            }
            List<String> result = List.copyOf(out);
            frameCache.put(stackId, result);
            return result;
        }
    }
}
