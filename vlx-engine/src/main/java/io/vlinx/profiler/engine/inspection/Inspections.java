package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.engine.objectset.HeapWalker;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

/**
 * Runs all registered heap inspections on a snapshot, caches their reports, and resolves findings
 * back into object sets for the Heap Walker.
 *
 * <h2>Why Results Are Cached</h2>
 *
 * <p>Finding indices appear in URLs (e.g. {@code inspection:large-arrays/0}) and must resolve to the
 * exact same object set on page refresh. Full-heap scans are expensive to repeat per request, so each
 * snapshot runs its inspections once and serves cached results thereafter.
 *
 * <h2>Integration with Heap Walker</h2>
 *
 * <p>A single finding may contain tens of thousands of objects, which cannot fit inline in a URL as
 * {@code objects:1,2,3,...}. Instead, selection chains store {@code inspection:<id>/<index>} and
 * delegate resolution back to this class via {@link HeapWalker.FindingResolver}.
 */
public final class Inspections implements HeapWalker.FindingResolver {

    /**
     * Returns the built-in suite of heap inspections.
     *
     * <p>Inspections requiring {@code heap.primitives=true} report themselves as unavailable with
     * an actionable reason when that section is absent rather than returning zero findings.
     */
    public static List<Inspection> defaults() {
        return List.of(new LargeArrayInspection(),
                new SparseArrayInspection(),
                new ThreadLocalInspection(),
                new DuplicateStringInspection(),
                new EmptyCollectionInspection(),
                new ClassLoaderLeakInspection());
    }

    private final InspectionContext context;
    private final List<Inspection> inspections;
    /** Inspection ID -> report, in registration order. */
    private Map<String, InspectionReport> reports;
    /** Inspection ID -> numbered findings list. */
    private Map<String, List<Finding>> findings;

    public Inspections(InspectionContext context) {
        this(context, defaults());
    }

    public Inspections(InspectionContext context, List<Inspection> inspections) {
        this.context = context;
        this.inspections = List.copyOf(inspections);
    }

    public InspectionContext context() {
        return context;
    }

    /** Runs all inspections if needed and returns reports sorted by availability then savings descending. */
    public synchronized List<InspectionReport> runAll() {
        ensureRun();
        List<InspectionReport> all = new ArrayList<>(reports.values());
        all.sort(Comparator.comparing(InspectionReport::available).reversed()
                .thenComparing(Comparator.comparingLong(InspectionReport::totalSavingsBytes).reversed())
                .thenComparing(InspectionReport::id));
        return all;
    }

    /** Returns the report for a specific inspection ID, or {@code null} if unknown. */
    public synchronized InspectionReport report(String id) {
        ensureRun();
        return reports.get(id);
    }

    /** Returns registered inspections in registration order. */
    public List<Inspection> registered() {
        return inspections;
    }

    private void ensureRun() {
        if (reports != null) {
            return;
        }
        Map<String, InspectionReport> builtReports = new LinkedHashMap<>();
        Map<String, List<Finding>> builtFindings = new LinkedHashMap<>();
        for (Inspection inspection : inspections) {
            String reason = inspection.unavailableReason(context);
            if (!reason.isEmpty()) {
                builtReports.put(inspection.id(), InspectionReport.unavailable(inspection, reason));
                builtFindings.put(inspection.id(), List.of());
                continue;
            }
            long begin = System.nanoTime();
            List<Finding> found = inspection.run(context);
            long elapsed = (System.nanoTime() - begin) / 1_000_000;

            List<Finding> kept = new ArrayList<>();
            for (Finding f : found) {
                if (f.savingsBytes() >= context.options().minSavingsBytes()) {
                    kept.add(f);
                }
            }
            // Deterministic ordering is mandatory because finding indices appear in shareable URLs.
            // Break ties by title so ordering never depends on hash map iteration order.
            kept.sort(Comparator.comparingLong(Finding::savingsBytes).reversed()
                    .thenComparing(Finding::title));
            if (kept.size() > context.options().maxFindings()) {
                kept = new ArrayList<>(kept.subList(0, context.options().maxFindings()));
            }
            List<Finding> numbered = new ArrayList<>(kept.size());
            long savings = 0;
            for (int i = 0; i < kept.size(); i++) {
                numbered.add(kept.get(i).withIndex(i));
                savings += kept.get(i).savingsBytes();
            }
            builtReports.put(inspection.id(), new InspectionReport(inspection.id(),
                    inspection.title(), inspection.summary(), true, "",
                    List.copyOf(numbered), savings, elapsed));
            builtFindings.put(inspection.id(), List.copyOf(numbered));
        }
        reports = builtReports;
        findings = builtFindings;
    }

    /** Returns total estimated savings in bytes across all available inspections. */
    public synchronized long totalSavingsBytes() {
        ensureRun();
        long total = 0;
        for (InspectionReport report : reports.values()) {
            total += report.totalSavingsBytes();
        }
        return total;
    }

    // ---------------- HeapWalker.FindingResolver ----------------

    @Override
    public void resolve(String arg, IntConsumer out) {
        Finding finding = findingOf(arg);
        for (int oid : finding.objectIds()) {
            out.accept(oid);
        }
    }

    @Override
    public String titleOf(String arg) {
        try {
            return findingOf(arg).title();
        } catch (IllegalArgumentException e) {
            return "Inspection " + arg;
        }
    }

    /** Resolves {@code <inspection-id>/<finding-index>} to its {@link Finding}. */
    public synchronized Finding findingOf(String arg) {
        int slash = arg == null ? -1 : arg.lastIndexOf('/');
        if (slash <= 0) {
            throw new IllegalArgumentException(
                    "Expected inspection step argument in <inspection-id>/<finding-index> format, got: " + arg);
        }
        String id = arg.substring(0, slash);
        int index;
        try {
            index = Integer.parseInt(arg.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Finding index is not an integer: " + arg);
        }
        ensureRun();
        List<Finding> list = findings.get(id);
        if (list == null) {
            throw new IllegalArgumentException("Unknown inspection: " + id);
        }
        if (index < 0 || index >= list.size()) {
            throw new IllegalArgumentException(
                    id + " has only " + list.size() + " finding(s); index out of range: " + index);
        }
        return list.get(index);
    }
}
