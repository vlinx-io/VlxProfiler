package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.engine.store.WorkArrays;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies bit-for-bit equivalence between disk-spilled ({@link StorageMode#DISK}) and in-heap
 * ({@link StorageMode#HEAP}) {@link DominatorTree} computations across every object.
 *
 * <p>Uses a 2M-object mixed-strength synthetic heap with a 64 MB page cache so disk mode genuinely
 * evicts and flushes dirty pages, and also exercises sparse unwritten pages for unreachable objects
 * across all reference strength combinations in
 * {@link #diskAndHeapModesMatchAcrossAllReferenceStrengthOptions()}.
 */
class DominatorTreeStorageConsistencyTest {

    @TempDir
    Path tempDir;

    private String savedParallelism;

    /**
     * Pins parallelism to 1 for both modes so {@code iterationPasses} is also directly comparable
     * (parallel vs. serial equivalence is covered by {@link DominatorTreeParallelConsistencyTest}).
     */
    @BeforeEach
    void pinSerialParallelism() {
        savedParallelism = System.getProperty(EngineParallelism.PROPERTY);
        System.setProperty(EngineParallelism.PROPERTY, "1");
    }

    @AfterEach
    void restoreParallelism() {
        if (savedParallelism == null) {
            System.clearProperty(EngineParallelism.PROPERTY);
        } else {
            System.setProperty(EngineParallelism.PROPERTY, savedParallelism);
        }
    }

    @Test
    void diskAndHeapModesMatchBitForBitOnTwoMillionObjects() throws IOException {
        int objectCount = 2_000_000;
        Path file = tempDir.resolve("consistency.vlxsnap");
        SyntheticHeap.write(file, objectCount, 8, 2, 20260818L, true);

        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            assertEquals(objectCount, graph.objectCount());
            assertEquals(SyntheticHeap.totalRefCount(objectCount, 2), graph.refCount());

            long heapStart = System.nanoTime();
            try (DominatorTree inHeap = DominatorTree.compute(graph, StorageMode.HEAP)) {
                long heapMillis = (System.nanoTime() - heapStart) / 1_000_000;
                assertTrue(!inHeap.spilling());

                long diskMillis;
                // Cap page cache at 64 MB so >100 MB of work arrays force repeated page evictions and writebacks.
                String old = System.getProperty(WorkArrays.PAGE_CACHE_PROPERTY);
                System.setProperty(WorkArrays.PAGE_CACHE_PROPERTY, String.valueOf(64L << 20));
                try (DominatorTree onDisk = DominatorTree.compute(graph, StorageMode.DISK)) {
                    diskMillis = (System.nanoTime() - heapStart) / 1_000_000 - heapMillis;
                    assertTrue(onDisk.spilling());

                    assertEquals(inHeap.reachableCount(), onDisk.reachableCount(), "reachable count");
                    assertEquals(inHeap.totalReachableSize(), onDisk.totalReachableSize(), "total reachable size");
                    assertEquals(inHeap.iterationPasses(), onDisk.iterationPasses(), "CHK iteration passes");

                    for (int oid = 0; oid < objectCount; oid++) {
                        int expectedIdom = inHeap.idomOf(oid);
                        int actualIdom = onDisk.idomOf(oid);
                        if (expectedIdom != actualIdom) {
                            throw new AssertionError("Object " + oid + " idom: heap="
                                    + expectedIdom + ", disk=" + actualIdom);
                        }
                        long expectedRetained = inHeap.retainedSize(oid);
                        long actualRetained = onDisk.retainedSize(oid);
                        if (expectedRetained != actualRetained) {
                            throw new AssertionError("Object " + oid + " retainedSize: heap="
                                    + expectedRetained + ", disk=" + actualRetained);
                        }
                    }

                    assertArrayEquals(inHeap.topDominators(100), onDisk.topDominators(100),
                            "top 100 dominators");
                    assertArrayEquals(inHeap.topLevelObjects(), onDisk.topLevelObjects(),
                            "top-level dominators");
                    for (int oid : new int[]{0, 1, 7, 1000, 999_999, objectCount - 1}) {
                        assertArrayEquals(inHeap.childrenOf(oid), onDisk.childrenOf(oid),
                                "Dominator Tree children of object " + oid);
                        assertEquals(inHeap.childCountOf(oid), onDisk.childCountOf(oid));
                    }

                    System.out.printf("""
                                    [Storage Consistency] %,d objects, %,d edges, mixed reference strengths
                                      Heap mode  %,d ms
                                      Disk mode  %,d ms (%s)
                                      Strong-only reachable %,d (unreachable %,d)
                                      Bit-for-bit idom and retained verification passed
                                    %n""",
                            objectCount, graph.refCount(), heapMillis, diskMillis,
                            onDisk.storageSummary(), onDisk.reachableCount(),
                            objectCount - onDisk.reachableCount());
                    assertTrue(onDisk.reachableCount() < objectCount,
                            "mixed-strength heap must leave some objects unreachable under strong-only default");
                } finally {
                    if (old == null) {
                        System.clearProperty(WorkArrays.PAGE_CACHE_PROPERTY);
                    } else {
                        System.setProperty(WorkArrays.PAGE_CACHE_PROPERTY, old);
                    }
                }
            }
        }
    }

    /**
     * Verifies disk vs. heap equivalence across seven {@link RetainedOptions} combinations on a
     * 600,000-object heap with a 32 MB page cache.
     */
    @Test
    void diskAndHeapModesMatchAcrossAllReferenceStrengthOptions() throws IOException {
        int objectCount = 600_000;
        Path file = tempDir.resolve("strengths.vlxsnap");
        SyntheticHeap.write(file, objectCount, 8, 2, 20260825L, true);

        RetainedOptions[] cases = {
                RetainedOptions.STRONG_ONLY,
                RetainedOptions.STRONG_ONLY.withSoft(true),
                RetainedOptions.STRONG_ONLY.withWeak(true),
                RetainedOptions.STRONG_ONLY.withPhantom(true),
                RetainedOptions.STRONG_ONLY.withFinalizer(true),
                RetainedOptions.STRONG_ONLY.withSoft(true).withWeak(true),
                RetainedOptions.ALL,
        };

        String old = System.getProperty(WorkArrays.PAGE_CACHE_PROPERTY);
        System.setProperty(WorkArrays.PAGE_CACHE_PROPERTY, String.valueOf(32L << 20));
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            long[] reachableSize = new long[cases.length];
            for (int c = 0; c < cases.length; c++) {
                RetainedOptions options = cases[c];
                try (DominatorTree inHeap =
                             DominatorTree.compute(graph, StorageMode.HEAP, options);
                     DominatorTree onDisk =
                             DominatorTree.compute(graph, StorageMode.DISK, options)) {
                    assertTrue(onDisk.spilling());
                    assertEquals(inHeap.reachableCount(), onDisk.reachableCount(),
                            options + ": reachable count");
                    assertEquals(inHeap.totalReachableSize(), onDisk.totalReachableSize(),
                            options + ": total reachable size");
                    assertEquals(inHeap.iterationPasses(), onDisk.iterationPasses(),
                            options + ": CHK iteration passes");
                    for (int oid = 0; oid < objectCount; oid++) {
                        if (inHeap.idomOf(oid) != onDisk.idomOf(oid)) {
                            throw new AssertionError(options + ": object " + oid
                                    + " idom heap=" + inHeap.idomOf(oid)
                                    + ", disk=" + onDisk.idomOf(oid));
                        }
                        if (inHeap.retainedSize(oid) != onDisk.retainedSize(oid)) {
                            throw new AssertionError(options + ": object " + oid
                                    + " retainedSize heap=" + inHeap.retainedSize(oid)
                                    + ", disk=" + onDisk.retainedSize(oid));
                        }
                    }
                    assertArrayEquals(inHeap.topDominators(50), onDisk.topDominators(50),
                            options + ": top 50 dominators");
                    assertArrayEquals(inHeap.topLevelObjects(), onDisk.topLevelObjects(),
                            options + ": top-level dominators");

                    reachableSize[c] = onDisk.totalReachableSize();
                    System.out.printf("  %-24s reachable %,8d, bytes %,14d%n",
                            options, onDisk.reachableCount(), onDisk.totalReachableSize());
                }
            }
            // Enabling additional reference strengths monotonically increases reachable bytes.
            for (int c = 1; c < cases.length; c++) {
                assertTrue(reachableSize[c] > reachableSize[0],
                        cases[c] + " reachable size must exceed STRONG_ONLY");
                assertTrue(reachableSize[c] <= reachableSize[cases.length - 1],
                        cases[c] + " reachable size must not exceed ALL");
            }
            assertEquals(SyntheticHeap.totalShallowSize(objectCount),
                    reachableSize[cases.length - 1],
                    "under ALL strengths every object is reachable from root 0");
        } finally {
            if (old == null) {
                System.clearProperty(WorkArrays.PAGE_CACHE_PROPERTY);
            } else {
                System.setProperty(WorkArrays.PAGE_CACHE_PROPERTY, old);
            }
        }
    }

    @Test
    void handCalculatedSmallGraphMatchesInDiskMode() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("small.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        String old = System.getProperty(WorkArrays.PAGE_CACHE_PROPERTY);
        System.setProperty(WorkArrays.PAGE_CACHE_PROPERTY, String.valueOf(1L << 20));
        try (SnapshotReader reader = SnapshotReader.open(file);
             DominatorTree dom = DominatorTree.compute(reader.heapGraph(), StorageMode.DISK)) {
            for (int oid = 0; oid < TestSnapshotFactory.EXPECTED_IDOM.length; oid++) {
                assertEquals(TestSnapshotFactory.EXPECTED_IDOM[oid], dom.idomOf(oid),
                        "immediate dominator of object " + oid);
                assertEquals(TestSnapshotFactory.EXPECTED_RETAINED[oid], dom.retainedSize(oid),
                        "retained size of object " + oid);
            }
            assertEquals(4080, dom.totalReachableSize());
            assertEquals(8, dom.reachableCount());
            assertArrayEquals(new int[]{0, 6, 7}, dom.topDominators(3));
            assertArrayEquals(new int[]{6, 3, 1, 2}, dom.childrenOf(0));
        } finally {
            if (old == null) {
                System.clearProperty(WorkArrays.PAGE_CACHE_PROPERTY);
            } else {
                System.setProperty(WorkArrays.PAGE_CACHE_PROPERTY, old);
            }
        }
    }
}
