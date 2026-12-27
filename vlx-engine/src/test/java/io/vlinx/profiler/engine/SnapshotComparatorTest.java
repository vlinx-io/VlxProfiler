package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests {@link SnapshotComparator} across Class Histograms, Hot Spots, and Call Trees. */
class SnapshotComparatorTest {

    private static final long MS = 1_000_000L;

    @TempDir
    Path tempDir;

    /** Builds a synthetic heap with {@code leafCount} Entry objects under Cache and an optional Newcomer. */
    private TestSnapshotFactory.HeapSpec heapWith(int leafCount, boolean withExtraClass) {
        int extra = withExtraClass ? 1 : 0;
        int n = 1 + leafCount + extra;
        String[] classNames = {"com/example/Cache", "com/example/Entry", "com/example/Newcomer"};
        int[] classOf = new int[n];
        long[] shallow = new long[n];
        int[][] refs = new int[n][];
        classOf[0] = 0;
        shallow[0] = 16;
        int[] children = new int[leafCount + extra];
        for (int i = 0; i < leafCount; i++) {
            int oid = 1 + i;
            classOf[oid] = 1;
            shallow[oid] = 100;
            refs[oid] = new int[0];
            children[i] = oid;
        }
        if (withExtraClass) {
            int oid = 1 + leafCount;
            classOf[oid] = 2;
            shallow[oid] = 500;
            refs[oid] = new int[0];
            children[leafCount] = oid;
        }
        refs[0] = children;
        return new TestSnapshotFactory.HeapSpec(classNames, classOf, shallow, refs, new int[]{0});
    }

    @Test
    void computesClassHistogramDeltas() throws IOException {
        Path before = TestSnapshotFactory.writeHeapSnapshot(
                tempDir.resolve("before.vlxsnap"), heapWith(10, false));
        Path after = TestSnapshotFactory.writeHeapSnapshot(
                tempDir.resolve("after.vlxsnap"), heapWith(30, true));
        try (SnapshotReader a = SnapshotReader.open(before);
             SnapshotReader b = SnapshotReader.open(after)) {
            List<SnapshotComparator.ClassDelta> deltas = SnapshotComparator.compareHistograms(
                    ClassHistogram.compute(a.heapGraph()), ClassHistogram.compute(b.heapGraph()));

            SnapshotComparator.ClassDelta entry = find(deltas, "com.example.Entry");
            assertEquals(10, entry.instancesBefore());
            assertEquals(30, entry.instancesAfter());
            assertEquals(20, entry.instanceDelta());
            assertEquals(2000, entry.shallowDelta());
            assertEquals("com.example.Entry", deltas.get(0).className(), "Largest delta ranks first");

            SnapshotComparator.ClassDelta newcomer = find(deltas, "com.example.Newcomer");
            assertTrue(newcomer.isNew());
            assertEquals(500, newcomer.shallowDelta());

            SnapshotComparator.ClassDelta cache = find(deltas, "com.example.Cache");
            assertEquals(0, cache.instanceDelta(), "Unchanged class has 0 delta");

            String report = SnapshotComparator.reportHistogram(deltas, 5);
            assertTrue(report.contains("com.example.Entry"));
            assertTrue(report.contains("(new)"));
        }
    }

    /** Writes a minimal CPU snapshot with {@code queryWeight} on query and optional {@code parseWeight} on parse. */
    private Path writeCpu(Path file, long queryWeight, long parseWeight) throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            int main = w.internMethod("com/example/App", "main", "()V", "App.java", 0);
            int handle = w.internMethod("com/example/Service", "handle", "()V", "Service.java", 0);
            int query = w.internMethod("com/example/Repo", "query", "()V", "Repo.java", 0);
            int parse = w.internMethod("com/example/util/Json", "parse", "()V", "Json.java", 0);
            w.addThread("main", "main", 1, 0, 0);
            int s1 = w.internStack(new int[]{query, handle, main}, null);
            int s2 = w.internStack(new int[]{parse, handle, main}, null);
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                cpu.add(10 * MS, 0, s1, VlxFormat.THREAD_STATE_RUNNABLE, queryWeight);
                if (parseWeight > 0) {
                    cpu.add(20 * MS, 0, s2, VlxFormat.THREAD_STATE_RUNNABLE, parseWeight);
                }
            }
        }
        return file;
    }

    @Test
    void computesCallTreeDurationDeltas() throws IOException {
        Path before = writeCpu(tempDir.resolve("cpu-before.vlxsnap"), 10 * MS, 0);
        Path after = writeCpu(tempDir.resolve("cpu-after.vlxsnap"), 25 * MS, 5 * MS);
        try (SnapshotReader a = SnapshotReader.open(before);
             SnapshotReader b = SnapshotReader.open(after)) {
            CallTree treeA = CallTreeBuilder.build(a, CallTreeOptions.defaults());
            CallTree treeB = CallTreeBuilder.build(b, CallTreeOptions.defaults());
            SnapshotComparator.TreeDelta root = SnapshotComparator.compareCallTrees(treeA, treeB);

            assertEquals(10 * MS, root.totalBefore());
            assertEquals(30 * MS, root.totalAfter());

            SnapshotComparator.TreeDelta mainNode = root.children().get(0);
            assertEquals("com.example.App.main()", mainNode.label());
            assertEquals(20 * MS, mainNode.totalDelta());

            SnapshotComparator.TreeDelta handleNode = mainNode.children().get(0);
            assertEquals("com.example.Service.handle()", handleNode.label());

            SnapshotComparator.TreeDelta queryNode = child(handleNode, "com.example.Repo.query()");
            assertEquals(10 * MS, queryNode.totalBefore());
            assertEquals(25 * MS, queryNode.totalAfter());
            assertEquals(15 * MS, queryNode.selfDelta());

            SnapshotComparator.TreeDelta parseNode = child(handleNode, "com.example.util.Json.parse()");
            assertEquals(0, parseNode.totalBefore());
            assertEquals(5 * MS, parseNode.totalAfter());

            String report = SnapshotComparator.reportCallTree(root, MS);
            assertTrue(report.contains("com.example.Repo.query()"));
            assertTrue(report.contains("+15,000,000 ns"));
        }
    }

    @Test
    void retainsBranchesPresentOnlyInBaseline() throws IOException {
        Path before = writeCpu(tempDir.resolve("cpu-before.vlxsnap"), 10 * MS, 8 * MS);
        Path after = writeCpu(tempDir.resolve("cpu-after.vlxsnap"), 10 * MS, 0);
        try (SnapshotReader a = SnapshotReader.open(before);
             SnapshotReader b = SnapshotReader.open(after)) {
            SnapshotComparator.TreeDelta root = SnapshotComparator.compareCallTrees(
                    CallTreeBuilder.build(a, CallTreeOptions.defaults()),
                    CallTreeBuilder.build(b, CallTreeOptions.defaults()));
            SnapshotComparator.TreeDelta handle = root.children().get(0).children().get(0);
            SnapshotComparator.TreeDelta parse = child(handle, "com.example.util.Json.parse()");
            assertEquals(8 * MS, parse.totalBefore());
            assertEquals(0, parse.totalAfter());
            assertEquals(-8 * MS, parse.totalDelta(), "Disappeared branch reports negative delta");
        }
    }

    @Test
    void mergesLambdaHiddenClassesInHistogramWithoutSpuriousChurn() {
        List<ClassHistogram.Entry> before = entries(
                "DemoApp$$Lambda.0x0000007001000a08", "DemoApp$$Lambda.0x0000007001000c28");
        List<ClassHistogram.Entry> after = entries(
                "DemoApp$$Lambda.0x000000e801000a08", "DemoApp$$Lambda.0x000000e801000c28");

        List<SnapshotComparator.ClassDelta> deltas =
                SnapshotComparator.compareClassEntries(before, after);

        assertEquals(1, deltas.size(), "Lambda hidden classes merge into a single normalized row");
        SnapshotComparator.ClassDelta lambda = deltas.get(0);
        assertEquals("DemoApp$$Lambda", lambda.className());
        assertEquals(2, lambda.instancesBefore());
        assertEquals(2, lambda.instancesAfter());
        assertEquals(0, lambda.shallowDelta());
    }

    private static List<ClassHistogram.Entry> entries(String... names) {
        List<ClassHistogram.Entry> out = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            out.add(new ClassHistogram.Entry(i, names[i], 1, 16, 16));
        }
        return out;
    }

    @Test
    void marksOneSidedBranchesWithExactPresence() throws IOException {
        Path before = writeCpu(tempDir.resolve("p-before.vlxsnap"), 10 * MS, 8 * MS);
        Path after = writeCpu(tempDir.resolve("p-after.vlxsnap"), 10 * MS, 0);
        try (SnapshotReader a = SnapshotReader.open(before);
             SnapshotReader b = SnapshotReader.open(after)) {
            SnapshotComparator.TreeDelta root = SnapshotComparator.compareCallTrees(
                    CallTreeBuilder.build(a, CallTreeOptions.defaults()),
                    CallTreeBuilder.build(b, CallTreeOptions.defaults()));
            SnapshotComparator.TreeDelta handle = root.children().get(0).children().get(0);

            SnapshotComparator.TreeDelta parse = child(handle, "com.example.util.Json.parse()");
            assertEquals(SnapshotComparator.Presence.BEFORE_ONLY, parse.presence());

            SnapshotComparator.TreeDelta query = child(handle, "com.example.Repo.query()");
            assertEquals(SnapshotComparator.Presence.BOTH, query.presence());
            assertEquals(SnapshotComparator.Presence.BOTH, handle.presence());

            SnapshotComparator.TreeDelta reversed = SnapshotComparator.compareCallTrees(
                    CallTreeBuilder.build(b, CallTreeOptions.defaults()),
                    CallTreeBuilder.build(a, CallTreeOptions.defaults()));
            SnapshotComparator.TreeDelta handleBack = reversed.children().get(0).children().get(0);
            assertEquals(SnapshotComparator.Presence.AFTER_ONLY,
                    child(handleBack, "com.example.util.Json.parse()").presence());
        }
    }

    @Test
    void propagatesPresenceThroughoutEntireOneSidedSubtree() throws IOException {
        Path before = writeCpu(tempDir.resolve("deep-before.vlxsnap"), 10 * MS, 0);
        Path after = tempDir.resolve("deep-after.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(after)) {
            int main = w.internMethod("com/example/App", "main", "()V", "App.java", 0);
            int other = w.internMethod("com/example/Service", "handleV2", "()V", "Service.java", 0);
            int query = w.internMethod("com/example/Repo", "query", "()V", "Repo.java", 0);
            w.addThread("main", "main", 1, 0, 0);
            int stack = w.internStack(new int[]{query, other, main}, null);
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                cpu.add(10 * MS, 0, stack, VlxFormat.THREAD_STATE_RUNNABLE, 12 * MS);
            }
        }

        try (SnapshotReader a = SnapshotReader.open(before);
             SnapshotReader b = SnapshotReader.open(after)) {
            SnapshotComparator.TreeDelta root = SnapshotComparator.compareCallTrees(
                    CallTreeBuilder.build(a, CallTreeOptions.defaults()),
                    CallTreeBuilder.build(b, CallTreeOptions.defaults()));
            SnapshotComparator.TreeDelta mainNode = root.children().get(0);
            assertEquals(SnapshotComparator.Presence.BOTH, mainNode.presence());

            SnapshotComparator.TreeDelta gone = child(mainNode, "com.example.Service.handle()");
            assertEquals(SnapshotComparator.Presence.BEFORE_ONLY, gone.presence());
            assertEquals(SnapshotComparator.Presence.BEFORE_ONLY,
                    child(gone, "com.example.Repo.query()").presence());

            SnapshotComparator.TreeDelta fresh = child(mainNode, "com.example.Service.handleV2()");
            assertEquals(SnapshotComparator.Presence.AFTER_ONLY, fresh.presence());
            assertEquals(SnapshotComparator.Presence.AFTER_ONLY,
                    child(fresh, "com.example.Repo.query()").presence());
        }
    }

    @Test
    void normalizesLambdaHiddenClassAddressesAndNumbers() {
        assertEquals("DemoApp$$Lambda.run()",
                SnapshotComparator.normalizeLabel("DemoApp$$Lambda.0x0000007001000a08.run()"));
        assertEquals("DemoApp$$Lambda.run()",
                SnapshotComparator.normalizeLabel("DemoApp$$Lambda.0x000000e801000a08.run()"));
        assertEquals("DemoApp$$Lambda.run()",
                SnapshotComparator.normalizeLabel("DemoApp$$Lambda/0x00000007c0000000.run()"));
        assertEquals("DemoApp$$Lambda.run()",
                SnapshotComparator.normalizeLabel("DemoApp$$Lambda$14.run()"));
        assertEquals("com.example.Repo.query()",
                SnapshotComparator.normalizeLabel("com.example.Repo.query()"));
        assertEquals("Foo.parse0x()", SnapshotComparator.normalizeLabel("Foo.parse0x()"));
    }

    @Test
    void prunesBranchesBelowMinWeightOnBothSides() throws IOException {
        Path before = writeCpu(tempDir.resolve("prune-before.vlxsnap"), 100 * MS, 1 * MS);
        Path after = writeCpu(tempDir.resolve("prune-after.vlxsnap"), 130 * MS, 2 * MS);
        try (SnapshotReader a = SnapshotReader.open(before);
             SnapshotReader b = SnapshotReader.open(after)) {
            CallTree treeA = CallTreeBuilder.build(a, CallTreeOptions.defaults());
            CallTree treeB = CallTreeBuilder.build(b, CallTreeOptions.defaults());

            SnapshotComparator.TreeDelta all = SnapshotComparator.compareCallTrees(treeA, treeB, 0);
            SnapshotComparator.TreeDelta handleAll = all.children().get(0).children().get(0);
            assertEquals(2, handleAll.children().size());

            SnapshotComparator.TreeDelta pruned =
                    SnapshotComparator.compareCallTrees(treeA, treeB, 10 * MS);
            SnapshotComparator.TreeDelta handle = pruned.children().get(0).children().get(0);
            assertEquals(1, handle.children().size());
            assertEquals("com.example.Repo.query()", handle.children().get(0).label());
        }
    }

    @Test
    void computesHotSpotDeltas() throws IOException {
        Path before = writeCpu(tempDir.resolve("hs-before.vlxsnap"), 10 * MS, 8 * MS);
        Path after = writeCpu(tempDir.resolve("hs-after.vlxsnap"), 30 * MS, 0);
        try (SnapshotReader a = SnapshotReader.open(before);
             SnapshotReader b = SnapshotReader.open(after)) {
            List<HotSpot> spotsA = new HotSpotAnalyzer(a.methods(), a.stacks())
                    .analyze(a.cpuSamples(), CallTreeOptions.defaults(), 100);
            List<HotSpot> spotsB = new HotSpotAnalyzer(b.methods(), b.stacks())
                    .analyze(b.cpuSamples(), CallTreeOptions.defaults(), 100);

            List<SnapshotComparator.HotSpotDelta> deltas =
                    SnapshotComparator.compareHotSpots(spotsA, spotsB);

            SnapshotComparator.HotSpotDelta query = findSpot(deltas, "com.example.Repo.query()");
            assertEquals(10 * MS, query.selfBefore());
            assertEquals(30 * MS, query.selfAfter());
            assertEquals(20 * MS, query.selfDelta());
            assertEquals(SnapshotComparator.Presence.BOTH, query.presence());

            SnapshotComparator.HotSpotDelta parse = findSpot(deltas, "com.example.util.Json.parse()");
            assertEquals(SnapshotComparator.Presence.BEFORE_ONLY, parse.presence());
            assertEquals(-8 * MS, parse.selfDelta());

            assertEquals("com.example.Repo.query()", deltas.get(0).label());

            String report = SnapshotComparator.reportHotSpots(deltas, 5);
            assertTrue(report.contains("com.example.Repo.query()"), report);
            assertTrue(report.contains("(gone)"), report);
        }
    }

    private static SnapshotComparator.HotSpotDelta findSpot(
            List<SnapshotComparator.HotSpotDelta> deltas, String label) {
        for (SnapshotComparator.HotSpotDelta d : deltas) {
            if (d.label().equals(label)) {
                return d;
            }
        }
        throw new AssertionError("Hot spot delta not found: " + label);
    }

    private static SnapshotComparator.ClassDelta find(List<SnapshotComparator.ClassDelta> deltas,
                                                      String className) {
        for (SnapshotComparator.ClassDelta d : deltas) {
            if (d.className().equals(className)) {
                return d;
            }
        }
        throw new AssertionError("Class delta not found: " + className);
    }

    private static SnapshotComparator.TreeDelta child(SnapshotComparator.TreeDelta node, String label) {
        for (SnapshotComparator.TreeDelta c : node.children()) {
            if (c.label().equals(label)) {
                return c;
            }
        }
        throw new AssertionError("Child '" + label + "' not found under node " + node.label());
    }
}
