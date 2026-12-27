package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static io.vlinx.profiler.snapshot.TestSnapshotFactory.MS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlameGraphBuilderTest {

    @TempDir
    Path dir;

    private CallTree fullTree() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(dir.resolve("cpu.vlxsnap"));
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            return CallTreeBuilder.build(reader, CallTreeOptions.defaults());
        }
    }

    private static int[] rectOfNode(CallTree tree, FlameGraph graph) {
        int[] map = new int[tree.nodeCount()];
        java.util.Arrays.fill(map, -1);
        for (int i = 0; i < graph.rectCount(); i++) {
            map[graph.nodeOf(i)] = i;
        }
        return map;
    }

    @Test
    void assignsOneRectanglePerNodeWithTotalWidthEqualToTotalTime() throws Exception {
        CallTree tree = fullTree();
        FlameGraph graph = FlameGraphBuilder.build(tree);
        assertEquals(tree.nodeCount(), graph.rectCount());
        assertEquals(105 * MS, graph.totalWidth());
        assertEquals(105 * MS, graph.widthOf(0), "single root spans full width");
        assertEquals(0, graph.startOf(0));
        assertEquals(0, graph.depthOf(0));
        assertEquals(4, graph.maxDepth(), "main/handle/query/read spans 4 levels");
        assertEquals("com.example.App.main()", graph.labelOf(0));
    }

    @Test
    void enclosesChildRectanglesWithinParentInterval() throws Exception {
        CallTree tree = fullTree();
        tree.sortChildren(TimeMetric.TOTAL);
        FlameGraph graph = FlameGraphBuilder.build(tree);
        int[] rect = rectOfNode(tree, graph);

        for (int i = 0; i < graph.rectCount(); i++) {
            int node = graph.nodeOf(i);
            int parent = tree.parentOf(node);
            if (parent < 0) {
                continue;
            }
            int p = rect[parent];
            assertTrue(graph.startOf(i) >= graph.startOf(p),
                    "child left edge must not precede parent left edge");
            assertTrue(graph.startOf(i) + graph.widthOf(i) <= graph.startOf(p) + graph.widthOf(p),
                    "child right edge must not exceed parent right edge");
            assertEquals(graph.depthOf(p) + 1, graph.depthOf(i), "child depth is parent depth + 1");
        }
    }

    @Test
    void placesSiblingRectanglesWithoutOverlap() throws Exception {
        CallTree tree = fullTree();
        tree.sortChildren(TimeMetric.TOTAL);
        FlameGraph graph = FlameGraphBuilder.build(tree);
        int[] rect = rectOfNode(tree, graph);

        for (int n = 0; n < tree.nodeCount(); n++) {
            long cursor = -1;
            for (int c = tree.firstChildOf(n); c >= 0; c = tree.nextSiblingOf(c)) {
                int i = rect[c];
                assertTrue(graph.startOf(i) >= cursor, "siblings must not overlap");
                cursor = graph.startOf(i) + graph.widthOf(i);
            }
        }
        // Verify sorting by TOTAL places wider siblings on the left
        int handle = tree.firstChildOf(tree.roots()[0]);
        int first = rect[tree.firstChildOf(handle)];
        int second = rect[tree.nextSiblingOf(tree.firstChildOf(handle))];
        assertEquals(80 * MS, graph.widthOf(first));
        assertEquals(20 * MS, graph.widthOf(second));
        assertTrue(graph.startOf(first) < graph.startOf(second));
    }

    @Test
    void ordersRectanglesInBreadthFirstLevelOrder() throws Exception {
        CallTree tree = fullTree();
        FlameGraph graph = FlameGraphBuilder.build(tree);
        for (int i = 1; i < graph.rectCount(); i++) {
            assertTrue(graph.depthOf(i) >= graph.depthOf(i - 1), "depths must be non-decreasing");
        }
    }

    @Test
    void selfMetricWidthEqualsSubtreeSelfTimeSum() throws Exception {
        CallTree tree = fullTree();
        FlameGraph byTotal = FlameGraphBuilder.build(tree, TimeMetric.TOTAL);
        FlameGraph bySelf = FlameGraphBuilder.build(tree, TimeMetric.SELF);
        // In CallTree, totalTime equals subtree selfTime sum, so both metrics match per rectangle
        assertEquals(byTotal.rectCount(), bySelf.rectCount());
        for (int i = 0; i < byTotal.rectCount(); i++) {
            assertEquals(byTotal.widthOf(i), bySelf.widthOf(i));
            assertEquals(byTotal.startOf(i), bySelf.startOf(i));
        }
        assertEquals(105 * MS, bySelf.totalWidth());
    }

    @Test
    void laysOutMultipleRootsSideBySide() throws Exception {
        Path file = dir.resolve("two-roots.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            int a = w.internMethod("com/example/A", "a", "()V", "A.java", 0);
            int b = w.internMethod("com/example/B", "b", "()V", "B.java", 0);
            w.addThread("main", "main", 1, 0, 0);
            int s1 = w.internStack(new int[]{a}, null);
            int s2 = w.internStack(new int[]{b}, null);
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                cpu.add(MS, 0, s1, VlxFormat.THREAD_STATE_RUNNABLE, 30 * MS);
                cpu.add(2 * MS, 0, s2, VlxFormat.THREAD_STATE_RUNNABLE, 70 * MS);
            }
        }
        CallTree tree;
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            tree = CallTreeBuilder.build(reader, CallTreeOptions.defaults());
        }
        assertEquals(2, tree.roots().length);

        FlameGraph graph = FlameGraphBuilder.build(tree);
        assertEquals(2, graph.rectCount());
        assertEquals(0, graph.startOf(0));
        assertEquals(30 * MS, graph.widthOf(0));
        assertEquals(30 * MS, graph.startOf(1), "second root starts immediately after first root");
        assertEquals(70 * MS, graph.widthOf(1));
        assertEquals(100 * MS, graph.totalWidth());
        assertEquals(1, graph.maxDepth());
    }

    @Test
    void emptyTreeProducesEmptyFlameGraph() throws Exception {
        Path file = TestSnapshotFactory.writeCpuSnapshot(dir.resolve("empty.vlxsnap"));
        CallTree tree;
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            tree = CallTreeBuilder.build(reader, CallTreeOptions.defaults().threads(999));
        }
        FlameGraph graph = FlameGraphBuilder.build(tree);
        assertEquals(0, graph.rectCount());
        assertEquals(0, graph.totalWidth());
        assertEquals(0, graph.maxDepth());
    }

    /** Guards against StackOverflowError on 10,000+ frame deep call stacks. */
    @Test
    void handlesTwelveThousandFrameDeepStackWithoutOverflow() throws Exception {
        int depth = 12000;
        Path file = dir.resolve("deep.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.addThread("main", "main", 1, 0, 0);
            int[] frames = new int[depth];
            for (int i = 0; i < depth; i++) {
                // internStack expects frames ordered leaf-to-root, so f0 sits at stack bottom
                frames[depth - 1 - i] = w.internMethod("com/example/Deep", "f" + i, "()V", null, 0);
            }
            int s = w.internStack(frames, null);
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                cpu.add(MS, 0, s, VlxFormat.THREAD_STATE_RUNNABLE, 8 * MS);
            }
        }
        CallTree tree;
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            tree = CallTreeBuilder.build(reader, CallTreeOptions.defaults());
        }
        assertEquals(depth, tree.nodeCount());

        FlameGraph graph = FlameGraphBuilder.build(tree);
        assertEquals(depth, graph.rectCount());
        assertEquals(depth, graph.maxDepth());
        assertEquals(8 * MS, graph.totalWidth());
        for (int i = 0; i < graph.rectCount(); i++) {
            assertEquals(0, graph.startOf(i), "single chain starts at 0 on every depth row");
            assertEquals(8 * MS, graph.widthOf(i));
        }
    }
}
