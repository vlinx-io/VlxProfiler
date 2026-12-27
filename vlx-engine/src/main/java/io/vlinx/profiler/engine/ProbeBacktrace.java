package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.ProbeEventCursor;
import io.vlinx.profiler.snapshot.StackTree;

/**
 * Reverse call tree (backtrace) for a single probe payload: identifies every code path issuing a
 * given SQL query or probe operation.
 *
 * <p>Expanding a row in {@link ProbeHotSpots} displays only the single slowest event's call stack.
 * When the same query is issued from multiple call sites (for example, a list endpoint, an export
 * job, and a cache-miss fallback), a single sample stack hides the other callers. Merging every
 * matching event's call stack from leaf to root exposes all calling paths along with their
 * respective invocation counts and durations.
 *
 * <p>Follows the same inverted-tree algorithm as {@link HotSpotAnalyzer#backtrace}, weighting each
 * path by the probe event's measured duration instead of a CPU sample weight.
 */
public final class ProbeBacktrace {

    private ProbeBacktrace() {
    }

    /**
     * Aggregated probe backtrace result.
     *
     * @param tree         inverted call tree rooted at the leaf frame that triggered the probe
     * @param eventCount   number of matching probe events
     * @param totalNanos   sum of durations across all matching probe events
     * @param noStackCount matching events recorded without a call stack (e.g. {@code probestack=0}),
     *                     reported explicitly so users can reconcile tree totals with group totals
     */
    public record Result(CallTree tree, long eventCount, long totalNanos, long noStackCount) {
    }

    /**
     * Aggregates matching probe events into a method-level backtrace tree.
     *
     * @param probe   probe ID filter, or {@code -1} for all probes
     * @param split   split context (endpoint) filter, or {@code ""} for all splits
     * @param payload exact probe payload string to match
     */
    public static Result build(ProbeEventCursor events, MethodTable methods, StackTree stacks,
                               int probe, String split, String payload) {
        CallTreeBuilder.KeyMapper keys = new CallTreeBuilder.KeyMapper(methods,
                AggregationLevel.METHOD);
        CallTreeBuilder.Accumulator acc = new CallTreeBuilder.Accumulator();

        int maxFrames = Math.max(1, stacks.maxDepth());
        int[] frames = new int[maxFrames];
        int[] keyPath = new int[maxFrames];
        int[] pathNodes = new int[maxFrames];
        int[] pathKeys = new int[maxFrames];

        boolean filterSplit = !split.isEmpty();
        long eventCount = 0;
        long totalNanos = 0;
        long noStack = 0;

        int n = events.count();
        for (int i = 0; i < n; i++) {
            if (probe >= 0 && events.probeIdAt(i) != probe) {
                continue;
            }
            if (filterSplit && !split.equals(events.splitAt(i))) {
                continue;
            }
            if (!payload.equals(events.payloadAt(i))) {
                continue;
            }
            eventCount++;
            long duration = events.durationAt(i);
            totalNanos += duration;

            if (!events.hasStackAt(i)) {
                noStack++;
                continue;
            }
            int depth = stacks.walkInto(events.stackIdAt(i), frames);
            if (depth <= 0) {
                noStack++;
                continue;
            }
            if (depth > frames.length) {
                depth = frames.length;
            }
            // frames is already top-to-bottom, matching the root-to-leaf order of a backtrace tree.
            // Keep recursion uncollapsed so distinct wrapper layers remain visible.
            for (int f = 0; f < depth; f++) {
                keyPath[f] = keys.keyOf(frames[f]);
            }
            CallTreeBuilder.addPath(acc, keyPath, depth, duration, i + 1, false,
                    pathNodes, pathKeys);
        }

        CallTree tree = acc.finish(methods, AggregationLevel.METHOD, keys.labelTable());
        tree.sortChildren(TimeMetric.TOTAL);
        return new Result(tree, eventCount, totalNanos, noStack);
    }
}
