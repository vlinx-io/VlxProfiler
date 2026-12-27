package io.vlinx.profiler.engine.inspection;

import java.util.List;

/**
 * Execution report of a single heap inspection.
 *
 * <p>{@link #available} distinguishes "zero issues detected" from "required capture data is absent".
 * Some inspections rely on optional capture metadata (such as string content hashes and collection
 * sizes via {@code heap.primitives=true}); reporting zero findings when the metadata was never
 * captured would falsely suggest the heap is clean.
 *
 * @param id                short inspection identifier used in REST endpoints and selection steps
 * @param title             display name of the inspection
 * @param summary           one-sentence description of what the inspection detects
 * @param available         whether the inspection could run on this snapshot
 * @param unavailableReason reason why the inspection could not run, or empty string when available
 * @param findings          findings sorted by estimated savings descending
 * @param totalSavingsBytes sum of estimated savings across all reported findings
 * @param elapsedMillis     execution time in milliseconds
 */
public record InspectionReport(String id, String title, String summary,
                               boolean available, String unavailableReason,
                               List<Finding> findings, long totalSavingsBytes,
                               long elapsedMillis) {

    public static InspectionReport unavailable(Inspection inspection, String reason) {
        return new InspectionReport(inspection.id(), inspection.title(), inspection.summary(),
                false, reason, List.of(), 0, 0);
    }

    /** Total number of objects implicated across all findings in this report. */
    public long totalObjects() {
        long total = 0;
        for (Finding f : findings) {
            total += f.objectCount();
        }
        return total;
    }
}
