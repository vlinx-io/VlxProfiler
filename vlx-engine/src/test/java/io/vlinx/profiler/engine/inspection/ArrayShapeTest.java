package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.objectset.RefEdgeCodec;
import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ArrayShape} layout calibration across compressed-oops and wide-reference heaps.
 *
 * <p>Verifying both layouts prevents hardcoding 4-byte references: heaps above 32 GB disable
 * compressed oops automatically, and misguessing element width by 2x inverts sparse-array ratios.
 */
class ArrayShapeTest {

    @TempDir
    Path tempDir;

    private static final int ARRAY_CLS = 0;
    private static final int LEAF_CLS = 1;

    /**
     * Writes a synthetic heap snapshot containing reference arrays sized with {@code header} and {@code width}.
     *
     * @param fillFully whether arrays are completely filled (providing exact-capacity calibration matches)
     */
    private Path writeHeap(int header, int width, boolean fillFully) throws IOException {
        Path file = tempDir.resolve("shape-" + header + "-" + width + "-" + fillFully + ".vlxsnap");
        int leafCount = 40;
        int arrayCount = 6;
        int firstLeaf = arrayCount;
        int objectCount = arrayCount + leafCount;

        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21");
            assertEquals(ARRAY_CLS, w.internClass("[Ljava/lang/Object;", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY));
            assertEquals(LEAF_CLS, w.internClass("com/demo/Leaf", "app", 16, -1, 0));

            int[] leaves = new int[leafCount];
            for (int i = 0; i < leafCount; i++) {
                leaves[i] = firstLeaf + i;
            }
            int filled = fillFully ? leafCount : leafCount / 4;
            int[] used = new int[filled];
            System.arraycopy(leaves, 0, used, 0, filled);
            // Full arrays have capacity == filled; sparse arrays have capacity == 4 * filled
            long shallow = header + (long) (fillFully ? filled : filled * 4) * width;

            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(objectCount)) {
                long refStart = 0;
                for (int i = 0; i < arrayCount; i++) {
                    ow.add(ARRAY_CLS, shallow, refStart, filled, i == 0 ? HeapGraph.FLAG_GC_ROOT : 0);
                    refStart += filled;
                }
                for (int i = 0; i < leafCount; i++) {
                    ow.add(LEAF_CLS, 16, refStart, 0, 0);
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs((long) arrayCount * filled)) {
                for (int i = 0; i < arrayCount; i++) {
                    for (int to : used) {
                        rw.add(to, VlxFormat.REF_ARRAY_ELEMENT, 0);
                    }
                }
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, -1, -1);
            }
        }
        return file;
    }

    private ArrayShape shapeOf(int header, int width, boolean fillFully) throws IOException {
        Path file = writeHeap(header, width, fillFully);
        try (SnapshotReader reader = SnapshotReader.open(file);
             HeapGraph graph = reader.heapGraph();
             DominatorTree dominators = DominatorTree.compute(graph, StorageMode.HEAP)) {
            InspectionContext context = new InspectionContext(graph, dominators,
                    RefEdgeCodec.detect(graph), InspectionOptions.defaults());
            return ArrayShape.calibrate(context);
        }
    }

    @Test
    void compressedOopsHeapCalibratesToHeader16Width4() throws IOException {
        ArrayShape shape = shapeOf(16, 4, true);
        assertTrue(shape.calibrated());
        assertTrue(shape.compressedOops());
        assertEquals(16, shape.header());
        assertEquals(4, shape.elementWidth());
    }

    @Test
    void wideReferenceHeapCalibratesToHeader24Width8() throws IOException {
        // Full wide arrays have shallow size 24 + n*8; compressed formula overestimates capacity > 2x and never hits exact match
        ArrayShape shape = shapeOf(24, 8, true);
        assertTrue(shape.calibrated());
        assertFalse(shape.compressedOops());
        assertEquals(24, shape.header());
        assertEquals(8, shape.elementWidth());
    }

    @Test
    void fallsBackToUncalibratedCompressedOopsWithoutFullArrays() throws IOException {
        ArrayShape shape = shapeOf(16, 4, false);
        assertTrue(shape.compressedOops());
        assertFalse(shape.calibrated(), "Must not claim calibration without exact or disqualifying evidence");
    }

    @Test
    void inferredCapacityMatchesArrayLength() {
        ArrayShape compressed = ArrayShape.compressed();
        assertEquals(1000, compressed.capacityOf(16 + 1000L * 4));
        assertEquals(0, compressed.capacityOf(16));
        assertEquals(0, compressed.capacityOf(8), "Shallow size smaller than header must clamp to 0");

        ArrayShape wide = ArrayShape.wide();
        assertEquals(1000, wide.capacityOf(24 + 1000L * 8));
    }
}
