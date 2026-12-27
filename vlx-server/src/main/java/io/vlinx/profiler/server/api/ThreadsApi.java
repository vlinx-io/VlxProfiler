package io.vlinx.profiler.server.api;

import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.ThreadTable;
import io.vlinx.profiler.snapshot.VirtualThreadLedger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** Thread list, virtual thread mount ledger, and thread state timeline endpoints. */
public final class ThreadsApi {

    /** Default page size to avoid serializing tens of megabytes when virtual threads number in the hundreds of thousands. */
    private static final int DEFAULT_LIMIT = 2000;
    private static final int TIMELINE_DEFAULT_LIMIT = 300;

    private final SessionManager sessions;

    public ThreadsApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/threads", this::list);
        router.get("/api/sessions/{id}/threads/timeline", this::timeline);
        router.get("/api/sessions/{id}/threads/virtual", this::virtualThreads);
    }

    // ---------------- Thread List ----------------

    private HttpResponse list(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        String kind = request.query("kind", "all");
        String keyword = request.query("q", "").trim();
        String sort = request.query("sort", "cpu");
        boolean ascending = "asc".equals(request.query("order", "desc"));
        int limit = clamp(request.queryInt("limit", DEFAULT_LIMIT), 1, 200_000);
        int offset = Math.max(0, request.queryInt("offset", 0));

        JsonWriter w = new JsonWriter(1 << 15);
        synchronized (session.lock()) {
            ThreadFacts facts = ThreadFacts.of(session);
            ThreadTable table = facts.table();
            List<Integer> ids = select(facts, kind, keyword);
            ids.sort(comparator(facts, sort, ascending));

            w.beginObject();
            w.field("total", ids.size());
            w.field("threadCount", table.size());
            w.field("durationNanos", SessionFacts.of(session).durationNanos());
            writeVirtualOverflow(w, session, table);
            w.name("threads").beginArray();
            for (int i = offset; i < ids.size() && i < offset + limit; i++) {
                writeThread(w, facts, ids.get(i));
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    private static List<Integer> select(ThreadFacts facts, String kind, String keyword) {
        ThreadTable table = facts.table();
        List<Integer> ids = new ArrayList<>(table.size());
        for (int i = 0; i < table.size(); i++) {
            boolean virtual = table.isVirtual(i);
            if ("platform".equals(kind) && virtual) {
                continue;
            }
            if ("virtual".equals(kind) && !virtual) {
                continue;
            }
            if (!keyword.isEmpty() && !table.name(i).contains(keyword)) {
                continue;
            }
            ids.add(i);
        }
        return ids;
    }

    private static Comparator<Integer> comparator(ThreadFacts facts, String sort, boolean ascending) {
        ThreadTable table = facts.table();
        Comparator<Integer> byKey = switch (sort) {
            case "name" -> Comparator.comparing(table::name);
            case "start" -> Comparator.comparingLong(table::startTimeNanos);
            case "alloc" -> Comparator.comparingLong(facts::allocBytes);
            case "blocked" -> Comparator.<Integer>comparingLong(facts::blockedNanos)
                    .thenComparingInt(facts::blockedCount);
            default -> Comparator.<Integer>comparingLong(facts::cpuNanos)
                    .thenComparingInt(facts::cpuSamples);
        };
        // Break ties deterministically by threadId so paginated views remain stable.
        return (ascending ? byKey : byKey.reversed()).thenComparingInt(id -> id);
    }

    private static void writeThread(JsonWriter w, ThreadFacts facts, int id) {
        ThreadTable table = facts.table();
        w.beginObject();
        w.field("threadId", id);
        w.field("name", table.name(id));
        w.field("group", table.group(id));
        w.field("daemon", table.isDaemon(id));
        w.field("virtual", table.isVirtual(id));
        // Synthetic overflow bucket rather than an individual thread; see docs/snapshot-format.md 3.5.
        w.field("virtualBucket", table.isVirtualBucket(id));
        w.field("preExisting", table.isPreExisting(id));
        w.field("osThreadId", table.osThreadId(id));
        w.field("startTimeNanos", table.startTimeNanos(id));
        w.field("state", facts.state(id));
        w.field("cpuTimeNanos", facts.cpuNanos(id));
        w.field("cpuSamples", facts.cpuSamples(id));
        w.field("allocBytes", facts.allocBytes(id));
        w.field("blockedCount", facts.blockedCount(id));
        w.field("blockedNanos", facts.blockedNanos(id));
        w.field("waitedCount", facts.waitedCount(id));
        w.field("lastSeenNanos", facts.lastSeenNanos(id));
        w.endObject();
    }

    // ---------------- Virtual Thread Mount Ledger ----------------

    /**
     * Per-virtual-thread mounted duration, unmounted duration, and mount count.
     *
     * <p>Populated only when {@code vthreadmount=true} was enabled during recording. Otherwise
     * {@code tracked} is {@code false} and the mount counters are {@code -1} so the UI distinguishes
     * "not tracked" from zero.
     *
     * <p>Excludes the synthetic virtual-thread overflow bucket, whose aggregated samples cannot be
     * attributed back to individual virtual threads; overflow count is reported via {@code virtualOverflowCount}.
     */
    private HttpResponse virtualThreads(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        String sort = request.query("sort", "cpu");
        boolean ascending = "asc".equals(request.query("order", "desc"));
        int limit = clamp(request.queryInt("limit", DEFAULT_LIMIT), 1, 200_000);
        int offset = Math.max(0, request.queryInt("offset", 0));

        JsonWriter w = new JsonWriter(1 << 15);
        synchronized (session.lock()) {
            ThreadFacts facts = ThreadFacts.of(session);
            ThreadTable table = facts.table();
            VirtualThreadLedger ledger = session.reader().virtualThreadLedger();

            List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < table.size(); i++) {
                if (table.isVirtual(i) && !table.isVirtualBucket(i)) {
                    ids.add(i);
                }
            }
            Comparator<Integer> byKey = switch (sort) {
                case "mounted" -> Comparator.comparingLong(ledger::mountedNanosOf);
                case "unmounted" -> Comparator.comparingLong(ledger::unmountedNanosOf);
                case "mounts" -> Comparator.comparingInt(ledger::mountCountOf);
                case "name" -> Comparator.comparing(table::name);
                default -> Comparator.comparingLong(facts::cpuNanos);
            };
            ids.sort((ascending ? byKey : byKey.reversed()).thenComparingInt(id -> id));

            w.beginObject();
            w.field("total", ids.size());
            w.field("tracked", "true".equals(session.meta().get("vthread.trackMounts")));
            w.field("mountEvents", session.meta().getLong("vthread.mountEvents", -1));
            w.field("unmountEvents", session.meta().getLong("vthread.unmountEvents", -1));
            w.field("durationNanos", SessionFacts.of(session).durationNanos());
            writeVirtualOverflow(w, session, table);
            w.name("threads").beginArray();
            for (int i = offset; i < ids.size() && i < offset + limit; i++) {
                int id = ids.get(i);
                w.beginObject();
                w.field("threadId", id);
                w.field("name", table.name(id));
                w.field("daemon", table.isDaemon(id));
                w.field("startTimeNanos", table.startTimeNanos(id));
                // -1 means not recorded, not zero.
                w.field("mountedNanos", ledger.mountedNanosOf(id));
                w.field("unmountedNanos", ledger.unmountedNanosOf(id));
                w.field("mountCount", ledger.mountCountOf(id));
                w.field("cpuTimeNanos", facts.cpuNanos(id));
                w.field("cpuSamples", facts.cpuSamples(id));
                w.field("allocBytes", facts.allocBytes(id));
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    // ---------------- Thread State Timeline ----------------

    /**
     * Thread state timeline: one row per thread with {@code [startNanos, state]} segments,
     * each extending until the start of the next segment.
     *
     * <p>Prefers {@code THREAD_STATES} when available, falling back to coalescing consecutive
     * {@code CPU_SAMPLES} of the same state and reporting the active {@code source} explicitly.
     *
     * <p>State {@code -1} marks intervals without evidence so the UI leaves them uncolored rather
     * than fabricating a runnable segment. Excludes the synthetic virtual-thread overflow bucket.
     */
    private HttpResponse timeline(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        int limit = clamp(request.queryInt("limit", TIMELINE_DEFAULT_LIMIT), 1, 20_000);
        String keyword = request.query("q", "").trim();

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            ThreadFacts facts = ThreadFacts.of(session);
            ThreadTable table = facts.table();
            long duration = SessionFacts.of(session).durationNanos();

            String source;
            long[][] rows;
            if (facts.states().count() > 0) {
                rows = fromStateChanges(facts);
                source = "stateChanges";
            } else if (session.reader().cpuSamples().size() > 0) {
                rows = fromCpuSamples(session, facts);
                source = "cpuSamples";
            } else {
                rows = new long[facts.size()][];
                Arrays.fill(rows, new long[0]);
                source = "none";
            }

            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < rows.length; i++) {
                if (rows[i].length == 0 || table.isVirtualBucket(i)) {
                    continue;
                }
                if (!keyword.isEmpty() && !table.name(i).contains(keyword)) {
                    continue;
                }
                order.add(i);
            }
            // Prioritize threads with the richest segment activity, then highest CPU time.
            order.sort(Comparator.<Integer>comparingInt(id -> rows[id].length)
                    .thenComparingLong(facts::cpuNanos)
                    .reversed()
                    .thenComparingInt(id -> id));

            w.beginObject();
            w.field("durationNanos", duration);
            w.field("source", source);
            w.field("total", order.size());
            w.field("truncated", order.size() > limit);
            writeVirtualOverflow(w, session, table);
            w.name("threads").beginArray();
            for (int i = 0; i < order.size() && i < limit; i++) {
                int id = order.get(i);
                long[] segments = rows[id];
                w.beginObject();
                w.field("threadId", id);
                w.field("name", table.name(id));
                w.field("daemon", table.isDaemon(id));
                w.field("virtual", table.isVirtual(id));
                w.name("segments").beginArray();
                for (int p = 0; p + 1 < segments.length; p += 2) {
                    w.pair(segments[p], segments[p + 1]);
                }
                w.endArray();
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    private static long[][] fromStateChanges(ThreadFacts facts) {
        ThreadFacts.ThreadStates states = facts.states();
        int n = facts.size();
        Rows rows = new Rows(n);
        int[] lastState = new int[n];
        Arrays.fill(lastState, Integer.MIN_VALUE);
        for (int i = 0; i < states.count(); i++) {
            int id = states.threadIdAt(i);
            if (id < 0 || id >= n) {
                continue;
            }
            int state = states.stateAt(i);
            if (state == lastState[id]) {
                continue;   // Coalesce consecutive identical states.
            }
            lastState[id] = state;
            rows.add(id, states.timeAt(i), state);
        }
        return rows.toArrays();
    }

    /**
     * Builds timeline segments from CPU samples: merges adjacent samples on the same thread when
     * they share a state within {@code 4 * samplingInterval}, and inserts an unknown gap otherwise.
     */
    private static long[][] fromCpuSamples(Session session, ThreadFacts facts) {
        CpuSampleCursor cpu = session.reader().cpuSamples();
        int n = facts.size();
        long interval = session.meta().samplingIntervalNanos();
        long gap = (interval > 0 ? interval : 10_000_000L) * 4;

        Rows rows = new Rows(n);
        int[] lastState = new int[n];
        long[] lastTime = new long[n];
        Arrays.fill(lastState, Integer.MIN_VALUE);
        for (int i = 0, m = cpu.size(); i < m; i++) {
            int id = cpu.threadIdAt(i);
            if (id < 0 || id >= n) {
                continue;
            }
            int state = cpu.threadStateAt(i);
            long time = cpu.timeAt(i);
            if (lastState[id] != Integer.MIN_VALUE && time - lastTime[id] > gap) {
                rows.add(id, lastTime[id] + gap, ThreadFacts.STATE_UNKNOWN);
                lastState[id] = Integer.MIN_VALUE;
            }
            if (state != lastState[id]) {
                rows.add(id, time, state);
                lastState[id] = state;
            }
            lastTime[id] = time;
        }
        // Terminate trailing sample segments after one gap window rather than stretching to end of recording.
        for (int id = 0; id < n; id++) {
            if (lastState[id] != Integer.MIN_VALUE) {
                rows.add(id, lastTime[id] + gap, ThreadFacts.STATE_UNKNOWN);
            }
        }
        return rows.toArrays();
    }

    /** Growable per-thread segment array storing pairs of {@code (startNanos, state)}. */
    private static final class Rows {
        private final long[][] data;
        private final int[] filled;

        Rows(int threadCount) {
            data = new long[threadCount][];
            filled = new int[threadCount];
        }

        void add(int threadId, long time, int state) {
            long[] row = data[threadId];
            if (row == null) {
                row = new long[8];
                data[threadId] = row;
            } else if (filled[threadId] + 2 > row.length) {
                row = Arrays.copyOf(row, row.length * 2);
                data[threadId] = row;
            }
            row[filled[threadId]] = time;
            row[filled[threadId] + 1] = state;
            filled[threadId] += 2;
        }

        long[][] toArrays() {
            for (int i = 0; i < data.length; i++) {
                if (data[i] == null) {
                    data[i] = new long[0];
                } else if (filled[i] != data[i].length) {
                    data[i] = Arrays.copyOf(data[i], filled[i]);
                }
            }
            return data;
        }
    }

    private static void writeVirtualOverflow(JsonWriter w, Session session, ThreadTable table) {
        w.field("virtualOverflowCount", session.meta().getLong("threads.virtualOverflowCount", 0));
        w.field("virtualBucketThreadId", table.virtualBucketId());
        w.field("maxVirtualThreads", session.meta().getLong("limits.maxVirtualThreads", 0));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
