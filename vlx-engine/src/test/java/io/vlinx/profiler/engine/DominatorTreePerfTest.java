package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Performance baseline test for {@link DominatorTree}.
 *
 * <p>Computes the reverse reference index, Dominator Tree, and Retained Sizes over a 1M-object,
 * ~3M-edge synthetic heap within a few seconds to guard against algorithmic regressions or
 * accidental per-node object allocations. Uses a generous 15-second assertion ceiling to avoid
 * flakiness on loaded CI runners.
 */
@Tag("perf")
class DominatorTreePerfTest {

    @TempDir
    Path tempDir;

    @Test
    void computesDominatorTreeForOneMillionObjectsWithinSeconds() throws IOException {
        int objectCount = 1_000_000;
        int extraRefs = 2;

        long writeStart = System.nanoTime();
        Path file = TestSnapshotFactory.writeRandomHeapSnapshot(
                tempDir.resolve("big.vlxsnap"), objectCount, extraRefs, 20260816L);
        long writeMillis = (System.nanoTime() - writeStart) / 1_000_000;

        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            assertEquals(objectCount, graph.objectCount());

            long indexStart = System.nanoTime();
            ReverseRefIndex reverse = ReverseRefIndex.build(graph);
            long indexMillis = (System.nanoTime() - indexStart) / 1_000_000;

            long domStart = System.nanoTime();
            DominatorTree dom = DominatorTree.compute(graph, reverse);
            long domMillis = (System.nanoTime() - domStart) / 1_000_000;

            long topStart = System.nanoTime();
            int[] top = dom.topDominators(20);
            long topMillis = (System.nanoTime() - topStart) / 1_000_000;

            System.out.printf("""
                            [DominatorTree Perf] %,d objects, %,d edges, snapshot %,d bytes
                              Write snapshot        %,d ms
                              Build reverse index   %,d ms
                              Dominator + retained  %,d ms (CHK passes: %d)
                              Top 20 query          %,d ms
                            %n""",
                    objectCount, graph.refCount(), Files.size(file),
                    writeMillis, indexMillis, domMillis, dom.iterationPasses(), topMillis);

            // Spanning tree guarantees all objects are reachable from object 0.
            assertEquals(objectCount, dom.reachableCount());
            long expectedTotal = 0;
            for (int i = 0; i < objectCount; i++) {
                expectedTotal += 16 + (i % 64);
            }
            assertEquals(expectedTotal, dom.totalReachableSize());
            assertEquals(expectedTotal, dom.retainedSize(0), "single root retains the entire heap");
            assertEquals(0, top[0], "root must have the largest retained size");

            assertTrue(indexMillis + domMillis < 15_000,
                    "Reverse index + Dominator Tree took " + (indexMillis + domMillis)
                            + " ms, exceeding 15s limit");
        }
    }
}
