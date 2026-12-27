package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.LeakSuspectAnalyzer;
import io.vlinx.profiler.engine.diagnosis.Conclusion;
import io.vlinx.profiler.engine.diagnosis.DiagnosisContext;
import io.vlinx.profiler.engine.diagnosis.DiagnosisOptions;
import io.vlinx.profiler.engine.diagnosis.DiagnosisReport;
import io.vlinx.profiler.engine.diagnosis.Diagnostics;
import io.vlinx.profiler.engine.diagnosis.Evidence;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;

import java.util.List;
import java.util.Map;

/**
 * Automated snapshot diagnostics: runs all built-in analyzers in one pass and returns actionable
 * findings paired with {@code verify} navigation links into the corresponding detail views.
 *
 * <h2>Why all conclusions are returned in a single response</h2>
 *
 * <p>Across the four runtime analyzers plus leak suspects and heap inspections, reports typically
 * contain a few dozen conclusions totaling tens of kilobytes; raw backing events remain in their
 * respective detail views.
 *
 * <h2>Heap diagnostics are opt-in</h2>
 *
 * <p>Leak suspects and heap inspections require computing the dominator tree, which can take
 * minutes on heaps with tens of millions of objects. Heap diagnostics are therefore skipped unless
 * {@code heap=true} is passed explicitly, and skipped reports explain why rather than reporting
 * zero findings.
 */
public final class DiagnosticsApi {

    private final SessionManager sessions;

    public DiagnosticsApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/diagnostics", this::list);
        router.get("/api/sessions/{id}/diagnostics/{name}", this::detail);
    }

    private HttpResponse list(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        Diagnostics diagnostics = diagnosticsOf(session, request);

        JsonWriter w = new JsonWriter(1 << 16);
        synchronized (session.lock()) {
            List<DiagnosisReport> reports = diagnostics.runAll();
            w.beginObject();
            w.field("total", diagnostics.totalConclusions());
            w.field("unavailable", diagnostics.unavailableCount());
            w.field("durationNanos", diagnostics.context().durationNanos());
            w.field("heapIncluded", heapWanted(request));
            writeThresholds(w, diagnostics.context().options());
            w.name("diagnoses").beginArray();
            for (DiagnosisReport report : reports) {
                writeReport(w, report);
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    /** Returns a single diagnostic analyzer report in the same format as {@link #list}. */
    private HttpResponse detail(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        Diagnostics diagnostics = diagnosticsOf(session, request);
        String name = request.pathParam("name");
        JsonWriter w = new JsonWriter(1 << 14);
        synchronized (session.lock()) {
            DiagnosisReport report = diagnostics.report(name);
            if (report == null) {
                throw HttpException.notFound("Diagnostic analyzer not found: " + name);
            }
            writeReport(w, report);
        }
        return HttpResponse.json(w);
    }

    /**
     * Builds or retrieves cached diagnostic reports for the session.
     *
     * <p>The cache key incorporates both {@code heap} and threshold options so distinct threshold
     * overrides never collide.
     *
     * <p><b>Eagerly executes inside the session lock:</b> {@code Inspections} lazily traverses the
     * dominator tree and memory-mapped {@code HeapGraph}, both of which are unmapped when a session
     * closes. Running {@code diagnostics.runAll()} inside {@link Session#cached} materializes
     * immutable conclusion records while holding the session lock, preventing use-after-close races.
     */
    static Diagnostics diagnosticsOf(Session session, HttpRequest request) {
        DiagnosisOptions options = optionsOf(request);
        boolean heap = heapWanted(request);
        String key = "diagnostics|" + heap + "|" + options;
        return session.cached(key, () -> {
            DiagnosisContext context;
            synchronized (session.lock()) {
                context = DiagnosisContext.of(session.reader(),
                        SessionFacts.of(session).durationNanos(), options);
            }
            Diagnostics diagnostics = new Diagnostics(context);
            if (!heap) {
                diagnostics.heapUnavailable("Heap analysis was skipped. Leak suspects and heap inspections "
                        + "require building the dominator tree, which can take minutes on large heaps; "
                        + "pass heap=true to include them.");
            } else if (session.heapGraph() == null || session.heapGraph().objectCount() == 0) {
                diagnostics.heapUnavailable("This snapshot contains no heap data. Record a new snapshot with heap=true.");
            } else {
                List<LeakSuspectAnalyzer.Suspect> suspects = session.cached("heap.leaks",
                        () -> new LeakSuspectAnalyzer(HeapApi.graph(session),
                                HeapApi.dominators(session)).analyze());
                diagnostics.heap(HeapApi.inspections(session), suspects);
            }
            // Materialize immutable conclusions while holding the session lock.
            diagnostics.runAll();
            return diagnostics;
        });
    }

    private static boolean heapWanted(HttpRequest request) {
        return "true".equals(request.query("heap", "false"));
    }

    /**
     * Parses diagnostic threshold overrides from dotted query parameters such as
     * {@code ?gc.maxPauseShare=0.03}. Unrecognized threshold keys fail with HTTP 400.
     */
    static DiagnosisOptions optionsOf(HttpRequest request) {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        for (Map.Entry<String, String> entry : request.query().entrySet()) {
            String key = entry.getKey();
            if (key.indexOf('.') < 0) {
                continue;   // Plain parameters such as 'heap' are not threshold overrides
            }
            try {
                options = options.with(key, Double.parseDouble(entry.getValue().trim()));
            } catch (NumberFormatException e) {
                throw new HttpException(400, "Threshold " + key + " is not a number: " + entry.getValue());
            } catch (IllegalArgumentException e) {
                throw new HttpException(400, e.getMessage());
            }
        }
        return options;
    }

    private static void writeThresholds(JsonWriter w, DiagnosisOptions options) {
        w.name("thresholds").beginArray();
        for (DiagnosisOptions.Threshold t : options.thresholds()) {
            w.beginObject();
            w.field("key", t.key());
            w.field("value", t.value());
            w.field("label", t.label());
            w.field("basis", t.basis());
            w.endObject();
        }
        w.endArray();
    }

    private static void writeReport(JsonWriter w, DiagnosisReport report) {
        w.beginObject();
        w.field("id", report.id());
        w.field("title", report.title());
        w.field("summary", report.summary());
        w.field("available", report.available());
        w.field("unavailableReason", report.unavailableReason());
        w.field("count", report.count());
        w.field("elapsedMs", report.elapsedMillis());
        w.name("conclusions").beginArray();
        for (Conclusion c : report.conclusions()) {
            w.beginObject();
            w.field("index", c.index());
            w.field("ref", c.ref());
            w.field("title", c.title());
            w.field("detail", c.detail());
            w.field("basis", c.basis());
            w.field("confidence", c.confidence().id());
            w.field("confidenceLabel", c.confidence().label());
            w.field("confidenceReason", c.confidenceReason());
            w.field("impact", c.impact());
            w.field("impactUnit", c.impactUnit().id());
            w.field("impactText", c.impactUnit().format(c.impact()));
            w.field("impactBasis", c.impactBasis());
            w.field("verify", c.verify());
            w.name("evidence").beginArray();
            for (Evidence e : c.evidence()) {
                w.beginObject().field("label", e.label()).field("value", e.value()).endObject();
            }
            w.endArray();
            w.endObject();
        }
        w.endArray();
        w.endObject();
    }
}
