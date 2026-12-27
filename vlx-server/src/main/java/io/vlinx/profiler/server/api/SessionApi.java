package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.BookmarkCursor;
import io.vlinx.profiler.snapshot.TelemetrySeries;

import java.util.Map;

/** Session lifecycle, metadata queries, telemetries, bookmarks, and sampling quality endpoints. */
public final class SessionApi {

    private final SessionManager sessions;

    public SessionApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions", this::list);
        router.post("/api/sessions/open", this::open);
        router.get("/api/sessions/{id}", this::detail);
        router.delete("/api/sessions/{id}", this::close);
        router.get("/api/sessions/{id}/telemetry", this::telemetry);
        router.get("/api/sessions/{id}/bookmarks", this::bookmarks);
        router.get("/api/sessions/{id}/sampling", this::sampling);
    }

    private HttpResponse list(HttpRequest request) {
        JsonWriter json = new JsonWriter();
        json.beginArray();
        for (Session session : sessions.list()) {
            writeSummary(json, session);
        }
        json.endArray();
        return HttpResponse.json(json);
    }

    private HttpResponse open(HttpRequest request) {
        Map<String, Object> body = JsonParser.parseObject(request.bodyText());
        String path = JsonParser.string(body, "path");
        if (path == null || path.isBlank()) {
            return HttpResponse.error(400, "Snapshot file path is required");
        }
        Session session = sessions.open(path);
        JsonWriter json = new JsonWriter();
        writeDetail(json, session);
        return HttpResponse.json(json);
    }

    private HttpResponse detail(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        JsonWriter json = new JsonWriter();
        writeDetail(json, session);
        return HttpResponse.json(json);
    }

    private HttpResponse close(HttpRequest request) {
        sessions.close(request.pathParam("id"));
        return HttpResponse.json(new JsonWriter().beginObject().field("closed", true).endObject());
    }

    private HttpResponse telemetry(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        JsonWriter json = new JsonWriter();

        synchronized (session.lock()) {
            TelemetrySeries series = session.reader().telemetry();
            json.beginObject().name("channels").beginArray();
            for (int channel : series.channels()) {
                long[] values = series.valuesOf(channel);
                long[] times = series.timesOf(channel);
                json.beginObject()
                        .field("id", channel)
                        .field("name", VlxFormat.telemetryChannelName(channel))
                        .field("unit", unitOf(channel))
                        .name("points").beginArray();
                // Emit [time, value] pairs instead of objects to avoid doubling payload size
                // with repeated property names across tens of thousands of telemetry points.
                for (int i = 0; i < values.length && i < times.length; i++) {
                    json.pair(times[i], values[i]);
                }
                json.endArray().endObject();
            }
            json.endArray().endObject();
        }
        return HttpResponse.json(json);
    }

    /**
     * Bookmarks: annotated timestamps recorded during profiling, each with a label and color.
     *
     * <p>Exposed as a dedicated endpoint rather than bundled into telemetries because bookmarks
     * can be added interactively during a live session and refreshed independently.
     *
     * <p>Timestamps are relative nanoseconds since recording start, sharing the same time axis
     * as telemetry points and GC events.
     */
    private HttpResponse bookmarks(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        JsonWriter json = new JsonWriter(1 << 12);
        synchronized (session.lock()) {
            BookmarkCursor marks = session.reader().bookmarks();
            marks.reset();
            json.beginObject().field("count", marks.count()).name("bookmarks").beginArray();
            while (marks.next()) {
                json.beginObject()
                        .field("timeNanos", marks.timeNanos())
                        .field("name", marks.name())
                        .field("color", marks.colorHex())
                        .field("dashed", marks.isDashed())
                        .endObject();
            }
            marks.reset();
            json.endArray().endObject();
        }
        return HttpResponse.json(json);
    }

    /**
     * Sampling quality summary for this profile.
     *
     * <p>Kept separate from session details because only CPU views consume these counters.
     * Older snapshots without sampling metadata return {@code recorded: false}.
     */
    private HttpResponse sampling(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        JsonWriter json = new JsonWriter(512);
        synchronized (session.lock()) {
            SamplingQuality.of(session.meta().entries()).writeJson(json);
        }
        return HttpResponse.json(json);
    }

    private static String unitOf(int channel) {
        switch (channel) {
            case VlxFormat.TELEMETRY_HEAP_USED:
            case VlxFormat.TELEMETRY_HEAP_COMMITTED:
            case VlxFormat.TELEMETRY_HEAP_MAX:
            case VlxFormat.TELEMETRY_NONHEAP_USED:
            case VlxFormat.TELEMETRY_NONHEAP_COMMITTED:
            case VlxFormat.TELEMETRY_RECORDED_BYTES:
                return "bytes";
            case VlxFormat.TELEMETRY_CPU_LOAD_PROCESS:
            case VlxFormat.TELEMETRY_CPU_LOAD_SYSTEM:
                // Stored by the agent as integer basis points (1/10000) to avoid floats in snapshots.
                return "permyriad";
            case VlxFormat.TELEMETRY_GC_TIME_CUMULATIVE:
                return "nanos";
            default:
                return "count";
        }
    }

    private void writeSummary(JsonWriter json, Session session) {
        json.beginObject()
                .field("id", session.id())
                .field("kind", session.kind())
                .field("path", session.path() == null ? "" : session.path().toString())
                .field("openedAt", session.openedAtMillis());
        // Include recording creation timestamp and duration so session lists can render them directly.
        synchronized (session.lock()) {
            json.field("createdAt", session.meta().createdAtMillis());
            json.field("durationNanos", session.meta().durationNanos());
        }
        json.endObject();
    }

    private void writeDetail(JsonWriter json, Session session) {
        SessionFacts facts = SessionFacts.of(session);
        json.beginObject()
                .field("id", session.id())
                .field("kind", session.kind())
                .field("path", session.path() == null ? "" : session.path().toString())
                .field("openedAt", session.openedAtMillis());

        synchronized (session.lock()) {
            json.field("createdAt", session.meta().createdAtMillis());
            json.field("durationNanos", session.meta().durationNanos());
            json.field("meta", session.meta().entries());
        }

        // Tell the UI upfront which views have data so it can enable or dim navigation items
        // without probing every endpoint.
        json.name("available").beginObject()
                .field("cpu", facts.cpu())
                .field("alloc", facts.alloc())
                .field("heap", facts.heap())
                .field("threads", facts.threads())
                .field("monitors", facts.monitors())
                .field("probes", facts.probes())
                .field("telemetry", facts.telemetry())
                .field("exceptions", facts.exceptions())
                .field("gc", facts.gc())
                .field("threadDumps", facts.threadDumps())
                .field("instrument", facts.instrument())
                .field("trace", facts.trace())
                .field("bookmarks", facts.bookmarks())
                .endObject();

        json.name("counts").beginObject()
                .field("cpuSamples", facts.cpuSamples())
                .field("allocSamples", facts.allocSamples())
                .field("heapObjects", facts.heapObjects())
                .field("monitorEvents", facts.monitorEvents())
                .field("probeEvents", facts.probeEvents())
                .field("exceptionSites", facts.exceptionSites())
                .field("gcEvents", facts.gcEvents())
                .field("threads", facts.threadCount())
                .field("threadDumps", facts.threadDumpCount())
                .field("instrumentCalls", facts.instrumentCalls())
                .field("traceSpans", facts.traceSpans())
                .field("traceCount", facts.traceCount())
                .field("bookmarks", facts.bookmarkCount())
                .endObject();

        json.endObject();
    }
}
