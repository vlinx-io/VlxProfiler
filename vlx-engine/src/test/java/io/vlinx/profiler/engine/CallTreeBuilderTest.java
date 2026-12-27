package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static io.vlinx.profiler.snapshot.TestSnapshotFactory.METHOD_HANDLE;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.METHOD_MAIN;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.METHOD_PARSE;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.METHOD_QUERY;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.METHOD_READ;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.MS;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.THREAD_WORKER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link CallTreeBuilder} against the hand-calculated expected values documented in
 * {@link TestSnapshotFactory}.
 */
class CallTreeBuilderTest {

    @TempDir
    Path dir;

    private CallTree buildFrom(CallTreeOptions options) throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(dir.resolve("cpu.vlxsnap"));
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            return CallTreeBuilder.build(reader, options);
        }
    }

    /** Finds a node by aggregation key, or returns -1 if absent. */
    private static int nodeOfKey(CallTree tree, int key) {
        for (int n = 0; n < tree.nodeCount(); n++) {
            if (tree.keyOf(n) == key) {
                return n;
            }
        }
        return -1;
    }

    private static int nodeOfLabel(CallTree tree, String label) {
        for (int n = 0; n < tree.nodeCount(); n++) {
            if (tree.label(n).equals(label)) {
                return n;
            }
        }
        return -1;
    }

    @Test
    void fullAggregationMatchesHandCalculatedTimes() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults());

        assertEquals(5, tree.nodeCount(), "five methods produce five nodes");
        assertEquals(1, tree.roots().length, "all stacks start at main");

        int main = nodeOfKey(tree, METHOD_MAIN);
        int handle = nodeOfKey(tree, METHOD_HANDLE);
        int query = nodeOfKey(tree, METHOD_QUERY);
        int parse = nodeOfKey(tree, METHOD_PARSE);
        int read = nodeOfKey(tree, METHOD_READ);

        assertEquals(105 * MS, tree.totalTime(main));
        assertEquals(0, tree.selfTime(main));
        assertEquals(105 * MS, tree.totalTime(handle));
        assertEquals(5 * MS, tree.selfTime(handle));
        assertEquals(80 * MS, tree.totalTime(query));
        assertEquals(50 * MS, tree.selfTime(query));
        assertEquals(20 * MS, tree.totalTime(parse));
        assertEquals(20 * MS, tree.selfTime(parse));
        assertEquals(30 * MS, tree.totalTime(read));
        assertEquals(30 * MS, tree.selfTime(read));

        assertEquals(105 * MS, tree.totalTime(), "total tree time");
    }

    @Test
    void buildsExpectedTreeTopologyAndDepths() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults());
        int main = tree.roots()[0];
        assertEquals(METHOD_MAIN, tree.keyOf(main));
        assertEquals(-1, tree.parentOf(main));
        assertEquals(0, tree.depthOf(main));

        int[] mainChildren = tree.childrenOf(main);
        assertEquals(1, mainChildren.length);
        int handle = mainChildren[0];
        assertEquals(METHOD_HANDLE, tree.keyOf(handle));
        assertEquals(1, tree.depthOf(handle));

        int[] handleChildren = tree.childrenOf(handle);
        assertEquals(2, handleChildren.length, "handle has children query and parse");
        assertEquals(METHOD_QUERY, tree.keyOf(handleChildren[0]), "query encountered first");
        assertEquals(METHOD_PARSE, tree.keyOf(handleChildren[1]));

        int query = handleChildren[0];
        assertEquals(METHOD_READ, tree.keyOf(tree.firstChildOf(query)));
        assertEquals(-1, tree.nextSiblingOf(tree.firstChildOf(query)));
        assertEquals(3, tree.depthOf(tree.firstChildOf(query)), "read is at depth 3");
        assertEquals(-1, tree.firstChildOf(tree.firstChildOf(query)), "read is a leaf");
    }

    @Test
    void countsSamplesPassingThroughEachNode() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults());
        assertEquals(5, tree.sampleCount(nodeOfKey(tree, METHOD_MAIN)));
        assertEquals(3, tree.sampleCount(nodeOfKey(tree, METHOD_QUERY)), "samples #0, #2, #3 pass through query");
        assertEquals(1, tree.sampleCount(nodeOfKey(tree, METHOD_READ)));
    }

    @Test
    void formatsMethodLevelLabelsAsDottedClassAndMethod() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults());
        assertEquals("com.example.Repo.query()", tree.label(nodeOfKey(tree, METHOD_QUERY)));
        assertEquals("java.net.SocketInputStream.read()", tree.label(nodeOfKey(tree, METHOD_READ)));
        assertEquals(AggregationLevel.METHOD, tree.level());
    }

    @Test
    void filteringByWorkerThreadRetainsOnlyTwoSamples() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults().threads(THREAD_WORKER));
        assertEquals(70 * MS, tree.totalTime(nodeOfKey(tree, METHOD_MAIN)), "30ms from #2 plus 40ms from #3");
        assertEquals(70 * MS, tree.totalTime(nodeOfKey(tree, METHOD_QUERY)));
        assertEquals(30 * MS, tree.totalTime(nodeOfKey(tree, METHOD_READ)));
        assertEquals(-1, nodeOfKey(tree, METHOD_PARSE), "parse only appears on main thread");
    }

    @Test
    void filteringByRunnableStateExcludesNetworkWait() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults()
                .threadStates(VlxFormat.THREAD_STATE_RUNNABLE));
        assertEquals(75 * MS, tree.totalTime(nodeOfKey(tree, METHOD_MAIN)), "10 + 20 + 40 + 5");
        assertEquals(50 * MS, tree.totalTime(nodeOfKey(tree, METHOD_QUERY)), "10ms from #0 plus 40ms from #3");
        assertEquals(50 * MS, tree.selfTime(nodeOfKey(tree, METHOD_QUERY)), "child read was filtered out");
        assertEquals(-1, nodeOfKey(tree, METHOD_READ), "read sample has state NET_IO");
    }

    @Test
    void combinesThreadAndStateFilters() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults()
                .threads(THREAD_WORKER)
                .threadStates(VlxFormat.THREAD_STATE_RUNNABLE));
        assertEquals(40 * MS, tree.totalTime(), "only sample #3 matches both filters");
    }

    @Test
    void classLevelAggregationGroupsMethodsByDeclaringClass() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults().level(AggregationLevel.CLASS));
        assertEquals(AggregationLevel.CLASS, tree.level());
        assertEquals(5, tree.nodeCount(), "each class has one method in this fixture, matching method-level shape");

        int repo = nodeOfLabel(tree, "com.example.Repo");
        assertTrue(repo >= 0);
        assertEquals(80 * MS, tree.totalTime(repo));
        assertEquals(50 * MS, tree.selfTime(repo));
        assertEquals(105 * MS, tree.totalTime(nodeOfLabel(tree, "com.example.App")));
        assertEquals(30 * MS, tree.totalTime(nodeOfLabel(tree, "java.net.SocketInputStream")));
    }

    @Test
    void packageLevelAggregationAssignsDistinctKeysPerPackage() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults().level(AggregationLevel.PACKAGE));
        int example = nodeOfLabel(tree, "com.example");
        int util = nodeOfLabel(tree, "com.example.util");
        int net = nodeOfLabel(tree, "java.net");
        assertTrue(example >= 0 && util >= 0 && net >= 0, "all three packages must appear");
        assertNotEquals(tree.keyOf(example), tree.keyOf(util), "com.example and com.example.util are distinct packages");
        assertNotEquals(tree.keyOf(example), tree.keyOf(net));
        assertEquals(20 * MS, tree.totalTime(util));
        assertEquals(30 * MS, tree.totalTime(net));
    }

    @Test
    void packageLevelWithCollapseRecursionMergesConsecutiveSamePackageFrames() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults()
                .level(AggregationLevel.PACKAGE)
                .collapseRecursion(true));
        assertEquals(3, tree.nodeCount(), "com.example, com.example.util, java.net");

        int example = nodeOfLabel(tree, "com.example");
        assertEquals(105 * MS, tree.totalTime(example), "App/Service/Repo on the same stack count once");
        assertEquals(55 * MS, tree.selfTime(example), "10 + 40 + 5");
        assertEquals(20 * MS, tree.selfTime(nodeOfLabel(tree, "com.example.util")));
        assertEquals(30 * MS, tree.selfTime(nodeOfLabel(tree, "java.net")));
        assertEquals(105 * MS, tree.totalTime());
    }

    @Test
    void usesDefaultPackagePlaceholderWhenPackageIsEmpty() throws Exception {
        Path file = dir.resolve("nopkg.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            int m = w.internMethod("Main", "run", "()V", "Main.java", 0);
            w.addThread("main", "main", 1, 0, 0);
            int s = w.internStack(new int[]{m}, null);
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                cpu.add(MS, 0, s, VlxFormat.THREAD_STATE_RUNNABLE, 7 * MS);
            }
        }
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            CallTree tree = CallTreeBuilder.build(reader,
                    CallTreeOptions.defaults().level(AggregationLevel.PACKAGE));
            assertEquals(1, tree.nodeCount());
            assertEquals("(default package)", tree.label(tree.roots()[0]));
            assertEquals(7 * MS, tree.selfTime(tree.roots()[0]));
        }
    }

    // ---------------- Recursion Collapsing ----------------

    /**
     * Writes a single 10ms sample with recursive stack {@code a -> b -> a -> b -> c}.
     * When recursion collapsing is enabled, the tree should fold to {@code a -> b -> c}
     * with each node credited once.
     */
    private Path writeRecursiveSnapshot() throws IOException {
        Path file = dir.resolve("recursive.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            int a = w.internMethod("com/example/Rec", "a", "()V", "Rec.java", 0);
            int b = w.internMethod("com/example/Rec", "b", "()V", "Rec.java", 0);
            int c = w.internMethod("com/example/Rec", "c", "()V", "Rec.java", 0);
            w.addThread("main", "main", 1, 0, 0);
            // internStack expects frames ordered from top-of-stack to bottom-of-stack
            int s = w.internStack(new int[]{c, b, a, b, a}, null);
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                cpu.add(MS, 0, s, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
            }
        }
        return file;
    }

    @Test
    void expandsRecursiveStackAsLinearChainWhenNotCollapsed() throws Exception {
        try (SnapshotReader reader = SnapshotReader.open(writeRecursiveSnapshot())) {
            CallTree tree = CallTreeBuilder.build(reader, CallTreeOptions.defaults());
            assertEquals(5, tree.nodeCount(), "one node per frame in a -> b -> a -> b -> c");
            int node = tree.roots()[0];
            int depth = 0;
            while (tree.firstChildOf(node) >= 0) {
                assertEquals(10 * MS, tree.totalTime(node));
                node = tree.firstChildOf(node);
                depth++;
            }
            assertEquals(4, depth, "deepest frame is at depth 4");
            assertEquals(10 * MS, tree.selfTime(node), "all self time belongs to the leaf frame");
        }
    }

    @Test
    void collapseRecursionFoldsAbabcIntoAbc() throws Exception {
        try (SnapshotReader reader = SnapshotReader.open(writeRecursiveSnapshot())) {
            CallTree tree = CallTreeBuilder.build(reader,
                    CallTreeOptions.defaults().collapseRecursion(true));
            assertEquals(3, tree.nodeCount());

            int a = tree.roots()[0];
            assertEquals("com.example.Rec.a()", tree.label(a));
            int b = tree.firstChildOf(a);
            assertEquals("com.example.Rec.b()", tree.label(b));
            int c = tree.firstChildOf(b);
            assertEquals("com.example.Rec.c()", tree.label(c));
            assertEquals(-1, tree.firstChildOf(c));

            // Each node is credited once; rewinding to an ancestor does not double totalTime
            assertEquals(10 * MS, tree.totalTime(a));
            assertEquals(10 * MS, tree.totalTime(b));
            assertEquals(10 * MS, tree.totalTime(c));
            assertEquals(1, tree.sampleCount(b), "b is visited twice on the stack but counted as one sample");
            assertEquals(0, tree.selfTime(a));
            assertEquals(0, tree.selfTime(b));
            assertEquals(10 * MS, tree.selfTime(c));
            assertEquals(10 * MS, tree.totalTime());
        }
    }

    // ---------------- Sorting ----------------

    @Test
    void sortChildrenOrdersSiblingsDescendingByMetric() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults());
        tree.sortChildren(TimeMetric.TOTAL);
        int handle = nodeOfKey(tree, METHOD_HANDLE);
        int[] children = tree.childrenOf(handle);
        assertEquals(METHOD_QUERY, tree.keyOf(children[0]), "query (80ms) precedes parse (20ms)");
        assertEquals(METHOD_PARSE, tree.keyOf(children[1]));

        // Under SELF metric, query (50ms) still precedes parse (20ms)
        tree.sortChildren(TimeMetric.SELF);
        children = tree.childrenOf(handle);
        assertEquals(METHOD_QUERY, tree.keyOf(children[0]));
    }

    @Test
    void sortChildrenPreservesParentChildLinks() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults());
        tree.sortChildren(TimeMetric.TOTAL);
        for (int n = 0; n < tree.nodeCount(); n++) {
            for (int c = tree.firstChildOf(n); c >= 0; c = tree.nextSiblingOf(c)) {
                assertEquals(n, tree.parentOf(c), "child parent pointer must still reference n");
            }
        }
        assertEquals(105 * MS, tree.totalTime());
    }

    @Test
    void emptySampleSetProducesEmptyTree() throws Exception {
        CallTree tree = buildFrom(CallTreeOptions.defaults().threads(999));
        assertEquals(0, tree.nodeCount());
        assertEquals(0, tree.roots().length);
        assertEquals(0, tree.totalTime());
        tree.sortChildren(TimeMetric.TOTAL);
    }

    @Test
    void defaultOptionsAcceptAllThreadsAndStates() {
        CallTreeOptions options = CallTreeOptions.defaults();
        assertTrue(options.acceptsThread(0));
        assertTrue(options.acceptsThread(12345));
        assertTrue(options.acceptsState(VlxFormat.THREAD_STATE_BLOCKED));
        assertEquals(AggregationLevel.METHOD, options.level());
        assertEquals(TimeMetric.SELF, options.metric());
        assertTrue(!options.collapseRecursion());
        assertTrue(!options.hasFilter());
    }

    @Test
    void optionsAreImmutable() {
        CallTreeOptions base = CallTreeOptions.defaults();
        CallTreeOptions filtered = base.threads(1).level(AggregationLevel.CLASS);
        assertTrue(base.acceptsThread(0), "original instance remains unchanged");
        assertEquals(AggregationLevel.METHOD, base.level());
        assertTrue(!filtered.acceptsThread(0));
        assertTrue(filtered.acceptsThread(1));
        assertEquals(AggregationLevel.CLASS, filtered.level());
    }
}
