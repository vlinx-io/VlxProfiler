package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.TraceIndex;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.ProbeEventCursor;
import io.vlinx.profiler.snapshot.ThreadTable;
import io.vlinx.profiler.snapshot.TraceSpanCursor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Request Tracing API: correlates distributed request traces across snapshots by shared trace ID.
 *
 * <h2>Session-Independent Trace Lookup</h2>
 *
 * <p>{@code /api/traces/{traceId}} is intentionally not scoped to a single session: it searches
 * all open snapshots to locate every process that participated in a given distributed trace,
 * enabling direct cross-process navigation without guessing which session holds the downstream hop.
 *
 * <h2>Local Span Duration Semantics</h2>
 *
 * <p>{@code localSpanNanos} reports wall-clock time covered by spans inside <b>this process</b>,
 * not the end-to-end client latency across remote services whose work lives in other snapshots.
 */
public final class TraceApi {

    private static final int DEFAULT_LIMIT = 200;

    private final SessionManager sessions;

    public TraceApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/traces", this::list);
        router.get("/api/sessions/{id}/traces/{traceId}", this::detail);
        router.get("/api/sessions/{id}/traces/{traceId}/spans/{spanId}/calls", this::spanCalls);
        // Session-independent lookup across all open snapshots for cross-process trace navigation.
        router.get("/api/traces/{traceId}", this::locate);
    }

    /** Lists traces recorded in this snapshot. */
    private HttpResponse list(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        String sort = request.query("sort", "longest");
        int limit = clamp(request.queryInt("limit", DEFAULT_LIMIT), 1, 20_000);

        JsonWriter w = new JsonWriter(1 << 15);
        synchronized (session.lock()) {
            TraceIndex index = indexOf(session);
            TraceSpanCursor spans = index.spans();
            w.beginObject();
            writeAccounting(w, session);
            w.field("spanCount", spans.size());
            w.field("traceCount", index.traceCount());
            w.field("waitingSpanCount", spans.waitingSpanCount());
            w.name("traces").beginArray();
            List<TraceIndex.Trace> all = index.sorted(sort);
            for (int i = 0; i < all.size() && i < limit; i++) {
                TraceIndex.Trace trace = all.get(i);
                w.beginObject();
                w.field("traceId", trace.traceId());
                w.field("rootName", spans.nameAt(trace.rootSpanIndex()));
                w.field("rootKind", spans.kindNameAt(trace.rootSpanIndex()));
                w.field("spanCount", trace.spanCount());
                w.field("serverSpans", trace.serverSpans());
                w.field("clientSpans", trace.clientSpans());
                writeLong(w, "startNanos", trace.startNanos());
                writeLong(w, "localSpanNanos", trace.localSpanNanos());
                writeLong(w, "longestSpanNanos", trace.longestSpanNanos());
                // Preserve numeric fields while completeness flags indicate whether wait/wall-clock differences are exact.
                writeLong(w, "busyNanos", trace.busyNanos());
                writeLong(w, "waitNanos", trace.waitNanos());
                writeWaitSummary(w,spans,trace);
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    /** Returns every span belonging to a single trace within this snapshot. */
    private HttpResponse detail(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        String traceId = request.pathParam("traceId");

        JsonWriter w = new JsonWriter(1 << 14);
        synchronized (session.lock()) {
            TraceIndex index = indexOf(session);
            TraceIndex.Trace trace = index.find(traceId);
            if (trace == null) {
                throw HttpException.notFound("Trace not found in snapshot: " + traceId);
            }
            TraceSpanCursor spans = index.spans();
            ThreadTable threads = session.reader().threads();

            w.beginObject();
            w.field("traceId", trace.traceId());
            w.field("spanCount", trace.spanCount());
            writeLong(w, "startNanos", trace.startNanos());
            writeLong(w, "localSpanNanos", trace.localSpanNanos());
            writeLong(w, "busyNanos", trace.busyNanos());
            writeLong(w, "waitNanos", trace.waitNanos());
                writeWaitSummary(w,spans,trace);
            w.name("spans").beginArray();
            for (int i : trace.spanIndexes()) {
                w.beginObject();
                w.field("spanId", spans.spanIdHexAt(i));
                w.field("parentSpanId", spans.parentSpanIdHexAt(i));
                // Evaluated per span rather than only on the entry span because a single trace
                // can re-enter the same service multiple times from an upstream caller.
                w.field("parentIsRemote", index.parentIsRemote(i));
                w.field("name", spans.nameAt(i));
                w.field("kind", spans.kindNameAt(i));
                writeLong(w, "startNanos", spans.timestampAt(i));
                writeLong(w, "durationNanos", spans.durationNanosAt(i));
                // Zero waitNanos alone is ambiguous; explicit flags distinguish measured zero from unmeasured.
                w.field("waitMeasured", spans.waitMeasuredAt(i));
                w.field("waitComplete", spans.waitCompleteAt(i));
                w.field("cpuTimeMeasured", false);
                w.field("uncoveredWallNanos", spans.waitCompleteAt(i) ? Long.toString(spans.busyNanosAt(i)) : null);
                writeLong(w, "waitNanos", spans.waitNanosAt(i));
                writeLong(w, "busyNanos", spans.busyNanosAt(i));
                w.field("threadId", spans.threadIdAt(i));
                // Bounds-check against threads.size() because snapshots without a THREADS section
                // still carry thread IDs on spans.
                int spanThread = spans.threadIdAt(i);
                w.field("threadName", spanThread >= 0 && spanThread < threads.size()
                        ? threads.name(spanThread) : "");
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    /** Emits both a JSON number and a decimal string suffix ({@code *Exact}) for full 64-bit precision in browsers. */
    private static void writeLong(JsonWriter w, String name, long value) {
        w.field(name, value);
        w.field(name + "Exact", Long.toString(value));
    }

    private static void writeWaitSummary(JsonWriter w,TraceSpanCursor spans,TraceIndex.Trace trace) {
        TraceSpanCursor.WaitSummary s=spans.waitSummary(trace.spanIndexes());
        w.field("waitMeasured",s.unmeasuredSpans==0);w.field("waitComplete",s.complete());w.field("cpuTimeMeasured",false);
        w.field("waitUnmeasuredSpanCount",s.unmeasuredSpans);w.field("waitIncompleteSpanCount",s.incompleteSpans);
        w.field("measuredWaitNanos",Long.toString(s.measuredWaitNanos));
        w.field("uncoveredWallNanos",s.complete()?Long.toString(s.uncoveredWallNanos):null);
    }

    /**
     * Infers probe calls executed on the span's thread during the span's time window.
     *
     * <h2>Time-Window Inference</h2>
     *
     * <p>Trace spans do not store direct edges to {@code PROBE_EVENTS}, so this endpoint correlates
     * probe events executed on the same {@code threadId} within {@code [startNanos, startNanos + durationNanos)}.
     *
     * <p>When nested or adjacent spans overlap on the same thread, {@code overlappingSpanCount} is
     * non-zero and {@code inferred: true} reminds the UI to present the correlation as a time-window
     * match rather than strict causality.
     */
    private HttpResponse spanCalls(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        String traceId = request.pathParam("traceId");
        String spanId = request.pathParam("spanId");
        int limit = clamp(request.queryInt("limit", DEFAULT_LIMIT), 1, 20_000);

        JsonWriter w = new JsonWriter(1 << 14);
        synchronized (session.lock()) {
            TraceIndex index = indexOf(session);
            TraceIndex.Trace trace = index.find(traceId);
            if (trace == null) {
                throw HttpException.notFound("Trace not found in snapshot: " + traceId);
            }
            TraceSpanCursor spans = index.spans();
            int span = -1;
            for (int i : trace.spanIndexes()) {
                if (spans.spanIdHexAt(i).equalsIgnoreCase(spanId)) {
                    span = i;
                    break;
                }
            }
            if (span < 0) {
                throw HttpException.notFound("Span not found in trace: " + spanId);
            }

            int thread = spans.threadIdAt(span);
            long from = spans.timestampAt(span);
            long to = from + spans.durationNanosAt(span);

            // Count other spans on the same thread starting inside [from, to) to flag nested overlap.
            int overlapping = 0;
            for (int i : trace.spanIndexes()) {
                if (i == span || spans.threadIdAt(i) != thread) {
                    continue;
                }
                long start = spans.timestampAt(i);
                if (start >= from && start < to) {
                    overlapping++;
                }
            }

            ProbeEventCursor events = session.reader().probeEvents();
            ProbeApi.Probes probes = ProbeApi.Probes.of(session);
            ThreadTable threads = session.reader().threads();

            w.beginObject();
            w.field("traceId", traceId);
            w.field("spanId", spans.spanIdHexAt(span));
            w.field("spanName", spans.nameAt(span));
            w.field("threadId", thread);
            w.field("threadName", thread >= 0 && thread < threads.size() ? threads.name(thread) : "");
            writeLong(w, "fromNanos", from);
            writeLong(w, "toNanos", to);
            w.field("overlappingSpanCount", overlapping);
            // Explicit marker for the UI that calls are correlated by thread + time window.
            w.field("inferred", true);

            List<Integer> hits = new ArrayList<>();
            long totalNanos = 0;
            for (int i = 0; i < events.count(); i++) {
                if (events.threadIdAt(i) != thread) {
                    continue;
                }
                long time = events.timeAt(i);
                if (time < from || time >= to) {
                    continue;
                }
                hits.add(i);
                totalNanos += events.durationAt(i);
            }
            w.field("callCount", hits.size());
            writeLong(w, "totalNanos", totalNanos);
            w.name("calls").beginArray();
            for (int i = 0; i < hits.size() && i < limit; i++) {
                int e = hits.get(i);
                w.beginObject();
                w.field("id", e);
                writeLong(w, "timeNanos", events.timeAt(e));
                writeLong(w, "durationNanos", events.durationAt(e));
                w.field("probeName", probes.displayNameOf(events.probeIdAt(e)));
                w.field("payload", events.payloadAt(e));
                w.field("threw", events.threwAt(e));
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    /**
     * Locates all currently open sessions containing the given {@code traceId}
     * to power cross-process jump links in the UI.
     */
    private HttpResponse locate(HttpRequest request) {
        String traceId = request.pathParam("traceId");
        JsonWriter w = new JsonWriter(1 << 13);
        w.beginObject();
        w.field("traceId", traceId);
        w.name("sessions").beginArray();
        int found = 0;
        for (Session session : sessions.list()) {
            synchronized (session.lock()) {
                if (!session.reader().traceSpans().isEmpty()) {
                    TraceIndex.Trace trace = indexOf(session).find(traceId);
                    if (trace != null) {
                        found++;
                        w.beginObject();
                        w.field("sessionId", session.id());
                        w.field("path", session.path().toString());
                        w.field("processName", session.meta().processName());
                        w.field("pid", session.meta().pid());
                        w.field("spanCount", trace.spanCount());
                        w.field("rootName",
                                session.reader().traceSpans().nameAt(trace.rootSpanIndex()));
                        w.endObject();
                    }
                }
            }
        }
        w.endArray();
        w.field("found", found);
        w.endObject();
        return HttpResponse.json(w);
    }

    /**
     * Writes trace propagation counters alongside untracked probe call diagnostics.
     *
     * <p>Untracked calls are non-split probe events without an enclosing split context in a
     * snapshot where split probes are enabled -- typically caused by work dispatched onto worker
     * threads without cross-thread context propagation.
     */
    private static void writeAccounting(JsonWriter w, Session session) {
        w.field("enabled", "true".equals(session.meta().get("trace.enabled")));
        writeLong(w, "continued", session.meta().getLong("trace.continued", 0));
        writeLong(w, "injected", session.meta().getLong("trace.injected", 0));
        // Outbound calls whose request carrier was immutable, preventing trace header injection.
        writeLong(w, "injectFailed", session.meta().getLong("trace.injectFailed", 0));
        writeLong(w, "malformed", session.meta().getLong("trace.malformed", 0));
        writeLong(w, "overflow", session.meta().getLong("trace.overflow", 0));
        // Inbound batch operations (such as a single Kafka poll returning multiple traced records)
        // where multiple spans share the same underlying batch duration.
        writeLong(w, "batchShared", session.meta().getLong("trace.batchShared", 0));

        long[] untracked = countUntracked(session);
        writeLong(w, "untrackedCalls", untracked[0]);
        writeLong(w, "splitCalls", untracked[1]);
    }

    /**
     * Counts non-split probe calls lacking an enclosing split context.
     *
     * <p>Only non-split probe events are counted because a top-level split probe's own event
     * records its <i>outer</i> split context (which is naturally empty for an entry request).
     * Returns {@code [0, 0]} when no split probe is enabled in the snapshot.
     *
     * @return {@code [untrackedNonSplitCalls, totalNonSplitCalls]}
     */
    private static long[] countUntracked(Session session) {
        boolean anySplitProbe = false;
        boolean[] isSplitProbe = new boolean[MAX_PROBES];
        for (Map.Entry<String, String> entry : session.meta().entries().entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("probe.") && key.endsWith(".split")
                    && "true".equals(entry.getValue())) {
                try {
                    int id = Integer.parseInt(key.substring("probe.".length(),
                            key.length() - ".split".length()));
                    if (id >= 0 && id < MAX_PROBES) {
                        isSplitProbe[id] = true;
                        anySplitProbe = true;
                    }
                } catch (NumberFormatException ignored) {
                    // Ignore non-numeric probe keys in META.
                }
            }
        }
        if (!anySplitProbe) {
            return new long[]{0, 0};
        }
        ProbeEventCursor events = session.reader().probeEvents();
        long outside = 0;
        long total = 0;
        for (int i = 0; i < events.count(); i++) {
            int probeId = events.probeIdAt(i);
            if (probeId >= 0 && probeId < MAX_PROBES && isSplitProbe[probeId]) {
                continue;
            }
            total++;
            String split = events.splitAt(i);
            if (split == null || split.isEmpty()) {
                outside++;
            }
        }
        return new long[]{outside, total};
    }

    /** Maximum probe ID bound, matching the native agent constant. */
    private static final int MAX_PROBES = 64;

    private static TraceIndex indexOf(Session session) {
        return session.cached("traceIndex",
                () -> new TraceIndex(session.reader().traceSpans()));
    }

    private static int clamp(int value, int low, int high) {
        return Math.max(low, Math.min(high, value));
    }
}
