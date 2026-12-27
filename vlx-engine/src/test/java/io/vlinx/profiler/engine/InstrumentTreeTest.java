package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.InstrumentCallCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.StringPool;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests aggregation of instrumentation records into a {@link CallTree}.
 *
 * <p>The key invariant is that <b>cumulative durations must never be double-counted</b>: each
 * snapshot record reports a node's total time (including callees), whereas the call tree
 * accumulator expects self time and sums it upward along the path.
 */
class InstrumentTreeTest {

    /**
     * Builds a three-level synthetic stack tree: {@code main -> outer -> leaf} plus
     * {@code main -> other}.
     */
    private static Fixture fixture() {
        StringPool strings = new StringPool(new String[]{
                "", "Demo", "main", "()V", "Worker", "outer", "leaf", "other"});
        // Method table: 0=Demo.main 1=Worker.outer 2=Worker.leaf 3=Worker.other
        MethodTable methods = new MethodTable(strings,
                new int[]{1, 4, 4, 4},          // class name index
                new int[]{2, 5, 6, 7},          // method name index
                new int[]{3, 3, 3, 3},          // signature index
                new int[]{0, 0, 0, 0},          // source file index
                new int[]{0, 0, 0, 0});         // flags
        // Stack tree: 0=main (root), 1=main/outer, 2=main/outer/leaf, 3=main/other
        StackTree stacks = new StackTree(
                new int[]{-1, 0, 1, 0},
                new int[]{0, 1, 2, 3},
                new int[]{-1, -1, -1, -1},
                new int[]{0, 0, 0, 0});
        return new Fixture(methods, stacks);
    }

    private record Fixture(MethodTable methods, StackTree stacks) {
    }

    @Test
    void cumulativeTimeConvertedToSelfTimeWithoutDoubleCounting() {
        Fixture f = fixture();
        // main total = 100, outer = 60 (including leaf = 40), other = 30.
        // Thus main self time = 100 - 60 - 30 = 10.
        InstrumentCallCursor calls = new InstrumentCallCursor(
                new int[]{0, 1, 2, 3},
                new int[]{0, 0, 0, 0},
                new long[]{1, 5, 50, 3},
                new long[]{100, 60, 40, 30});

        CallTree tree = new InstrumentTree(f.methods(), f.stacks())
                .build(calls, CallTreeOptions.defaults());

        int root = tree.roots()[0];
        assertEquals(100, tree.totalTime(root), "Root total time should match recorded 100");
        assertEquals(10, tree.selfTime(root), "Root self time should be 10");
        assertEquals(1, tree.sampleCount(root), "main was invoked once");

        int outer = childWithLabel(tree, root, "Worker.outer");
        assertEquals(60, tree.totalTime(outer));
        assertEquals(20, tree.selfTime(outer), "outer self time should be 60 - 40 = 20");
        assertEquals(5, tree.sampleCount(outer));

        int leaf = childWithLabel(tree, outer, "Worker.leaf");
        assertEquals(40, tree.totalTime(leaf));
        assertEquals(40, tree.selfTime(leaf), "Leaf has no children, so total equals self");
        assertEquals(50, tree.sampleCount(leaf));
    }

    @Test
    void invocationCountsCreditedOnlyToLeafNode() {
        Fixture f = fixture();
        InstrumentCallCursor calls = new InstrumentCallCursor(
                new int[]{0, 1},
                new int[]{0, 0},
                new long[]{1, 1000},
                new long[]{100, 90});
        CallTree tree = new InstrumentTree(f.methods(), f.stacks())
                .build(calls, CallTreeOptions.defaults());
        int root = tree.roots()[0];
        // main has its own record reporting 1 invocation; outer's 1000 invocations must not be added to it.
        assertEquals(1, tree.sampleCount(root));
        assertEquals(1000, tree.sampleCount(childWithLabel(tree, root, "Worker.outer")));
    }

    @Test
    void subtractsChildDurationsPerThreadIndependently() {
        Fixture f = fixture();
        // Thread 0: main=100, outer=60 -> main self=40.
        // Thread 1: main=20, outer=8  -> main self=12.
        InstrumentCallCursor calls = new InstrumentCallCursor(
                new int[]{0, 1, 0, 1},
                new int[]{0, 0, 1, 1},
                new long[]{1, 2, 1, 2},
                new long[]{100, 60, 20, 8});
        CallTree tree = new InstrumentTree(f.methods(), f.stacks())
                .build(calls, CallTreeOptions.defaults());
        int root = tree.roots()[0];
        assertEquals(120, tree.totalTime(root));
        assertEquals(52, tree.selfTime(root), "Sum of per-thread self times: 40 + 12");
    }

    @Test
    void threadFilterExcludesOtherThreadsCompletely() {
        Fixture f = fixture();
        InstrumentCallCursor calls = new InstrumentCallCursor(
                new int[]{0, 1, 0, 1},
                new int[]{0, 0, 1, 1},
                new long[]{1, 2, 1, 2},
                new long[]{100, 60, 20, 8});
        CallTreeOptions options = CallTreeOptions.defaults().threads(0);
        CallTree tree = new InstrumentTree(f.methods(), f.stacks()).build(calls, options);
        int root = tree.roots()[0];
        assertEquals(100, tree.totalTime(root));
        assertEquals(40, tree.selfTime(root));
    }

    @Test
    void hotSpotsPreserveTotalInvocationCounts() {
        Fixture f = fixture();
        InstrumentCallCursor calls = new InstrumentCallCursor(
                new int[]{0, 1, 2, 3},
                new int[]{0, 0, 0, 0},
                new long[]{1, 5, 50, 3},
                new long[]{100, 60, 40, 30});
        CallTree tree = new InstrumentTree(f.methods(), f.stacks())
                .build(calls, CallTreeOptions.defaults());
        List<HotSpot> spots = InstrumentTree.hotSpots(tree, TimeMetric.SELF, 100);
        long total = 0;
        for (HotSpot spot : spots) {
            total += spot.sampleCount();
        }
        assertEquals(59, total, "Sum of hot spot invocation counts must match raw records");
        assertTrue(spots.get(0).label().startsWith("Worker.leaf"),
                "Highest self time should be leaf (40), got " + spots.get(0).label());
    }

    @Test
    void childExceedingParentCumulativeTimeClampsSelfTimeToZero() {
        Fixture f = fixture();
        // Simulates mid-call snapshot capture where child finished recording before parent.
        InstrumentCallCursor calls = new InstrumentCallCursor(
                new int[]{0, 1},
                new int[]{0, 0},
                new long[]{1, 1},
                new long[]{10, 90});
        CallTree tree = new InstrumentTree(f.methods(), f.stacks())
                .build(calls, CallTreeOptions.defaults());
        int root = tree.roots()[0];
        assertTrue(tree.selfTime(root) >= 0, "Self time must not be negative");
        assertEquals(0, tree.selfTime(root));
    }

    private static int childWithLabel(CallTree tree, int node, String label) {
        for (int c = tree.firstChildOf(node); c >= 0; c = tree.nextSiblingOf(c)) {
            if (tree.label(c).startsWith(label)) {
                return c;
            }
        }
        throw new AssertionError("Child node not found: " + label);
    }
}
