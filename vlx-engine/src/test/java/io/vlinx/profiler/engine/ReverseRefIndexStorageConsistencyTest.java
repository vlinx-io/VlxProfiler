package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.engine.store.WorkArrays;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link ReverseRefIndex} produces bit-for-bit identical predecessor lists under
 * disk-spilling storage ({@link StorageMode#DISK} with a 16 MB page cache forcing real page
 * eviction) and in-heap storage ({@link StorageMode#HEAP}) on a 1,000,000-object graph.
 */
class ReverseRefIndexStorageConsistencyTest {

    @TempDir
    Path tempDir;

    @Test
    void diskAndHeapPredecessorListsMatchAcrossOneMillionObjects() throws IOException {
        int objectCount = 1_000_000;
        Path file = tempDir.resolve("reverse-consistency.vlxsnap");
        SyntheticHeap.write(file, objectCount, 8, 2, 20260819L);

        String oldCache = System.getProperty(WorkArrays.PAGE_CACHE_PROPERTY);
        System.setProperty(WorkArrays.PAGE_CACHE_PROPERTY, String.valueOf(16L << 20));
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            assertEquals(objectCount, graph.objectCount());

            long heapStart = System.nanoTime();
            long diskMillis;
            try (WorkArrays heapArrays = WorkArrays.open(objectCount, StorageMode.HEAP);
                 ReverseRefIndex inHeap = ReverseRefIndex.build(graph, heapArrays)) {
                long heapMillis = (System.nanoTime() - heapStart) / 1_000_000;

                long diskStart = System.nanoTime();
                try (WorkArrays diskArrays = WorkArrays.open(objectCount, StorageMode.DISK);
                     ReverseRefIndex onDisk = ReverseRefIndex.build(graph, diskArrays)) {
                    diskMillis = (System.nanoTime() - diskStart) / 1_000_000;
                    assertTrue(diskArrays.spilling(), "Disk mode must spill to disk to exercise paging");

                    long totalPreds = 0;
                    for (int id = 0; id < objectCount; id++) {
                        int expected = inHeap.predecessorCount(id);
                        assertEquals(expected, onDisk.predecessorCount(id),
                                "Predecessor count mismatch for object " + id);
                        assertArrayEquals(inHeap.predecessorsOf(id), onDisk.predecessorsOf(id),
                                "Predecessor list mismatch for object " + id);
                        totalPreds += expected;
                    }
                    assertEquals(graph.refCount(), totalPreds,
                            "Total predecessors across all objects must equal total reference edges");

                    System.out.printf("""
                                    [ReverseRefIndex Consistency] %,d objects, %,d edges
                                      In-heap: %,d ms
                                      On-disk: %,d ms (%s)
                                      Every object's predecessor list verified identically
                                    """,
                            objectCount, graph.refCount(), heapMillis, diskMillis,
                            diskArrays.summary());
                }
            }
        } finally {
            if (oldCache == null) {
                System.clearProperty(WorkArrays.PAGE_CACHE_PROPERTY);
            } else {
                System.setProperty(WorkArrays.PAGE_CACHE_PROPERTY, oldCache);
            }
        }
    }
}
