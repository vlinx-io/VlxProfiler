package io.vlinx.profiler.engine.diagnosis;

/**
 * Statistical and data-completeness confidence of a diagnostic {@link Conclusion}.
 *
 * <p>Much of a profiler's timeline data comes from sampling or bounded recording windows, which
 * carry statistical variance. With only a handful of events, distinguishing a transient spike from
 * a steady bottleneck is unreliable; presenting an unqualified assertion risks directing someone
 * to rewrite healthy code.
 *
 * <p>Every conclusion therefore pairs a confidence level with an explicit explanation in
 * {@link Conclusion#confidenceReason()}.
 */
public enum Confidence {

    /** Sample count and data completeness are sufficient to cite the reported numbers directly. */
    HIGH("High"),

    /** Sufficient data to indicate a real pattern, though exact figures may vary across runs. */
    MEDIUM("Medium"),

    /** Sparse samples or incomplete attribution; treat as a directional hint only. */
    LOW("Low");

    private final String label;

    Confidence(String label) {
        this.label = label;
    }

    /** Human-readable display label for UI and CLI output. */
    public String label() {
        return label;
    }

    /** Lowercase identifier serialized in JSON responses. */
    public String id() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
