package io.vlinx.profiler.engine.diagnosis;

import java.util.List;

/**
 * A diagnostic analyzer that inspects a snapshot for a specific class of performance issue and
 * produces actionable {@link Conclusion} items.
 *
 * <h2>Division of Responsibility with Profiling Views</h2>
 *
 * <p>Monitors, GC, Probes, and Thread Dumps views answer "what does the raw data look like",
 * assuming the user already knows which view to open and which patterns indicate trouble. A
 * {@code Diagnosis} works in reverse: it surfaces noteworthy patterns automatically and attaches
 * a {@link Conclusion#verify() verification pointer} so the user can drill into the underlying
 * view.
 *
 * <h2>Implementation Contract</h2>
 *
 * <p>First, output must be <b>deterministic</b>: running twice on the same snapshot must yield the
 * exact same conclusion count, ordering, and numbers. Indices appear in URLs, so sort comparators
 * must include deterministic tie-breakers rather than relying on {@code HashMap} iteration order.
 *
 * <p>Second, <b>prefer silence or explicit unavailability over false positives</b>. When required
 * instrumentation data is missing, explain what is missing and which recording option enables it
 * in {@link #unavailableReason(DiagnosisContext)} rather than returning zero conclusions (which
 * falsely implies a clean bill of health). When a suspicious pattern appears in sparse samples,
 * report it with {@link Confidence#LOW} and state why.
 *
 * <p>Third, keep phrasing measured and factual — describe the observed evidence ("SQL executed 50
 * times in one request, which looks like N+1") rather than making sweeping claims about intent.
 */
public interface Diagnosis {

    /** Short lowercase hyphenated identifier used in REST paths and conclusion references. */
    String id();

    /** Human-readable analyzer name. */
    String title();

    /** One-line description of what this analyzer detects. */
    String summary();

    /**
     * Returns an explanation if this snapshot lacks the data required to run this analyzer, or an
     * empty string if it can run.
     *
     * <p>The message must specify <b>what data is missing and which agent/recording option to add
     * when re-recording</b>, rather than a generic "insufficient data".
     */
    default String unavailableReason(DiagnosisContext context) {
        return "";
    }

    /**
     * Executes this diagnosis against {@code context}.
     *
     * <p>Returned conclusions do not need pre-assigned indices ({@link Diagnostics} numbers them
     * sequentially), but <b>must already be sorted</b> in priority order.
     */
    List<Conclusion> run(DiagnosisContext context);
}
