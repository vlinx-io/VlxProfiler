package io.vlinx.profiler.server.api;

import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.GcEventCursor;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GC activity endpoint: individual GC pause timestamps, durations, collectors, causes, and
 * before/after heap occupancy.
 *
 * <h2>Difference from the GC telemetry channel</h2>
 *
 * <p>Telemetry channel 11 records monotonic cumulative GC pause time, whereas this endpoint exposes
 * individual pause events for latency spike diagnosis.
 *
 * <h2>Pairing JVMTI pauses with JMX GC notifications</h2>
 *
 * <p>Pause timestamps and nanosecond durations come from JVMTI GC callbacks, while collector names,
 * causes, and heap before/after sizes come from Java-side GC notifications paired by timestamp.
 * {@code named} and {@code detailUnmatched} report how many pauses matched a notification detail
 * (concurrent GC phases emit JMX notifications without a full JVMTI stop-the-world callback).
 */
public final class GcApi {

    private final SessionManager sessions;

    public GcApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/gc", this::list);
    }

    private HttpResponse list(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        int limit = Math.max(1, Math.min(request.queryInt("limit", 5000), 200_000));

        JsonWriter w = new JsonWriter(1 << 15);
        synchronized (session.lock()) {
            GcEventCursor gc = session.reader().gcEvents();

            long totalPause = 0;
            long maxPause = 0;
            long fullCount = 0;
            long reclaimed = 0;
            // Aggregate by collector in insertion order so output order is deterministic per snapshot.
            Map<String, long[]> byCollector = new LinkedHashMap<>();
            Map<String, Long> byCause = new HashMap<>();
            gc.reset();
            while (gc.next()) {
                totalPause += gc.durationNanos();
                maxPause = Math.max(maxPause, gc.durationNanos());
                if (gc.isFullGc()) {
                    fullCount++;
                }
                reclaimed += Math.max(0, gc.reclaimedBytes());
                String name = gc.collectorName();
                long[] agg = byCollector.computeIfAbsent(name.isEmpty() ? "Unknown" : name,
                        k -> new long[3]);
                agg[0]++;
                agg[1] += gc.durationNanos();
                agg[2] = Math.max(agg[2], gc.durationNanos());
                String cause = gc.cause();
                if (!cause.isEmpty()) {
                    byCause.merge(cause, 1L, Long::sum);
                }
            }
            gc.reset();

            w.beginObject();
            w.field("count", gc.count());
            w.field("totalPauseNanos", totalPause);
            w.field("maxPauseNanos", maxPause);
            w.field("fullCount", fullCount);
            w.field("reclaimedBytes", reclaimed);
            w.field("named", session.meta().getLong("gc.named", 0));
            w.field("detailUnmatched", session.meta().getLong("gc.detailUnmatched", 0));

            w.name("collectors").beginArray();
            for (Map.Entry<String, long[]> e : byCollector.entrySet()) {
                w.beginObject();
                w.field("name", e.getKey());
                w.field("count", e.getValue()[0]);
                w.field("totalPauseNanos", e.getValue()[1]);
                w.field("maxPauseNanos", e.getValue()[2]);
                w.endObject();
            }
            w.endArray();

            w.name("causes").beginArray();
            for (Map.Entry<String, Long> e : byCause.entrySet()) {
                w.beginObject();
                w.field("cause", e.getKey());
                w.field("count", e.getValue());
                w.endObject();
            }
            w.endArray();

            w.name("events").beginArray();
            int written = 0;
            while (gc.next() && written < limit) {
                w.beginObject();
                w.field("timeNanos", gc.timeNanos());
                w.field("durationNanos", gc.durationNanos());
                w.field("collectorName", gc.collectorName());
                w.field("cause", gc.cause());
                w.field("heapUsedBefore", gc.heapUsedBefore());
                w.field("heapUsedAfter", gc.heapUsedAfter());
                w.field("reclaimedBytes", gc.reclaimedBytes());
                w.field("full", gc.isFullGc());
                w.endObject();
                written++;
            }
            gc.reset();
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }
}
