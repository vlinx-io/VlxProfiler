package io.vlinx.profiler.engine;

import java.util.Arrays;

/**
 * Immutable configuration for building a {@link CallTree}: thread/state filters, aggregation level,
 * time metric, recursion collapsing, and method-level filtering.
 *
 * <p>Every setter returns a new {@code CallTreeOptions} instance so callers can derive variants
 * (for example, narrowing a baseline tree to a single worker thread) without mutating shared
 * options.
 *
 * <p>Typical usage:
 * <pre>{@code
 * CallTreeOptions opts = CallTreeOptions.defaults()
 *         .threads(workerThreadId)
 *         .level(AggregationLevel.CLASS)
 *         .metric(TimeMetric.TOTAL);
 * }</pre>
 */
public final class CallTreeOptions {

    private static final int[] NO_FILTER = new int[0];

    /** Allowed thread IDs in sorted order; empty means accept all threads. */
    private final int[] threads;
    /** Allowed thread states in sorted order; empty means accept all states. */
    private final int[] states;
    private final AggregationLevel level;
    private final TimeMetric metric;
    private final boolean collapseRecursion;
    /** Method-level filter deciding whether each class is profiled, compacted, or ignored. */
    private final MethodFilter methodFilter;

    private CallTreeOptions(int[] threads, int[] states, AggregationLevel level,
                            TimeMetric metric, boolean collapseRecursion, MethodFilter methodFilter) {
        this.threads = threads;
        this.states = states;
        this.level = level;
        this.metric = metric;
        this.collapseRecursion = collapseRecursion;
        this.methodFilter = methodFilter;
    }

    /** Default options: no sample filtering, METHOD level, SELF metric, no recursion collapsing, no MethodFilter. */
    public static CallTreeOptions defaults() {
        return new CallTreeOptions(NO_FILTER, NO_FILTER,
                AggregationLevel.METHOD, TimeMetric.SELF, false, MethodFilter.none());
    }

    /** Retains only samples from the specified thread IDs; passing none disables thread filtering. */
    public CallTreeOptions threads(int... threadIds) {
        return new CallTreeOptions(sortedCopy(threadIds), states, level, metric, collapseRecursion, methodFilter);
    }

    /** Retains only samples with the specified {@code VlxFormat.THREAD_STATE_*} values; passing none disables state filtering. */
    public CallTreeOptions threadStates(int... threadStates) {
        return new CallTreeOptions(threads, sortedCopy(threadStates), level, metric, collapseRecursion, methodFilter);
    }

    public CallTreeOptions level(AggregationLevel newLevel) {
        return new CallTreeOptions(threads, states, newLevel, metric, collapseRecursion, methodFilter);
    }

    public CallTreeOptions metric(TimeMetric newMetric) {
        return new CallTreeOptions(threads, states, level, newMetric, collapseRecursion, methodFilter);
    }

    /** Collapses recursive cycles along a call path so {@code a -> b -> a -> b -> c} folds into {@code a -> b -> c}. */
    public CallTreeOptions collapseRecursion(boolean collapse) {
        return new CallTreeOptions(threads, states, level, metric, collapse, methodFilter);
    }

    /**
     * Applies a {@link MethodFilter} to reshape call stacks: compacted packages fold into their
     * entry method, and ignored classes are stripped with their self time credited to the caller.
     */
    public CallTreeOptions methodFilter(MethodFilter filter) {
        return new CallTreeOptions(threads, states, level, metric, collapseRecursion,
                filter == null ? MethodFilter.none() : filter);
    }

    public MethodFilter methodFilter() {
        return methodFilter;
    }

    public AggregationLevel level() {
        return level;
    }

    public TimeMetric metric() {
        return metric;
    }

    public boolean collapseRecursion() {
        return collapseRecursion;
    }

    /** Returns whether samples from {@code threadId} are included. */
    public boolean acceptsThread(int threadId) {
        return threads.length == 0 || Arrays.binarySearch(threads, threadId) >= 0;
    }

    /** Returns whether samples in {@code threadState} are included. */
    public boolean acceptsState(int threadState) {
        return states.length == 0 || Arrays.binarySearch(states, threadState) >= 0;
    }

    /** Returns whether any thread or thread-state filter is active. */
    public boolean hasFilter() {
        return threads.length > 0 || states.length > 0;
    }

    /**
     * Defensively copies and sorts filter values for fast binary search across millions of samples.
     */
    private static int[] sortedCopy(int[] values) {
        if (values == null || values.length == 0) {
            return NO_FILTER;
        }
        int[] copy = values.clone();
        Arrays.sort(copy);
        return copy;
    }

    @Override
    public String toString() {
        return "CallTreeOptions{level=" + level + ", metric=" + metric
                + ", collapseRecursion=" + collapseRecursion
                + ", threads=" + Arrays.toString(threads)
                + ", states=" + Arrays.toString(states)
                + ", methodFilter=" + methodFilter.toText() + '}';
    }
}
