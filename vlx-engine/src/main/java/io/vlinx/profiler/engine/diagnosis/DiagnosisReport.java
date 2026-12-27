package io.vlinx.profiler.engine.diagnosis;

import java.util.List;

/**
 * Execution report produced by a single {@link Diagnosis} group.
 *
 * <p>{@link #available} serves the same purpose as in heap inspection reports: each analyzer
 * depends on optional instrumentation data. When that data was not recorded, {@code available} is
 * {@code false} and {@link #unavailableReason} explains how to enable it rather than silently
 * reporting zero conclusions (which would misrepresent missing data as a clean result).
 *
 * @param id                short group identifier (also the prefix of conclusion references)
 * @param title             display name of the analyzer
 * @param summary           one-line description of what this analyzer detects
 * @param available         whether required data was present in the snapshot
 * @param unavailableReason explanation when {@code !available}; empty string when available
 * @param conclusions       ordered, sequentially indexed conclusions
 * @param elapsedMillis     analyzer execution time in milliseconds
 */
public record DiagnosisReport(String id, String title, String summary,
                              boolean available, String unavailableReason,
                              List<Conclusion> conclusions, long elapsedMillis) {

    public DiagnosisReport {
        conclusions = List.copyOf(conclusions);
    }

    public static DiagnosisReport unavailable(Diagnosis diagnosis, String reason) {
        return new DiagnosisReport(diagnosis.id(), diagnosis.title(), diagnosis.summary(),
                false, reason, List.of(), 0);
    }

    public int count() {
        return conclusions.size();
    }
}
