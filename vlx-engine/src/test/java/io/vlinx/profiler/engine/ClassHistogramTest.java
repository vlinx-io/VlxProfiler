package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tests for {@link ClassHistogram} using hand-calculated values from {@link TestSnapshotFactory#sampleHeap()}. */
class ClassHistogramTest {

    @TempDir
    Path tempDir;

    @Test
    void aggregatesInstanceCountsAndShallowSizesByClass() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            ClassHistogram histogram = ClassHistogram.compute(reader.heapGraph());
            ClassHistogram.Entry node = histogram.ofClassName("com.example.Node");
            assertNotNull(node);
            assertEquals(6, node.instanceCount(), "objects 0 through 5 are six Node instances");
            assertEquals(16 + 32 + 64 + 128 + 256 + 512, node.shallowSize());

            ClassHistogram.Entry big = histogram.ofClassName("com.example.Big");
            assertEquals(2, big.instanceCount());
            assertEquals(1024 + 2048, big.shallowSize());

            assertEquals(9, histogram.totalInstances());
            assertEquals(4088, histogram.totalShallowSize(), "includes the unreachable orphan object");
            assertEquals(0, node.retainedSizeSum(), "retained size is 0 when no DominatorTree is provided");
        }
    }

    @Test
    void sortsEntriesByDescendingShallowSize() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            ClassHistogram histogram = ClassHistogram.compute(reader.heapGraph());
            List<ClassHistogram.Entry> entries = histogram.entries();
            assertEquals(3, entries.size());
            assertEquals("com.example.Big", entries.get(0).className(), "3072 bytes is largest");
            assertEquals("com.example.Node", entries.get(1).className());
            assertEquals("com.example.Orphan", entries.get(2).className());
            assertEquals(1, histogram.topByShallow(1).size());
        }
    }

    @Test
    void retainedSizeSumIsUpperBoundWhileRetainedSetSizeIsExact() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            ClassHistogram histogram = ClassHistogram.compute(reader.heapGraph(), dom);

            // The six Node instances have individual retained sizes 4080, 288, 64, 640, 256, 512 -> sum 5840,
            // which exceeds the entire heap because nested retained subtrees are counted multiple times.
            assertEquals(5840, histogram.ofClassName("com.example.Node").retainedSizeSum());
            // Exact retained set: Node 0 dominates the entire live heap (4080 bytes).
            int nodeClassId = histogram.ofClassName("com.example.Node").classId();
            assertEquals(4080, histogram.retainedSetSize(nodeClassId));

            int bigClassId = histogram.ofClassName("com.example.Big").classId();
            assertEquals(3072, histogram.retainedSetSize(bigClassId), "objects 6 and 7 total 3072 bytes");
            assertEquals(5120, histogram.ofClassName("com.example.Big").retainedSizeSum());

            int orphanClassId = histogram.ofClassName("com.example.Orphan").classId();
            assertEquals(0, histogram.retainedSetSize(orphanClassId), "unreachable objects retain 0 live bytes");
        }
    }

    @Test
    void topByRetainedRanksClassesByRetainedSizeSum() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTree dom = DominatorTree.compute(reader.heapGraph());
            ClassHistogram histogram = ClassHistogram.compute(reader.heapGraph(), dom);
            List<ClassHistogram.Entry> top = histogram.topByRetained(2);
            assertEquals("com.example.Node", top.get(0).className(), "retained sum 5840 ranks first");
            assertEquals("com.example.Big", top.get(1).className());
        }
    }

    @Test
    void retainedSetSizeRequiresDominatorTree() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            ClassHistogram histogram = ClassHistogram.compute(reader.heapGraph());
            assertThrows(IllegalStateException.class, () -> histogram.retainedSetSize(0));
            assertNull(histogram.ofClassName("com.example.NotThere"));
        }
    }
}
