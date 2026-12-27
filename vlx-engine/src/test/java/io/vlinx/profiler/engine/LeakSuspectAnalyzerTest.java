package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests Leak Suspects detection on a growing-container heap topology. */
class LeakSuspectAnalyzerTest {

    @TempDir
    Path tempDir;

    /**
     * Builds a leaky heap shape:
     * <pre>
     *   [root] -> 0 Cache(16) -> 1 Cache(16) -> 2 Cache(16) -> 100 Entry objects (1000 B each)
     * </pre>
     * Total retained size is 100,048 bytes; suspect should be object 0 and accumulation point 2.
     */
    private TestSnapshotFactory.HeapSpec leakyHeap() {
        int leafCount = 100;
        int n = 3 + leafCount;
        int[] classOf = new int[n];
        long[] shallow = new long[n];
        int[][] refs = new int[n][];
        for (int i = 0; i < 3; i++) {
            classOf[i] = 0;
            shallow[i] = 16;
        }
        refs[0] = new int[]{1};
        refs[1] = new int[]{2};
        int[] leaves = new int[leafCount];
        for (int i = 0; i < leafCount; i++) {
            int oid = 3 + i;
            leaves[i] = oid;
            classOf[oid] = 1;
            shallow[oid] = 1000;
            refs[oid] = new int[0];
        }
        refs[2] = leaves;
        return new TestSnapshotFactory.HeapSpec(
                new String[]{"com/example/Cache", "com/example/Entry"},
                classOf, shallow, refs, new int[]{0});
    }

    @Test
    void identifiesSuspectAndAccumulationPoint() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("leak.vlxsnap"), leakyHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            LeakSuspectAnalyzer analyzer = new LeakSuspectAnalyzer(reader.heapGraph(), dom);
            List<LeakSuspectAnalyzer.Suspect> suspects = analyzer.analyze();

            assertEquals(1, suspects.size());
            LeakSuspectAnalyzer.Suspect suspect = suspects.get(0);
            assertEquals(0, suspect.objectId(), "Suspect should be the outermost dominator");
            assertEquals(2, suspect.accumulationObjectId(),
                    "Memory stays concentrated down to object 2 before fanning out across 100 leaves");
            assertEquals(100_048, suspect.retainedSize());
            assertEquals(1.0, suspect.shareOfHeap(), 1e-9);
        }
    }

    @Test
    void reportIdentifiesDominantClassAndFormattedSizes() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("leak.vlxsnap"), leakyHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            LeakSuspectAnalyzer analyzer = new LeakSuspectAnalyzer(reader.heapGraph(), dom);
            List<LeakSuspectAnalyzer.Suspect> suspects = analyzer.analyze();
            LeakSuspectAnalyzer.ClassShare top = suspects.get(0).topClasses().get(0);
            assertEquals("com.example.Entry", top.className());
            assertEquals(100, top.instanceCount());
            assertEquals(100_000, top.retainedBytes());

            String text = analyzer.report(suspects);
            assertTrue(text.contains("com.example.Entry"));
            assertTrue(text.contains("97.7 KB"), "Byte count should be human-readable");
            assertTrue(text.contains("100.0%"));
        }
    }

    @Test
    void reportsNoSuspectsWhenMemoryIsEvenlyDistributed() throws IOException {
        // Ten equal roots each taking 10% of the heap.
        int n = 10;
        int[] classOf = new int[n];
        long[] shallow = new long[n];
        int[][] refs = new int[n][];
        int[] roots = new int[n];
        for (int i = 0; i < n; i++) {
            shallow[i] = 1000;
            refs[i] = new int[0];
            roots[i] = i;
        }
        TestSnapshotFactory.HeapSpec spec = new TestSnapshotFactory.HeapSpec(
                new String[]{"com/example/N"}, classOf, shallow, refs, roots);
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("flat.vlxsnap"), spec);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            LeakSuspectAnalyzer analyzer = new LeakSuspectAnalyzer(reader.heapGraph(), dom);
            // At a 15% threshold none of the 10% roots qualify.
            assertTrue(analyzer.analyze(0.15, 5).isEmpty());
            assertEquals("No objects with abnormally concentrated retained size found.",
                    analyzer.report(List.of()));
        }
    }

    @Test
    void doesNotReportDominatedDescendantsTwice() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("leak.vlxsnap"), leakyHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            LeakSuspectAnalyzer analyzer = new LeakSuspectAnalyzer(reader.heapGraph(), dom);
            // Even with a 1% threshold where objects 1 and 2 also exceed the cutoff,
            // they belong to object 0's dominated subtree and must not be listed separately.
            List<LeakSuspectAnalyzer.Suspect> suspects = analyzer.analyze(0.01, 10);
            assertEquals(1, suspects.size());
            assertFalse(suspects.stream().anyMatch(s -> s.objectId() == 1));
        }
    }
}
