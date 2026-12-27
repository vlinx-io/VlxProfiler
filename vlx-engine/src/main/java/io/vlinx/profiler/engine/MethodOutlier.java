package io.vlinx.profiler.engine;

/**
 * Estimated single-episode residence duration distribution for a method, used in the Outliers view
 * to surface methods that are fast on average but occasionally stall.
 *
 * <p><b>Estimation semantics:</b> CPU sampling captures periodic stack snapshots rather than
 * per-invocation entry/exit timestamps. Consecutive appearances of a method on adjacent samples of
 * the same thread are grouped into a single <b>episode</b>, whose duration is the sum of sample
 * weights across that run. Consequently, every field here is a sampling-based estimate:
 *
 * <ul>
 *   <li><b>Sub-interval calls are mostly invisible:</b> a 1 us method sampled every 10 ms rarely
 *       appears, and when hit once shows a minimum duration of one sampling interval.</li>
 *   <li><b>Back-to-back calls merge:</b> tight loops calling the same method without intervening
 *       samples appear continuously on the stack and merge into one episode.</li>
 *   <li><b>Duration reflects selected thread states:</b> under default runnable-only filtering,
 *       lock and I/O wait time is excluded; switch thread state filtering to all states to inspect
 *       wall-clock stalls.</li>
 * </ul>
 *
 * <p>Despite those limits, outlier ranking excels at surfacing sporadic tail stalls that disappear
 * in aggregate Hot Spots totals, guiding follow-up inspection in the Call Tree or Call Tracer.
 *
 * @param key           aggregation key matching {@link CallTree#keyOf(int)} for the active level
 * @param episodes      number of estimated residence episodes
 * @param samples       total samples containing this method anywhere on the stack
 * @param totalNanos    sum of episode durations in nanoseconds
 * @param maxNanos      longest single episode duration in nanoseconds
 * @param minNanos      shortest single episode duration in nanoseconds (bounded below by one interval)
 * @param meanNanos     mean episode duration in nanoseconds
 * @param outlierFactor {@code (maxNanos - meanNanos) / meanNanos}: {@code 0} when all episodes have
 *                      equal duration or only one episode was observed, {@code 1} when max is 2x mean
 * @param histogram     power-of-two duration histogram where bucket {@code i} counts episodes in
 *                      {@code [2^i * interval, 2^(i+1) * interval)}
 */
public record MethodOutlier(int key, String label, long episodes, long samples,
                            long totalNanos, long maxNanos, long minNanos,
                            double meanNanos, double outlierFactor, long[] histogram) {
}
