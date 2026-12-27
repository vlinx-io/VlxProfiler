package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.StackTree;

import java.util.ArrayList;
import java.util.List;

/**
 * Hot Spots analyzer: flattens call-tree hierarchy to rank methods, classes, or packages by
 * total or self CPU time, and constructs reverse caller trees (backtraces) for any selected hot spot.
 */
public final class HotSpotAnalyzer {

    private final MethodTable methods;
    private final StackTree stacks;

    public HotSpotAnalyzer(MethodTable methods, StackTree stacks) {
        this.methods = methods;
        this.stacks = stacks;
    }

    /**
     * Ranks hot spots in descending order of {@code options.metric()}.
     *
     * <p>Per-sample sequence stamps deduplicate recursive or same-class/same-package frames within
     * a single stack so {@code totalTime} and {@code sampleCount} are credited at most once per sample.
     *
     * @param limit maximum entries to return, or {@code <= 0} to return all entries
     * @return sorted hot spots list (ties broken by ascending key for deterministic output)
     */
    public List<HotSpot> analyze(CpuSampleCursor samples, CallTreeOptions options, int limit) {
        CallTreeBuilder.KeyMapper keys = new CallTreeBuilder.KeyMapper(methods, options.level());
        int space = keys.keySpace();
        long[] selfTime = new long[space];
        long[] totalTime = new long[space];
        long[] sampleCount = new long[space];
        int[] stamp = new int[space];
        byte[] verdict = options.methodFilter().isActive() ? options.methodFilter().resolve(methods) : null;

        int maxFrames = Math.max(1, stacks.maxDepth());
        int[] frames = new int[maxFrames];
        int[] filtered = new int[maxFrames];
        int n = samples.size();
        for (int i = 0; i < n; i++) {
            if (!options.acceptsThread(samples.threadIdAt(i))
                    || !options.acceptsState(samples.threadStateAt(i))) {
                continue;
            }
            int depth = stacks.walkInto(samples.stackIdAt(i), frames);
            if (depth <= 0) {
                continue;
            }
            if (depth > frames.length) {
                depth = frames.length;
            }
            long weight = samples.weightAt(i);
            int mark = i + 1;
            if (verdict == null) {
                // frames[0] is top-of-stack and receives selfTime
                selfTime[keys.keyOf(frames[0])] += weight;
                for (int f = 0; f < depth; f++) {
                    int k = keys.keyOf(frames[f]);
                    if (stamp[k] != mark) {
                        stamp[k] = mark;
                        totalTime[k] += weight;
                        sampleCount[k]++;
                    }
                }
            } else {
                // filtered is ordered root-to-leaf, so filtered[length - 1] is the surviving leaf frame
                int length = MethodFilter.applyToStack(verdict, frames, depth, filtered);
                if (length == 0) {
                    continue;
                }
                selfTime[keys.keyOf(filtered[length - 1])] += weight;
                for (int f = 0; f < length; f++) {
                    int k = keys.keyOf(filtered[f]);
                    if (stamp[k] != mark) {
                        stamp[k] = mark;
                        totalTime[k] += weight;
                        sampleCount[k]++;
                    }
                }
            }
        }

        List<HotSpot> result = new ArrayList<>();
        for (int k = 0; k < space; k++) {
            if (sampleCount[k] == 0) {
                continue;
            }
            result.add(new HotSpot(k, keys.labelOf(methods, k),
                    selfTime[k], totalTime[k], sampleCount[k]));
        }
        TimeMetric metric = options.metric();
        result.sort((a, b) -> {
            int cmp = Long.compare(b.time(metric), a.time(metric));
            return cmp != 0 ? cmp : Integer.compare(a.key(), b.key());
        });
        if (limit > 0 && result.size() > limit) {
            return new ArrayList<>(result.subList(0, limit));
        }
        return result;
    }

    /**
     * Builds a reverse Call Tree (backtrace) rooted at {@code key}, expanding downward through its
     * callers toward stack entry points.
     *
     * <p>Under {@link TimeMetric#SELF}, only samples where {@code key} sits at the top of the stack
     * are included; under {@link TimeMetric#TOTAL}, any sample containing {@code key} is included,
     * starting from the occurrence closest to top-of-stack so recursive inner frames are not
     * unfolded multiple times.
     */
    public CallTree backtrace(CpuSampleCursor samples, CallTreeOptions options, int key) {
        CallTreeBuilder.KeyMapper keys = new CallTreeBuilder.KeyMapper(methods, options.level());
        CallTreeBuilder.Accumulator acc = new CallTreeBuilder.Accumulator();
        boolean topOnly = options.metric() == TimeMetric.SELF;
        boolean collapse = options.collapseRecursion();
        byte[] verdict = options.methodFilter().isActive() ? options.methodFilter().resolve(methods) : null;

        int maxFrames = Math.max(1, stacks.maxDepth());
        int[] frames = new int[maxFrames];
        int[] filtered = new int[maxFrames];
        int[] keyPath = new int[maxFrames];
        int[] pathNodes = new int[maxFrames];
        int[] pathKeys = new int[maxFrames];

        int n = samples.size();
        for (int i = 0; i < n; i++) {
            if (!options.acceptsThread(samples.threadIdAt(i))
                    || !options.acceptsState(samples.threadStateAt(i))) {
                continue;
            }
            int depth = stacks.walkInto(samples.stackIdAt(i), frames);
            if (depth <= 0) {
                continue;
            }
            if (depth > frames.length) {
                depth = frames.length;
            }
            if (verdict != null) {
                // Reverse filtered (root-to-leaf) back into leaf-to-root order expected below
                int length = MethodFilter.applyToStack(verdict, frames, depth, filtered);
                if (length == 0) {
                    continue;
                }
                for (int f = 0; f < length; f++) {
                    frames[f] = filtered[length - 1 - f];
                }
                depth = length;
            }
            int at = -1;
            if (topOnly) {
                if (keys.keyOf(frames[0]) == key) {
                    at = 0;
                }
            } else {
                for (int f = 0; f < depth; f++) {
                    if (keys.keyOf(frames[f]) == key) {
                        at = f;
                        break;
                    }
                }
            }
            if (at < 0) {
                continue;
            }
            // frames is leaf-to-root, which matches root-to-leaf direction of the reverse caller tree
            int len = depth - at;
            for (int f = 0; f < len; f++) {
                keyPath[f] = keys.keyOf(frames[at + f]);
            }
            CallTreeBuilder.addPath(acc, keyPath, len, samples.weightAt(i), i + 1,
                    collapse, pathNodes, pathKeys);
        }
        return acc.finish(methods, options.level(), keys.labelTable());
    }
}
