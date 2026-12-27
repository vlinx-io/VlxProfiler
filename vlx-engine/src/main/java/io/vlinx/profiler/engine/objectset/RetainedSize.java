package io.vlinx.profiler.engine.objectset;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.snapshot.HeapGraph;

import java.util.function.IntConsumer;

/**
 * Computes the combined retained size of an object set: total bytes freed if every object in the
 * set became unreachable simultaneously.
 *
 * <h2>Why Simple Summation Is Wrong</h2>
 *
 * <p>Whenever one member of the set dominates another (for example, an {@code ArrayList} and its
 * backing {@code elementData} array), summing their individual retained sizes counts the inner
 * subtree twice and can even exceed total heap size. Accurate set retained size sums only those
 * members that have no dominator ancestor also present in the set.
 *
 * <p>Shared by both {@link HeapWalker} and {@code Inspections}.
 */
public final class RetainedSize {

    /**
     * Minimal object set abstraction for retained-size calculation.
     *
     * <p>Method signatures match {@link ObjectSet} directly so {@link ObjectSet} implements this
     * interface with zero adapter overhead, while inspection findings wrap sorted {@code int[]} IDs.
     */
    public interface Set {
        long cardinality();

        boolean contains(int objectId);

        void forEach(IntConsumer visitor);
    }

    /**
     * Threshold below which ancestor-climbing per member is faster than a full top-down tree walk.
     *
     * <p>Climbing ancestors takes {@code O(|S| * depth)} vs {@code O(reachableObjects)} for a full
     * dominator tree traversal. Capping at 1,024 avoids quadratic behavior on deep linked chains
     * while making small selections nearly instantaneous on multi-tens-of-millions-object heaps.
     */
    private static final int SMALL_SET = 1024;

    private RetainedSize() {
    }

    public static long of(HeapGraph graph, DominatorTree dominators, Set set) {
        if (set.cardinality() == 0) {
            return 0;
        }
        if (set.cardinality() <= SMALL_SET) {
            return bySearchingAncestors(dominators, set);
        }
        return byWalkingTree(graph, dominators, set);
    }

    /** Climbs immediate dominators for each member, skipping members already covered by an ancestor in {@code set}. */
    private static long bySearchingAncestors(DominatorTree dominators, Set set) {
        long[] total = {0};
        set.forEach(oid -> {
            if (!dominators.isReachable(oid)) {
                return;
            }
            int parent = dominators.idomOf(oid);
            while (parent >= 0) {
                if (set.contains(parent)) {
                    return;
                }
                parent = dominators.idomOf(parent);
            }
            total[0] += dominators.retainedSize(oid);
        });
        return total[0];
    }

    /**
     * Walks the dominator tree top-down, summing shallow sizes of every node that is in {@code set}
     * or has an ancestor in {@code set} (encoding the ancestor-hit flag in the stack entry sign bit).
     */
    private static long byWalkingTree(HeapGraph graph, DominatorTree dominators, Set set) {
        long total = 0;
        int[] stack = new int[64];
        int sp = 0;
        int superRoot = dominators.superRootIndex();
        for (int i = dominators.childRangeStart(superRoot); i < dominators.childRangeEnd(superRoot); i++) {
            stack = push(stack, sp++, dominators.childAt(i));
        }
        while (sp > 0) {
            int packed = stack[--sp];
            boolean ancestorHit = packed < 0;
            int node = ancestorHit ? -packed - 1 : packed;
            boolean hit = ancestorHit || set.contains(node);
            if (hit) {
                total += graph.shallowSizeOf(node);
            }
            for (int i = dominators.childRangeStart(node); i < dominators.childRangeEnd(node); i++) {
                int child = dominators.childAt(i);
                stack = push(stack, sp++, hit ? -child - 1 : child);
            }
        }
        return total;
    }

    private static int[] push(int[] stack, int index, int value) {
        int[] target = stack;
        if (index >= target.length) {
            int[] bigger = new int[target.length * 2];
            System.arraycopy(target, 0, bigger, 0, target.length);
            target = bigger;
        }
        target[index] = value;
        return target;
    }
}
