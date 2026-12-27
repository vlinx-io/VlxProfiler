package io.vlinx.profiler.engine;

/**
 * Single row in the Hot Spots list summarizing CPU time spent in a method, class, or package.
 *
 * <p>{@code key} follows the active {@link AggregationLevel}, matching {@link CallTree#keyOf(int)}
 * (method ID, class name string-pool index, or package index), and can be passed to
 * {@link HotSpotAnalyzer#backtrace} to build a reverse caller tree.
 *
 * @param selfTime    exclusive time when sampled on top of the stack, in nanoseconds
 * @param totalTime   inclusive time across samples containing this key anywhere on the stack, in nanoseconds
 * @param sampleCount number of samples containing this key (deduplicated per sample)
 */
public record HotSpot(int key, String label, long selfTime, long totalTime, long sampleCount) {

    /** Returns time for the requested {@link TimeMetric}. */
    public long time(TimeMetric metric) {
        return metric == TimeMetric.SELF ? selfTime : totalTime;
    }
}
