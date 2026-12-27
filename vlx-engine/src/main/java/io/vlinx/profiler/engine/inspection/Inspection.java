package io.vlinx.profiler.engine.inspection;

import java.util.List;

/**
 * A heap inspection that scans for a specific category of memory waste or leak pattern.
 *
 * <h2>Division of Responsibility with Heap Walker</h2>
 *
 * <p>The Heap Walker answers targeted questions ("how many instances of class X exist and who
 * references them?") once you already suspect a class. Inspections work proactively without prior
 * hypotheses: they surface common memory waste patterns automatically and hand the discovered
 * object sets directly to the Heap Walker for further drill-down via {@link Finding#walkerSpec()}.
 *
 * <h2>Implementation Contract</h2>
 *
 * <p>Results must be <b>deterministic</b>: running an inspection twice on the same snapshot must
 * produce the exact same number of findings, ordering, and object IDs. Finding indices appear in
 * shareable URLs, so tie-breaking comparators must be total and never depend on hash iteration order.
 */
public interface Inspection {

    /** Short identifier used in REST paths and selection step specs (lowercase letters and hyphens). */
    String id();

    /** Display title of this inspection. */
    String title();

    /** One-sentence description of what this inspection detects. */
    String summary();

    /**
     * Checks whether this inspection can run on the given snapshot, returning an explanation when
     * required data is missing or empty string when available.
     *
     * <p>Available by default; inspections depending on optional capture sections override this.
     */
    default String unavailableReason(InspectionContext context) {
        return "";
    }

    /**
     * Executes this inspection against the heap context.
     *
     * <p>Implementations do not need to sort findings or assign sequential indices;
     * {@link Inspections} sorts them by estimated savings and numbers them uniformly.
     */
    List<Finding> run(InspectionContext context);
}
