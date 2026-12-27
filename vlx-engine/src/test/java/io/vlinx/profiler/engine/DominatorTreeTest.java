package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link DominatorTree} correctness against hand-calculated reference graphs
 * (see {@link TestSnapshotFactory#sampleHeap()}).
 */
class DominatorTreeTest {

    @TempDir
    Path tempDir;

    @Test
    void immediateDominatorsMatchHandCalculatedGraph() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            for (int oid = 0; oid < TestSnapshotFactory.EXPECTED_IDOM.length; oid++) {
                assertEquals(TestSnapshotFactory.EXPECTED_IDOM[oid], dom.idomOf(oid),
                        "immediate dominator of object " + oid);
            }
            assertEquals(DominatorTree.SUPER_ROOT, dom.idomOf(0), "single GC root sits under virtual super-root");
            assertEquals(0, dom.idomOf(3), "object 3 is reachable via 1 and 2, so its dominator is their LCA 0");
            assertEquals(0, dom.idomOf(6), "object 6 is reachable via 4 and 5, so its dominator is 0");
        }
    }

    @Test
    void retainedSizesMatchHandCalculatedValues() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            for (int oid = 0; oid < TestSnapshotFactory.EXPECTED_RETAINED.length; oid++) {
                assertEquals(TestSnapshotFactory.EXPECTED_RETAINED[oid], dom.retainedSize(oid),
                        "retained size of object " + oid);
            }
            // Single root's retained size must equal total shallow size of all reachable objects.
            assertEquals(4080, dom.retainedSize(0));
            assertEquals(4080, dom.totalReachableSize());
            assertEquals(8, dom.reachableCount(), "1 of 9 objects is unreachable");
        }
    }

    @Test
    void identifiesUnreachableObjects() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            assertFalse(dom.isReachable(8));
            assertEquals(DominatorTree.UNREACHABLE, dom.idomOf(8));
            assertEquals(0, dom.retainedSize(8), "unreachable objects have 0 retained size");
            assertTrue(dom.isReachable(7));
        }
    }

    @Test
    void ordersTopDominatorsAndChildrenByDescendingRetainedSize() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            assertArrayEquals(new int[]{0, 6, 7}, dom.topDominators(3),
                    "retained sizes 4080, 3072, 2048");
            assertArrayEquals(new int[]{0}, dom.topLevelObjects());
            // Children of 0 ordered by descending retained size: 6 (3072), 3 (640), 1 (288), 2 (64)
            assertArrayEquals(new int[]{6, 3, 1, 2}, dom.childrenOf(0));
            assertArrayEquals(new int[]{7}, dom.childrenOf(6));
            assertEquals(0, dom.childCountOf(7));
        }
    }

    @Test
    void handlesMultipleRootsAndReferenceCycles() throws IOException {
        /*
         * Both 0 and 1 are GC roots pointing to 2; 3 and 4 form a mutual cycle entered from 0:
         *
         *   [super-root] -> 0(10) -+-> 2(40)
         *                -> 1(20) -+
         *                   0 -> 3(80) <-> 4(160)
         *
         * Object 2 is reachable from two independent roots, so its immediate dominator is super-root.
         * Object 3 is the sole entry into the cycle, so 3 dominates 4.
         */
        TestSnapshotFactory.HeapSpec spec = new TestSnapshotFactory.HeapSpec(
                new String[]{"com/example/N"},
                new int[]{0, 0, 0, 0, 0},
                new long[]{10, 20, 40, 80, 160},
                new int[][]{{2, 3}, {2}, {}, {4}, {3}},
                new int[]{0, 1});
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("multi.vlxsnap"), spec);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            assertEquals(DominatorTree.SUPER_ROOT, dom.idomOf(0));
            assertEquals(DominatorTree.SUPER_ROOT, dom.idomOf(1));
            assertEquals(DominatorTree.SUPER_ROOT, dom.idomOf(2), "reachable from two independent roots");
            assertEquals(0, dom.idomOf(3));
            assertEquals(3, dom.idomOf(4), "4 is entered exclusively through 3");

            assertEquals(160, dom.retainedSize(4));
            assertEquals(240, dom.retainedSize(3), "3 retains itself plus 4 in the cycle");
            assertEquals(250, dom.retainedSize(0));
            assertEquals(20, dom.retainedSize(1));
            assertEquals(40, dom.retainedSize(2));
            assertEquals(310, dom.totalReachableSize());
            assertArrayEquals(new int[]{0, 2, 1}, dom.topLevelObjects(),
                    "top-level dominators are 0 (250), 2 (40), 1 (20)");
        }
    }

    @Test
    void ignoresSelfReferencesAndDuplicateEdges() throws IOException {
        // Object 0 references itself twice and references 1 twice (e.g., two fields pointing to same target).
        TestSnapshotFactory.HeapSpec spec = new TestSnapshotFactory.HeapSpec(
                new String[]{"com/example/N"},
                new int[]{0, 0},
                new long[]{16, 32},
                new int[][]{{0, 0, 1, 1}, {}},
                new int[]{0});
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("self.vlxsnap"), spec);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            assertEquals(DominatorTree.SUPER_ROOT, dom.idomOf(0));
            assertEquals(0, dom.idomOf(1));
            assertEquals(48, dom.retainedSize(0));
            assertEquals(32, dom.retainedSize(1));
        }
    }

    @Test
    void deepReferenceChainDoesNotOverflowStack() throws IOException {
        // 200,000-node linear chain that would overflow the JVM call stack under recursive DFS.
        int n = 200_000;
        int[][] refs = new int[n][];
        int[] classOf = new int[n];
        long[] shallow = new long[n];
        for (int i = 0; i < n; i++) {
            refs[i] = i + 1 < n ? new int[]{i + 1} : new int[0];
            shallow[i] = 16;
        }
        TestSnapshotFactory.HeapSpec spec = new TestSnapshotFactory.HeapSpec(
                new String[]{"com/example/Link"}, classOf, shallow, refs, new int[]{0});
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("chain.vlxsnap"), spec);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            DominatorTree dom = DominatorTree.compute(graph);
            assertEquals(16L * n, dom.retainedSize(0));
            assertEquals(16, dom.retainedSize(n - 1));
            assertEquals(n - 2, dom.idomOf(n - 1));
            assertEquals(16L * n, dom.totalReachableSize());
        }
    }

    @Test
    void heapWithNoGcRootsMarksAllObjectsUnreachable() throws IOException {
        TestSnapshotFactory.HeapSpec spec = new TestSnapshotFactory.HeapSpec(
                new String[]{"com/example/N"},
                new int[]{0, 0},
                new long[]{16, 32},
                new int[][]{{1}, {}},
                new int[0]);
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("noroot.vlxsnap"), spec);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            assertEquals(0, dom.reachableCount());
            assertEquals(0, dom.totalReachableSize());
            assertEquals(DominatorTree.UNREACHABLE, dom.idomOf(0));
        }
    }
}
