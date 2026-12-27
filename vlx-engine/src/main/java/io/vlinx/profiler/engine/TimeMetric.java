package io.vlinx.profiler.engine;

/**
 * Time accounting metric for CPU profiling views.
 *
 * <p>{@link #SELF} identifies where execution actually spends time (leaf frames), whereas
 * {@link #TOTAL} measures cumulative time along a call path including all callees.
 */
public enum TimeMetric {
    /** Self (inherent) time: counts only time spent at the leaf frame itself. */
    SELF,
    /** Total (cumulative) time: includes self time plus all called descendant frames. */
    TOTAL
}
