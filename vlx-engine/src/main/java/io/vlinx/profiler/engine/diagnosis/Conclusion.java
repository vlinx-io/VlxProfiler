package io.vlinx.profiler.engine.diagnosis;

import java.util.List;

/**
 * A single diagnostic conclusion identified by a {@link Diagnosis} analyzer in a snapshot.
 *
 * <h2>Why Not Reuse Heap Inspection {@code Finding}</h2>
 *
 * <p>Three of the four core metrics in {@link io.vlinx.profiler.engine.inspection.Finding} are
 * heap-specific: {@code objectIds}, {@code savingsBytes}, and {@code retainedBytes}. Timeline
 * diagnoses (lock contention, GC pressure, N+1 queries, and thread pool starvation) do not point
 * to heap object IDs or byte savings — their cost is measured in <b>time</b> or <b>stalled worker
 * occurrences</b>. Forcing them into {@code Finding} would zero out those fields, break sorting,
 * and present misleading zero-byte savings.
 *
 * <p>Instead, {@code Conclusion} defines a general diagnostic record while preserving every rule
 * established by {@code Finding}:
 *
 * <ol>
 *   <li><b>Plain summary</b> ({@link #title}): states what was observed;
 *   <li><b>Quantified impact</b> ({@link #impact} + {@link #impactUnit}): enables prioritization,
 *       with its calculation rule documented in {@link #impactBasis};
 *   <li><b>Verifiable evidence</b> ({@link #evidence}): raw facts from the snapshot (which SQL,
 *       which endpoint, how many executions, how many nanoseconds) so users can verify directly;
 *   <li><b>Explicit criterion</b> ({@link #basis}): threshold values and their rationale.
 * </ol>
 *
 * <p>It adds two fields not needed by exact heap inspections:
 *
 * <ul>
 *   <li><b>Confidence</b> ({@link #confidence} + {@link #confidenceReason}): heap snapshots are
 *       complete, whereas monitor events, CPU samples, and periodic thread dumps have sampling
 *       variance. Flagging low confidence when sample counts are small avoids misleading code
 *       changes;
 *   <li><b>Verification pointer</b> ({@link #verify}): tells the user which view or endpoint to
 *       inspect next.
 * </ul>
 *
 * <p>Because conclusion indices appear in URLs (e.g. {@code lock-contention/0}), running twice on
 * the same snapshot must yield identical counts, order, and content. Tie-breakers must be
 * deterministic rather than relying on hash iteration order.
 *
 * @param diagnosisId      identifier of the reporting analyzer
 * @param index            0-based index within this analyzer's conclusions
 * @param title            one-line plain summary
 * @param detail           supporting explanation of the observed pattern
 * @param basis            criterion: threshold value and its rationale
 * @param confidence       confidence level of this conclusion
 * @param confidenceReason one-sentence explanation for the confidence level
 * @param impact           magnitude of cost, in {@link #impactUnit}
 * @param impactUnit       unit of {@link #impact}
 * @param impactBasis      one-sentence explanation of how {@link #impact} was computed
 * @param evidence         raw verifiable facts extracted from the snapshot
 * @param verify           view or API endpoint to inspect for manual verification
 */
public record Conclusion(String diagnosisId, int index, String title, String detail,
                         String basis, Confidence confidence, String confidenceReason,
                         long impact, ImpactUnit impactUnit, String impactBasis,
                         List<Evidence> evidence, String verify) {

    /** Unit of cost. Different diagnosis groups measure incommensurable units and are sorted per group. */
    public enum ImpactUnit {
        /** Time in nanoseconds. */
        NANOS,
        /** Memory in bytes. */
        BYTES,
        /** Occurrence count. */
        COUNT;

        public String format(long value) {
            return switch (this) {
                case NANOS -> Evidence.formatNanos(value);
                case BYTES -> Evidence.formatBytes(value);
                case COUNT -> value == 1 ? "1 occurrence"
                        : String.format(java.util.Locale.ROOT, "%,d occurrences", value);
            };
        }

        public String id() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public Conclusion {
        evidence = List.copyOf(evidence);
    }

    /** Returns a copy with {@code newIndex} assigned after group sorting completes. */
    public Conclusion withIndex(int newIndex) {
        return new Conclusion(diagnosisId, newIndex, title, detail, basis, confidence,
                confidenceReason, impact, impactUnit, impactBasis, evidence, verify);
    }

    /** Stable reference string for this conclusion, e.g. {@code lock-contention/0}. */
    public String ref() {
        return diagnosisId + "/" + index;
    }

    @Override
    public String toString() {
        return ref() + " " + title + " (" + impactUnit.format(impact)
                + ", " + confidence.label().toLowerCase(java.util.Locale.ROOT) + " confidence)";
    }

    /** Creates a builder to avoid positional argument mix-ups across string fields. */
    public static Builder builder(String diagnosisId) {
        return new Builder(diagnosisId);
    }

    public static final class Builder {
        private final String diagnosisId;
        private String title = "";
        private String detail = "";
        private String basis = "";
        private Confidence confidence = Confidence.MEDIUM;
        private String confidenceReason = "";
        private long impact;
        private ImpactUnit impactUnit = ImpactUnit.NANOS;
        private String impactBasis = "";
        private final java.util.List<Evidence> evidence = new java.util.ArrayList<>();
        private String verify = "";

        private Builder(String diagnosisId) {
            this.diagnosisId = diagnosisId;
        }

        public Builder title(String v) {
            this.title = v;
            return this;
        }

        public Builder detail(String v) {
            this.detail = v;
            return this;
        }

        public Builder basis(String v) {
            this.basis = v;
            return this;
        }

        public Builder confidence(Confidence level, String reason) {
            this.confidence = level;
            this.confidenceReason = reason;
            return this;
        }

        public Builder impact(long value, ImpactUnit unit, String howComputed) {
            this.impact = value;
            this.impactUnit = unit;
            this.impactBasis = howComputed;
            return this;
        }

        public Builder evidence(String label, String value) {
            this.evidence.add(Evidence.of(label, value));
            return this;
        }

        public Builder evidence(String label, long value) {
            this.evidence.add(Evidence.of(label, value));
            return this;
        }

        public Builder duration(String label, long nanos) {
            this.evidence.add(Evidence.duration(label, nanos));
            return this;
        }

        public Builder percent(String label, double ratio) {
            this.evidence.add(Evidence.percent(label, ratio));
            return this;
        }

        public Builder verify(String v) {
            this.verify = v;
            return this;
        }

        /** Initializes index to -1; {@link Diagnostics} assigns sequential indices after sorting. */
        public Conclusion build() {
            return new Conclusion(diagnosisId, -1, title, detail, basis, confidence,
                    confidenceReason, impact, impactUnit, impactBasis, evidence, verify);
        }
    }
}
