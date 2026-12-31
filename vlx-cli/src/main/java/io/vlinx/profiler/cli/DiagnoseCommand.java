package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.DominatorTreeCache;
import io.vlinx.profiler.engine.LeakSuspectAnalyzer;
import io.vlinx.profiler.engine.RetainedOptions;
import io.vlinx.profiler.engine.diagnosis.Conclusion;
import io.vlinx.profiler.engine.diagnosis.DiagnosisContext;
import io.vlinx.profiler.engine.diagnosis.DiagnosisOptions;
import io.vlinx.profiler.engine.diagnosis.DiagnosisReport;
import io.vlinx.profiler.engine.diagnosis.Diagnostics;
import io.vlinx.profiler.engine.diagnosis.Evidence;
import io.vlinx.profiler.engine.inspection.InspectionContext;
import io.vlinx.profiler.engine.inspection.InspectionOptions;
import io.vlinx.profiler.engine.inspection.Inspections;
import io.vlinx.profiler.engine.objectset.RefEdgeCodec;
import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Automated snapshot diagnostics: runs every rule-based analyzer that can produce actionable conclusions.
 *
 * <p>Unlike {@code vlx hotspots} or {@code vlx heap}, which display raw tables for manual inspection,
 * this command directly reports conclusions together with their criteria, supporting evidence, and
 * confidence level so an engineer can independently verify every finding.
 *
 * <p>The CLI path runs the exact same analyzers and threshold definitions as the server endpoint
 * {@code /api/sessions/{session}/diagnostics}, so both sides must produce identical numbers.
 *
 * <p>Heap diagnostics (Leak Suspects and Heap Inspections) are skipped by default because computing
 * the Dominator Tree on tens of millions of objects can take several minutes. Pass {@code --heap}
 * to include them.
 */
final class DiagnoseCommand {

    private DiagnoseCommand() {
    }

    static void run(String[] args) throws Exception {
        if (VlxCli.flag(args, "-h") || VlxCli.flag(args, "--help")) {
            printUsage();
            return;
        }

        DiagnosisOptions options;
        try {
            options = DiagnosisOptions.defaults().withAll(VlxCli.option(args, "--set", ""));
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(1);
            return;
        }

        if (VlxCli.flag(args, "--thresholds")) {
            printThresholds(options);
            return;
        }

        String path = VlxCli.positional(args, "--set");
        if (path == null) {
            System.err.println("Missing snapshot file");
            printUsage();
            System.exit(1);
            return;
        }
        Path snapshot = Path.of(path).toAbsolutePath();
        if (!Files.isReadable(snapshot)) {
            System.err.println("Cannot read snapshot file: " + snapshot);
            System.exit(2);
            return;
        }

        boolean withHeap = VlxCli.flag(args, "--heap");
        boolean quiet = VlxCli.flag(args, "--quiet");

        try (SnapshotReader reader = SnapshotReader.open(snapshot)) {
            DiagnosisContext context = DiagnosisContext.of(reader, 0, options);
            Diagnostics diagnostics = new Diagnostics(context);

            System.out.println("Snapshot  " + snapshot);
            System.out.println("Duration  " + Evidence.formatNanos(context.durationNanos()));
            System.out.println();

            attachHeap(diagnostics, reader, snapshot, withHeap);

            List<DiagnosisReport> reports = diagnostics.runAll();
            for (DiagnosisReport report : reports) {
                printReport(report, quiet);
            }

            System.out.println();
            System.out.printf("Total: %d conclusions, %d diagnostic groups skipped due to missing data.%n",
                    diagnostics.totalConclusions(), diagnostics.unavailableCount());
            System.out.println("Thresholds can be overridden with: vprof diagnose <snapshot> --set key=value,key=value "
                    + "(run --thresholds to inspect keys and rationales).");
        }
    }

    /**
     * Attach heap analyzers (Leak Suspects and Heap Inspections) or record why they were skipped.
     *
     * <p>The three unavailable states -- not requested, no heap section in snapshot, and failure
     * during analysis -- are reported distinctly rather than silently appearing as "no issues found".
     */
    private static void attachHeap(Diagnostics diagnostics, SnapshotReader reader,
                                   Path snapshot, boolean withHeap) {
        if (!withHeap) {
            diagnostics.heapUnavailable("Heap analysis was not requested. Leak Suspects and Heap Inspections "
                    + "require computing the Dominator Tree, which can take minutes on large heaps. "
                    + "Pass --heap to enable.");
            return;
        }
        if (!reader.hasSection(VlxFormat.SECTION_HEAP_OBJECTS)) {
            diagnostics.heapUnavailable("No heap data in this snapshot. Re-record with heap=true.");
            return;
        }
        try {
            HeapGraph graph = reader.heapGraph();
            if (graph == null || graph.objectCount() == 0) {
                diagnostics.heapUnavailable("No heap data in this snapshot. Re-record with heap=true.");
                return;
            }
            System.out.println("Computing Dominator Tree (this may take a while on large heaps)...");
            RetainedOptions retained = RetainedOptions.STRONG_ONLY;
            // Use the disk-backed DominatorTree cache so repeated runs on the same snapshot reuse it.
            // It holds temporary files and page-cache budget, so close it via try-with-resources.
            try (DominatorTree dominators = DominatorTreeCache.open(graph, snapshot,
                    StorageMode.AUTO, retained)) {
                List<LeakSuspectAnalyzer.Suspect> suspects =
                        new LeakSuspectAnalyzer(graph, dominators).analyze();
                Inspections inspections = new Inspections(new InspectionContext(graph, dominators,
                        RefEdgeCodec.detect(graph), InspectionOptions.defaults(),
                        reader.heapPrimitives()));
                diagnostics.heap(inspections, suspects);
                // Materialize results before closing the DominatorTree because Inspections is lazy.
                diagnostics.runAll();
            }
        } catch (Exception e) {
            diagnostics.heapUnavailable("Heap analysis failed: " + e);
        }
    }

    private static void printReport(DiagnosisReport report, boolean quiet) {
        if (!report.available()) {
            System.out.println(report.title() + " (" + report.id() + ")");
            System.out.println("  Skipped: " + report.unavailableReason());
            System.out.println();
            return;
        }
        if (report.conclusions().isEmpty()) {
            System.out.println(report.title() + " (" + report.id() + "): no notable findings.");
            System.out.println();
            return;
        }
        System.out.println(report.title() + " (" + report.id() + ")");
        for (Conclusion c : report.conclusions()) {
            // Keep this summary line format stable; integration checks reconcile CLI output against it.
            System.out.printf("  Conclusion %s  Impact %s  Confidence %s%n",
                    c.ref(), c.impactUnit().format(c.impact()), c.confidence().label());
            System.out.println("    " + c.title());
            if (quiet) {
                continue;
            }
            System.out.println("    Detail      " + c.detail());
            System.out.println("    Basis       " + c.basis());
            System.out.println("    Confidence  " + c.confidenceReason());
            System.out.println("    Impact      " + c.impactBasis());
            for (Evidence e : c.evidence()) {
                System.out.printf("    Evidence    %s: %s%n", e.label(), e.value());
            }
            if (!c.verify().isEmpty()) {
                System.out.println("    Verify      " + c.verify());
            }
        }
        System.out.println();
    }

    private static void printThresholds(DiagnosisOptions options) {
        System.out.println("Diagnostic thresholds and the rationale behind each default.");
        System.out.println();
        for (DiagnosisOptions.Threshold t : options.thresholds()) {
            System.out.println(t.key() + " = " + DiagnosisOptions.format(t.value()));
            System.out.println("    " + t.label());
            System.out.println("    Rationale: " + t.basis());
            System.out.println();
        }
        System.out.println("Override example: vprof diagnose <snapshot> --set gc.maxPauseShare=0.03,lock.minEvents=50");
    }

    private static void printUsage() {
        System.out.println("""
                Run automated diagnostics on a snapshot and report findings with evidence.

                Usage: vprof diagnose <snapshot> [options]

                Options
                  --heap                 Include heap analysis (Leak Suspects and Heap Inspections); slower on large heaps
                  --set k=v,k=v          Override diagnostic thresholds
                  --thresholds           List all thresholds and their rationales without analyzing a snapshot
                  --quiet                Print a one-line summary per conclusion without basis or evidence details

                Analyzers
                  lock-contention        Monitor contention hot spots ranked by blocked thread time
                  gc-pressure            GC pause share, max single pause, and heap occupancy pressure
                  n-plus-one             Repeated identical SQL executions within a single request trace
                  pool-starvation        Saturated worker thread pools making no progress
                  leak-suspects          Dominator-based memory leak suspects (requires --heap)
                  heap inspections       Large arrays, sparse arrays, and four other heap checks (requires --heap)

                Every conclusion includes its threshold basis, confidence level, and raw snapshot evidence
                so findings can be independently verified.

                Examples
                  vprof diagnose app.vlxsnap
                  vprof diagnose app.vlxsnap --heap
                  vprof diagnose app.vlxsnap --set nplusone.minRepeats=10
                  vprof diagnose app.vlxsnap --thresholds
                """);
    }
}
