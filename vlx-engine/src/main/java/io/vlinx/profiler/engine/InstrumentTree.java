package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.InstrumentCallCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.StackTree;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Aggregates instrumentation call records into a {@link CallTree}.
 *
 * <p>Produces the exact same {@link CallTree} structure as the sampling pipeline, so the Call Tree,
 * Flame Graph, and Hot Spots views render instrumentation data without modification. Two properties
 * distinguish instrumentation from sampling:
 *
 * <ul>
 *   <li><b>Exact invocation counts.</b> Whereas {@link CallTree#sampleCountOf(int)} reports sample
 *       hits in sampling mode, here it reports exact method invocation counts.</li>
 *   <li><b>Short methods are never missed.</b> A 200 ns method rarely appears under a 10 ms
 *       sampling interval, whereas entry/exit instrumentation records every invocation.</li>
 * </ul>
 *
 * <h2>Self-Time Derivation</h2>
 *
 * <p>Each snapshot record stores a node's <b>cumulative (total) duration</b>, which already
 * includes callees. {@link CallTreeBuilder.Accumulator}, however, expects <b>self time</b> and
 * propagates it upward along the call path. Feeding cumulative durations directly would
 * double-count every level and inflate ancestor totals.
 *
 * <p>We therefore subtract first: a node's self time equals its cumulative duration minus the sum
 * of its direct children's cumulative durations on the same thread. Propagating those self times
 * upward reconstructs the original cumulative totals.
 *
 * <h2>Method Filters and Invocation Counts</h2>
 *
 * <p>{@code ignored} filter rules strip matching frames from the path. Time accounting remains
 * valid because an ignored method's self time naturally rolls into its nearest surviving caller.
 * Invocation counts require care: if the leaf frame itself is stripped, the record's invocations do
 * not belong to any surviving method in the tree, so we <b>record time only and zero out the
 * count</b>. Adding the leaf's invocations to its caller would double-count alongside the caller's
 * own invocation record.
 */
public final class InstrumentTree {

    private final MethodTable methods;
    private final StackTree stacks;

    public InstrumentTree(MethodTable methods, StackTree stacks) {
        this.methods = methods;
        this.stacks = stacks;
    }

    public static CallTree build(SnapshotReader reader, CallTreeOptions options)
            throws IOException {
        return new InstrumentTree(reader.methods(), reader.stacks())
                .build(reader.instrumentCalls(), options);
    }

    /**
     * Aggregates call records using index-based random access without mutating cursor state,
     * allowing the same cursor to be reused across multiple queries.
     */
    public CallTree build(InstrumentCallCursor calls, CallTreeOptions options) {
        CallTreeBuilder.KeyMapper keys = new CallTreeBuilder.KeyMapper(methods, options.level());
        CallTreeBuilder.Accumulator acc = new CallTreeBuilder.Accumulator();
        MethodFilter filter = options.methodFilter();
        byte[] verdict = filter.isActive() ? filter.resolve(methods) : null;

        long[] selfNanos = selfNanosOf(calls, options);

        int maxFrames = Math.max(1, stacks.maxDepth());
        int[] frames = new int[maxFrames];
        int[] filtered = new int[maxFrames];
        int[] keyPath = new int[maxFrames];
        int[] pathNodes = new int[maxFrames];
        int[] pathKeys = new int[maxFrames];

        int n = calls.size();
        for (int i = 0; i < n; i++) {
            if (!options.acceptsThread(calls.threadIdAt(i))) {
                continue;
            }
            int depth = stacks.walkInto(calls.stackIdAt(i), frames);
            if (depth <= 0) {
                continue;
            }
            if (depth > frames.length) {
                depth = frames.length;
            }
            // frames is ordered top-to-bottom; tree construction walks root-to-leaf.
            // Track whether the original leaf frame survived filtering to decide count attribution.
            int leafMethod = frames[0];
            int length;
            boolean leafSurvived;
            if (verdict == null) {
                for (int f = 0; f < depth; f++) {
                    keyPath[f] = keys.keyOf(frames[depth - 1 - f]);
                }
                length = depth;
                leafSurvived = true;
            } else {
                length = MethodFilter.applyToStack(verdict, frames, depth, filtered);
                for (int f = 0; f < length; f++) {
                    keyPath[f] = keys.keyOf(filtered[f]);
                }
                leafSurvived = length > 0 && filtered[length - 1] == leafMethod;
            }
            if (length == 0) {
                // Entire path was ignored; no surviving method can receive this time,
                // so total tree time can be lower than raw total time when ignored rules are active.
                continue;
            }
            addPath(acc, keyPath, length, selfNanos[i],
                    leafSurvived ? calls.invocationsAt(i) : 0, i + 1,
                    options.collapseRecursion(), pathNodes, pathKeys);
        }
        return acc.finish(methods, options.level(), keys.labelTable());
    }

    /**
     * Aggregates a Hot Spots list from an already constructed instrumentation {@link CallTree}.
     *
     * <p>Deriving hot spots from the call tree avoids duplicating self-time subtraction logic:
     * grouping all tree nodes by key yields each method's hot spot row.
     *
     * <p>To prevent double-counting total time under recursion (where a key appears multiple times
     * along the same root-to-leaf path and outer nodes already include inner calls), a node's total
     * time is added only when no ancestor carries the same key. Self time is disjoint across nodes
     * and can always be summed directly.
     *
     * @param limit maximum number of rows to return
     */
    public static java.util.List<HotSpot> hotSpots(CallTree tree, TimeMetric metric, int limit) {
        int n = tree.nodeCount();
        Map<Integer, long[]> byKey = new HashMap<>();
        for (int node = 0; node < n; node++) {
            int k = tree.keyOf(node);
            long[] slot = byKey.computeIfAbsent(k, key -> new long[3]);
            slot[0] += tree.selfTime(node);
            slot[2] += tree.sampleCount(node);
            if (!hasAncestorWithKey(tree, node, k)) {
                slot[1] += tree.totalTime(node);
            }
        }
        List<HotSpot> spots = new ArrayList<>(byKey.size());
        for (Map.Entry<Integer, long[]> entry : byKey.entrySet()) {
            long[] v = entry.getValue();
            spots.add(new HotSpot(entry.getKey(), labelOf(tree, entry.getKey()), v[0], v[1], v[2]));
        }
        spots.sort((a, b) -> {
            int byTime = Long.compare(b.time(metric), a.time(metric));
            // Break ties by label for deterministic ordering across repeated queries and URLs.
            return byTime != 0 ? byTime : a.label().compareTo(b.label());
        });
        return spots.size() > limit ? new ArrayList<>(spots.subList(0, limit)) : spots;
    }

    private static boolean hasAncestorWithKey(CallTree tree, int node, int key) {
        for (int p = tree.parentOf(node); p >= 0; p = tree.parentOf(p)) {
            if (tree.keyOf(p) == key) {
                return true;
            }
        }
        return false;
    }

    private static String labelOf(CallTree tree, int key) {
        for (int node = 0; node < tree.nodeCount(); node++) {
            if (tree.keyOf(node) == key) {
                return tree.label(node);
            }
        }
        return String.valueOf(key);
    }

    /**
     * Converts each record's cumulative duration into self time.
     *
     * <p>Indexes records by {@code (stackId, threadId)} in one pass and subtracts each child's
     * cumulative duration from its parent record in a second pass.
     *
     * <p>Including {@code threadId} in the key is essential because multiple threads can traverse
     * the same stack node; matching by {@code stackId} alone would subtract one thread's child
     * duration from another thread's parent and produce negative self times.
     */
    private long[] selfNanosOf(InstrumentCallCursor calls, CallTreeOptions options) {
        int n = calls.size();
        long[] self = new long[n];
        java.util.HashMap<Long, Integer> byNode = new java.util.HashMap<>(n * 2);
        for (int i = 0; i < n; i++) {
            self[i] = calls.totalNanosAt(i);
            byNode.put(key(calls.stackIdAt(i), calls.threadIdAt(i)), i);
        }
        for (int i = 0; i < n; i++) {
            // Records excluded by thread filtering must not be subtracted from their parent.
            if (!options.acceptsThread(calls.threadIdAt(i))) {
                continue;
            }
            int parentNode = stacks.parentOf(calls.stackIdAt(i));
            if (parentNode < 0) {
                continue;
            }
            Integer parent = byNode.get(key(parentNode, calls.threadIdAt(i)));
            if (parent != null) {
                self[parent] -= calls.totalNanosAt(i);
            }
        }
        // Clamp negative values to 0. A child can briefly exceed its parent if a snapshot is
        // captured mid-call after the child returned but before the parent finished its invocation.
        for (int i = 0; i < n; i++) {
            if (self[i] < 0) {
                self[i] = 0;
            }
        }
        return self;
    }

    private static long key(int stackId, int threadId) {
        return (((long) stackId) << 32) | (threadId & 0xFFFFFFFFL);
    }

    /**
     * Inserts a root-to-leaf key sequence into the tree accumulator.
     *
     * <p>Differs from {@code CallTreeBuilder.addPath} in one detail: {@code invocations} is
     * explicit and credited only to the leaf node, because every ancestor along the path has its
     * own instrumentation record reporting its exact invocation count.
     */
    private static void addPath(CallTreeBuilder.Accumulator acc, int[] keyPath, int length,
                                long selfNanos, long invocations, int stamp, boolean collapse,
                                int[] pathNodes, int[] pathKeys) {
        int node = -1;
        int pathLen = 0;
        for (int f = 0; f < length; f++) {
            int k = keyPath[f];
            if (collapse) {
                int hit = -1;
                for (int d = pathLen - 1; d >= 0; d--) {
                    if (pathKeys[d] == k) {
                        hit = d;
                        break;
                    }
                }
                if (hit >= 0) {
                    pathLen = hit + 1;
                    node = pathNodes[hit];
                    continue;
                }
            }
            node = acc.intern(node, k);
            if (acc.stamp(node, stamp)) {
                acc.addTotal(node, selfNanos, 0);
            }
            pathKeys[pathLen] = k;
            pathNodes[pathLen] = node;
            pathLen++;
        }
        if (node >= 0) {
            acc.addSelf(node, selfNanos);
            if (invocations > 0) {
                acc.addCount(node, invocations);
            }
        }
    }
}
