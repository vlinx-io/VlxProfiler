package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.inspection.Finding;
import io.vlinx.profiler.engine.inspection.InspectionReport;
import io.vlinx.profiler.engine.inspection.Inspections;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;

import java.util.List;

/**
 * Heap Inspections REST endpoints: runs built-in heap inspections to surface memory waste and leak suspects.
 *
 * <h2>Integration with Heap Walker</h2>
 *
 * <p>While the Heap Walker answers "who references instances of class X" once a suspect class is known,
 * Inspections work proactively without requiring an initial guess. Every finding includes a {@code steps}
 * specification (such as {@code inspection:large-arrays/0}) that plugs directly into the Heap Walker
 * so users can drill into incoming references, dominators, and GC root paths immediately.
 *
 * <h2>Unpaginated Findings Summary</h2>
 *
 * <p>All built-in inspections combined typically produce only a few dozen summary findings (tens of KB),
 * so returning them in one response lets the UI rank inspections by estimated savings immediately.
 * Individual object lists are omitted from the summary and browsed on demand through the Heap Walker.
 */
public final class InspectionsApi {

    private final SessionManager sessions;

    public InspectionsApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/inspections", this::list);
        router.get("/api/sessions/{id}/inspections/{name}", this::detail);
    }

    /** Runs all inspections and returns each report together with its findings. */
    private HttpResponse list(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapApi.graph(session);   // Fail fast with 404 when the snapshot has no heap data
        Inspections inspections = HeapApi.inspections(session);
        List<InspectionReport> reports = inspections.runAll();

        JsonWriter w = new JsonWriter(1 << 15);
        w.beginObject();
        w.field("totalSavings", inspections.totalSavingsBytes());
        w.field("heapPrimitives", !session.heapPrimitives().isEmpty());
        w.name("inspections").beginArray();
        for (InspectionReport report : reports) {
            writeReport(w, report, true);
        }
        w.endArray();
        w.endObject();
        return HttpResponse.json(w);
    }

    /** Returns a single inspection report in the same format as the list endpoint. */
    private HttpResponse detail(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        HeapApi.graph(session);
        String name = request.pathParam("name");
        InspectionReport report = HeapApi.inspections(session).report(name);
        if (report == null) {
            throw HttpException.notFound("Inspection not found: " + name);
        }
        JsonWriter w = new JsonWriter(1 << 14);
        writeReport(w, report, true);
        return HttpResponse.json(w);
    }

    private static void writeReport(JsonWriter w, InspectionReport report, boolean withFindings) {
        w.beginObject();
        w.field("id", report.id());
        w.field("title", report.title());
        w.field("summary", report.summary());
        w.field("available", report.available());
        w.field("unavailableReason", report.unavailableReason());
        w.field("savings", report.totalSavingsBytes());
        w.field("objects", report.totalObjects());
        w.field("elapsedMs", report.elapsedMillis());
        w.field("findingCount", report.findings().size());
        if (withFindings) {
            w.name("findings").beginArray();
            for (Finding f : report.findings()) {
                w.beginObject();
                w.field("index", f.index());
                w.field("title", f.title());
                w.field("detail", f.detail());
                w.field("objects", f.objectCount());
                w.field("shallow", f.shallowBytes());
                w.field("retained", f.retainedBytes());
                w.field("savings", f.savingsBytes());
                w.field("savingsBasis", f.savingsBasis());
                w.field("truncated", f.truncated());
                w.field("listed", f.objectIds().length);
                // Heap Walker step chain specification; the UI can navigate directly using this value.
                w.field("steps", f.walkerSpec());
                w.endObject();
            }
            w.endArray();
        }
        w.endObject();
    }
}
