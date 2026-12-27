package io.vlinx.profiler.engine.diagnosis;

import io.vlinx.profiler.engine.LeakSuspectAnalyzer;
import io.vlinx.profiler.engine.inspection.Finding;
import io.vlinx.profiler.engine.inspection.InspectionReport;
import io.vlinx.profiler.engine.inspection.Inspections;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified diagnostics entry point aggregating all automated problem detectors across a snapshot.
 *
 * <h2>Aggregated Sources</h2>
 *
 * <ol>
 *   <li>Four timeline analyzers: Lock Contention, GC Pressure, N+1 Queries, and Thread Pool Starvation;
 *   <li>Leak Suspects ({@link LeakSuspectAnalyzer});
 *   <li>Heap Inspections ({@link Inspections}), converting each preset inspection's findings into
 *       uniform {@link Conclusion} records.
 * </ol>
 *
 * <p>The latter two require a heap dump while timeline analyzers do not. Callers pass heap inputs
 * via {@link #heap(Inspections, List)} when available, or call {@link #heapUnavailable(String)} to
 * distinguish "no heap recorded" from "heap clean".
 *
 * <h2>Why Conclusions Are Grouped Rather Than Globally Ranked</h2>
 *
 * <p>Different diagnosis groups measure incommensurable units: lock contention costs thread time,
 * heap inspections measure reclaimable bytes, and thread pool starvation counts stalled worker
 * occurrences. No honest formula can rank "3 seconds" against "20 MB". Conclusions are therefore
 * sorted within each group by that group's natural impact metric, and groups appear in the fixed
 * order returned by {@link #reportOrder()}.
 *
 * <h2>Cached Results</h2>
 *
 * <p>Conclusion references (e.g. {@code lock-contention/0}) appear in URLs and must resolve
 * consistently across requests, so diagnostics run at most once per instance and serve cached
 * immutable reports thereafter.
 */
public final class Diagnostics {

    /** Group identifier for Leak Suspects. */
    public static final String LEAK_ID = "leak-suspects";

    /** Returns the four default timeline analyzers in fixed display order. */
    public static List<Diagnosis> defaults() {
        return List.of(new LockContentionDiagnosis(),
                new GcPressureDiagnosis(),
                new NPlusOneDiagnosis(),
                new ThreadPoolStarvationDiagnosis());
    }

    private final DiagnosisContext context;
    private final List<Diagnosis> diagnoses;
    private Inspections inspections;
    private List<LeakSuspectAnalyzer.Suspect> suspects;
    private String heapUnavailableReason = "";
    /** Group ID -> report, in {@link #reportOrder()} order. */
    private Map<String, DiagnosisReport> reports;

    public Diagnostics(DiagnosisContext context) {
        this(context, defaults());
    }

    public Diagnostics(DiagnosisContext context, List<Diagnosis> diagnoses) {
        this.context = context;
        this.diagnoses = List.copyOf(diagnoses);
    }

    /**
     * Attaches heap inspections and leak suspects to this diagnostics summary.
     *
     * @param inspections initialized heap inspections suite
     * @param suspects    computed leak suspects
     */
    public synchronized Diagnostics heap(Inspections inspections,
                                         List<LeakSuspectAnalyzer.Suspect> suspects) {
        this.inspections = inspections;
        this.suspects = suspects == null ? List.of() : List.copyOf(suspects);
        this.heapUnavailableReason = "";
        this.reports = null;
        return this;
    }

    /**
     * Marks heap-based groups as unavailable with an explicit explanation of what is missing and
     * which recording option enables heap capture.
     */
    public synchronized Diagnostics heapUnavailable(String reason) {
        this.inspections = null;
        this.suspects = null;
        this.heapUnavailableReason = reason == null ? "" : reason;
        this.reports = null;
        return this;
    }

    public DiagnosisContext context() {
        return context;
    }

    /**
     * Returns group identifiers in fixed report order.
     *
     * <p>Materializes reports via {@link #ensureRun()} first because {@link Inspections} evaluates
     * lazily against a {@code DominatorTree} that callers may subsequently close.
     */
    public synchronized List<String> reportOrder() {
        ensureRun();
        return new ArrayList<>(reports.keySet());
    }

    /** Runs (or returns cached) reports for all groups in {@link #reportOrder()} order. */
    public synchronized List<DiagnosisReport> runAll() {
        ensureRun();
        return new ArrayList<>(reports.values());
    }

    /** Returns the report for group {@code id}, or {@code null} if no such group exists. */
    public synchronized DiagnosisReport report(String id) {
        ensureRun();
        return reports.get(id);
    }

    /** Returns the total number of conclusions across all groups. */
    public synchronized int totalConclusions() {
        ensureRun();
        int total = 0;
        for (DiagnosisReport report : reports.values()) {
            total += report.count();
        }
        return total;
    }

    /** Returns how many groups could not run due to missing snapshot data. */
    public synchronized int unavailableCount() {
        ensureRun();
        int n = 0;
        for (DiagnosisReport report : reports.values()) {
            if (!report.available()) {
                n++;
            }
        }
        return n;
    }

    /**
     * Resolves a {@code group/index} reference to its {@link Conclusion}, throwing a specific
     * {@link IllegalArgumentException} when malformed or out of bounds.
     */
    public synchronized Conclusion conclusionOf(String ref) {
        int slash = ref == null ? -1 : ref.lastIndexOf('/');
        if (slash <= 0) {
            throw new IllegalArgumentException(
                    "Conclusion reference must be formatted as group/index, got: " + ref);
        }
        String id = ref.substring(0, slash);
        int index;
        try {
            index = Integer.parseInt(ref.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Conclusion index is not an integer: " + ref);
        }
        ensureRun();
        DiagnosisReport report = reports.get(id);
        if (report == null) {
            throw new IllegalArgumentException("Unknown diagnosis group: " + id);
        }
        if (index < 0 || index >= report.conclusions().size()) {
            throw new IllegalArgumentException(id + " has only " + report.conclusions().size()
                    + " conclusions; index " + index + " is out of range");
        }
        return report.conclusions().get(index);
    }

    private void ensureRun() {
        if (reports != null) {
            return;
        }
        Map<String, DiagnosisReport> built = new LinkedHashMap<>();
        for (Diagnosis diagnosis : diagnoses) {
            built.put(diagnosis.id(), runOne(diagnosis));
        }
        built.put(LEAK_ID, leakReport());
        if (inspections != null) {
            for (InspectionReport report : inspections.runAll()) {
                built.put(report.id(), fromInspection(report));
            }
        }
        reports = built;
    }

    private DiagnosisReport runOne(Diagnosis diagnosis) {
        String reason = diagnosis.unavailableReason(context);
        if (!reason.isEmpty()) {
            return DiagnosisReport.unavailable(diagnosis, reason);
        }
        long begin = System.nanoTime();
        List<Conclusion> found = diagnosis.run(context);
        long elapsed = (System.nanoTime() - begin) / 1_000_000;
        List<Conclusion> numbered = new ArrayList<>(found.size());
        for (int i = 0; i < found.size(); i++) {
            numbered.add(found.get(i).withIndex(i));
        }
        return new DiagnosisReport(diagnosis.id(), diagnosis.title(), diagnosis.summary(),
                true, "", numbered, elapsed);
    }

    // ---------------- Heap Leak Suspects & Inspections Adaptation ----------------

    private DiagnosisReport leakReport() {
        String title = "Leak Suspects";
        String summary = "Objects retaining a large share of the live heap and their accumulation points";
        if (suspects == null) {
            return new DiagnosisReport(LEAK_ID, title, summary, false,
                    heapUnavailableReason.isEmpty()
                            ? "No heap data in this snapshot. Re-record with heap=true."
                            : heapUnavailableReason,
                    List.of(), 0);
        }
        List<Conclusion> out = new ArrayList<>(suspects.size());
        for (int i = 0; i < suspects.size(); i++) {
            LeakSuspectAnalyzer.Suspect s = suspects.get(i);
            Conclusion.Builder builder = Conclusion.builder(LEAK_ID)
                    .title(s.summary())
                    .detail("Memory primarily accumulates at " + s.accumulationDescription()
                            + ". The suspect identifies the retaining owner, while the accumulation "
                            + "point identifies the container structure holding the entries.")
                    .basis("Criterion: a single object retains at least "
                            + Evidence.formatPercent(LeakSuspectAnalyzer.DEFAULT_THRESHOLD)
                            + " of the live heap. Live memory in healthy heaps is normally spread "
                            + "across many roots; a single object retaining a large share is often "
                            + "an unbounded container (project heuristic).")
                    .confidence(Confidence.MEDIUM,
                            "Heap snapshots are exact rather than sampled, so retained size is accurate. "
                            + "However, a large retained size does not prove a leak - an intentionally "
                            + "large in-memory cache has the same shape. Verify whether these objects "
                            + "should still be live.")
                    .impact(s.retainedSize(), Conclusion.ImpactUnit.BYTES,
                            "Retained size of this suspect object (bytes freed if garbage-collected).")
                    .evidence("Suspect Object", s.description())
                    .evidence("Retained Size", Evidence.formatBytes(s.retainedSize()))
                    .percent("Share of Live Heap", s.shareOfHeap())
                    .evidence("Accumulation Point", s.accumulationDescription())
                    .verify("Inspect this object in the Heap Walker Dominator Tree view, "
                            + "or query /api/sessions/{id}/heap/leaks.");
            StringBuilder classes = new StringBuilder();
            for (LeakSuspectAnalyzer.ClassShare share : s.topClasses()) {
                if (classes.length() > 0) {
                    classes.append("; ");
                }
                classes.append(share.className()).append(' ')
                        .append(String.format(java.util.Locale.ROOT, "%,d", share.instanceCount()))
                        .append(" instances, ").append(Evidence.formatBytes(share.retainedBytes()));
            }
            if (classes.length() > 0) {
                builder.evidence("Top Classes at Accumulation Point", classes.toString());
            }
            out.add(builder.build().withIndex(i));
        }
        return new DiagnosisReport(LEAK_ID, title, summary, true, "", out, 0);
    }

    /**
     * Adapts a heap {@link InspectionReport} into uniform {@link Conclusion} records.
     *
     * <p>Note that raw object ID arrays from {@link Finding} (which may hold tens of thousands of
     * IDs) are not copied into {@code Conclusion}; instead, {@link Conclusion#verify()} provides
     * the exact Heap Walker step specification to open that object set directly.
     */
    private DiagnosisReport fromInspection(InspectionReport report) {
        if (!report.available()) {
            return new DiagnosisReport(report.id(), report.title(), report.summary(),
                    false, report.unavailableReason(), List.of(), report.elapsedMillis());
        }
        List<Conclusion> out = new ArrayList<>(report.findings().size());
        for (Finding f : report.findings()) {
            out.add(Conclusion.builder(report.id())
                    .title(f.title())
                    .detail(f.detail())
                    .basis("Preset heap inspection: " + report.summary()
                            + " Savings calculation basis: " + f.savingsBasis())
                    .confidence(Confidence.HIGH,
                            "Heap snapshots are exact rather than sampled; these objects were counted directly.")
                    .impact(f.savingsBytes(), Conclusion.ImpactUnit.BYTES, f.savingsBasis())
                    .evidence("Object Count", f.objectCount())
                    .evidence("Shallow Size", Evidence.formatBytes(f.shallowBytes()))
                    .evidence("Retained Size", Evidence.formatBytes(f.retainedBytes()))
                    .evidence("Estimated Savings", Evidence.formatBytes(f.savingsBytes()))
                    .verify("Open this object set in Heap Walker via step: " + f.walkerSpec()
                            + "; or query /api/sessions/{id}/heap/walker?steps=" + f.walkerSpec())
                    .build().withIndex(f.index()));
        }
        return new DiagnosisReport(report.id(), report.title(), report.summary(),
                true, "", out, report.elapsedMillis());
    }
}
