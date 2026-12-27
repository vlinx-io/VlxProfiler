package io.vlinx.profiler.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link CallGraphBuilder}, asserting hand-calculated edge weights and topological layers.
 */
class CallGraphBuilderTest {

    /**
     * Diamond call pattern where a shared method is invoked from two callers:
     *
     * <pre>
     *   main -+-> a -> util
     *         +-> b -> util
     * </pre>
     *
     * Four samples, all with {@code util} on top of stack: path {@code a} has 10ms + 20ms,
     * path {@code b} has 30ms + 40ms. Expected: {@code util} total = 100ms, incoming edges
     * {@code a -> util} = 30ms and {@code b -> util} = 70ms.
     */
    private static CpuFixture diamond() {
        CpuFixture f = new CpuFixture();
        int main = f.method("app.Main.main");
        int a = f.method("app.A.run");
        int b = f.method("app.B.run");
        int util = f.method("app.Util.work");
        int sa = f.stack(main, a, util);
        int sb = f.stack(main, b, util);
        f.sample(10_000_000L, 0, sa, 10_000_000L);
        f.sample(20_000_000L, 0, sa, 20_000_000L);
        f.sample(30_000_000L, 0, sb, 30_000_000L);
        f.sample(40_000_000L, 0, sb, 40_000_000L);
        return f;
    }

    private static int nodeOf(CallGraph g, String label) {
        for (int n = 0; n < g.nodeCount(); n++) {
            if (g.labelOf(n).equals(label)) {
                return n;
            }
        }
        return -1;
    }

    private static long edgeWeight(CallGraph g, String from, String to) {
        int f = nodeOf(g, from);
        int t = nodeOf(g, to);
        for (int e = 0; e < g.edgeCount(); e++) {
            if (g.edgeFrom(e) == f && g.edgeTo(e) == t) {
                return g.edgeWeight(e);
            }
        }
        return -1;
    }

    @Test
    void mergesEachMethodIntoSingleNodeWithAllIncomingAndOutgoingCalls() {
        CallTree tree = diamond().tree(CallTreeOptions.defaults().metric(TimeMetric.TOTAL));
        CallGraph g = CallGraphBuilder.build(tree, 0, ViewFilter.none());

        assertEquals(4, g.nodeCount(), "four methods produce four nodes; util appears only once");
        int util = nodeOf(g, "app.Util.work()");
        assertEquals(100_000_000L, g.totalTime(util));
        assertEquals(100_000_000L, g.selfTime(util), "util is always on top of stack");

        assertEquals(30_000_000L, edgeWeight(g, "app.A.run()", "app.Util.work()"));
        assertEquals(70_000_000L, edgeWeight(g, "app.B.run()", "app.Util.work()"));
        assertEquals(100_000_000L, g.incomingWeight(util), "sum of incoming edges equals total time");
        assertEquals(0, g.outgoingWeight(util), "util has no callees");

        int main = nodeOf(g, "app.Main.main()");
        assertEquals(100_000_000L, g.outgoingWeight(main));
        assertEquals(0, g.incomingWeight(main), "root has no incoming edges");
    }

    @Test
    void assignsLayersWithCallersAboveCallees() {
        CallTree tree = diamond().tree(CallTreeOptions.defaults().metric(TimeMetric.TOTAL));
        CallGraph g = CallGraphBuilder.build(tree, 0, ViewFilter.none());

        assertEquals(0, g.layerOf(nodeOf(g, "app.Main.main()")));
        assertEquals(1, g.layerOf(nodeOf(g, "app.A.run()")));
        assertEquals(1, g.layerOf(nodeOf(g, "app.B.run()")));
        assertEquals(2, g.layerOf(nodeOf(g, "app.Util.work()")));
        assertEquals(3, g.layerCount());

        // Within the same layer, nodes are ordered by descending total time: b (70ms) before a (30ms)
        assertEquals(0, g.orderInLayer(nodeOf(g, "app.B.run()")));
        assertEquals(1, g.orderInLayer(nodeOf(g, "app.A.run()")));
    }

    @Test
    void hidesEdgesBelowOnePercentByDefaultAndReportsCounts() {
        CpuFixture f = new CpuFixture();
        int main = f.method("app.Main.main");
        int hot = f.method("app.Hot.run");
        int cold = f.method("app.Cold.run");
        // Hot path 995ms, cold path 5ms (0.5%, below the 1% threshold)
        f.sample(10_000_000L, 0, f.stack(main, hot), 995_000_000L);
        f.sample(20_000_000L, 0, f.stack(main, cold), 5_000_000L);
        CallTree tree = f.tree(CallTreeOptions.defaults().metric(TimeMetric.TOTAL));

        CallGraph all = CallGraphBuilder.build(tree, 0, ViewFilter.none());
        assertEquals(3, all.nodeCount());
        assertEquals(2, all.edgeCount());

        CallGraph pruned = CallGraphBuilder.build(tree, CallGraphBuilder.DEFAULT_MIN_EDGE_RATIO,
                ViewFilter.none());
        assertEquals(10_000_000L, pruned.minEdgeWeight(), "threshold is 1% of total time");
        assertEquals(1, pruned.edgeCount(), "cold path edge is hidden");
        assertEquals(1, pruned.hiddenEdgeCount());
        assertEquals(5_000_000L, pruned.hiddenEdgeWeight());
        assertEquals(1, pruned.hiddenNodeCount(), "isolated node below threshold is hidden as well");
        assertEquals(-1, nodeOf(pruned, "app.Cold.run()"));
        assertEquals(1_000_000_000L, pruned.totalWeight(), "denominator remains total unfiltered time");
    }

    @Test
    void recursionDoesNotMultiplyTotalTime() {
        CpuFixture f = new CpuFixture();
        int main = f.method("app.Main.main");
        int fib = f.method("app.Fib.calc");
        // main -> fib -> fib -> fib, single 30ms sample
        f.sample(10_000_000L, 0, f.stack(main, fib, fib, fib), 30_000_000L);
        CallTree tree = f.tree(CallTreeOptions.defaults().metric(TimeMetric.TOTAL));

        CallGraph g = CallGraphBuilder.build(tree, 0, ViewFilter.none());
        int fibNode = nodeOf(g, "app.Fib.calc()");
        assertEquals(30_000_000L, g.totalTime(fibNode),
                "three recursive frames count only the outermost activation");
        assertEquals(60_000_000L, edgeWeight(g, "app.Fib.calc()", "app.Fib.calc()"),
                "self-loop accumulates the weight of both recursive inner calls");
        assertTrue(g.layerCount() >= 2, "cycles must still terminate layer assignment");
    }

    @Test
    void viewFilterSelectsNodesWithoutAlteringWeights() {
        CallTree tree = diamond().tree(CallTreeOptions.defaults().metric(TimeMetric.TOTAL));
        CallGraph g = CallGraphBuilder.build(tree, 0,
                ViewFilter.of(ViewFilter.Mode.CONTAINS, "util"));

        assertEquals(1, g.nodeCount());
        assertEquals(100_000_000L, g.totalTime(0), "view filter only controls visibility, not metrics");
        assertEquals(0, g.edgeCount(), "edges require both endpoints to remain visible");
    }

    @Test
    void handlesEmptyTree() {
        CpuFixture f = new CpuFixture();
        CallGraph g = CallGraphBuilder.build(f.tree(CallTreeOptions.defaults()));
        assertEquals(0, g.nodeCount());
        assertEquals(0, g.edgeCount());
        assertEquals(0, g.layerCount());
    }
}
