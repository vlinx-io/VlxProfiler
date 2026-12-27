package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.ReverseRefIndex;
import io.vlinx.profiler.engine.objectset.HeapWalker;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests structural heap inspections and the {@link Inspections} runner against exact hand-calculated counts.
 *
 * <p>Builds a synthetic heap containing known quantities of three waste categories: two 2 MB
 * {@code byte[]} arrays, three 10%-filled {@code Object[1000]} arrays, and one thread holding a
 * 512 KB {@code ThreadLocal} payload, then verifies exact finding counts and byte totals.
 */
class InspectionsTest {

    @TempDir
    Path tempDir;

    // Class IDs matching the internClass order in writeHeap()
    private static final int BYTES_CLS = 0;
    private static final int OBJ_ARRAY_CLS = 1;
    private static final int LEAF_CLS = 2;
    private static final int THREAD_CLS = 3;
    private static final int TL_MAP_CLS = 4;
    private static final int TL_ENTRY_ARRAY_CLS = 5;
    private static final int TL_ENTRY_CLS = 6;
    private static final int HOLDER_CLS = 7;

    /** Compressed oops layout: 16-byte array header, 4-byte reference width. */
    private static final int HEADER = 16;
    private static final int WIDTH = 4;

    private static final long BIG = 2L * 1024 * 1024;
    /** ThreadLocal byte[] kept below 1 MB so it does not overlap with LargeArrayInspection at default threshold. */
    private static final long THREAD_LOCAL_BYTES = 512 * 1024;
    private static final int SPARSE_COUNT = 3;
    private static final int SPARSE_CAPACITY = 1000;
    private static final int SPARSE_FILLED = 100;
    private static final long SPARSE_SHALLOW = HEADER + (long) SPARSE_CAPACITY * WIDTH;

    /*
     * Synthetic heap graph (arrows indicate outgoing references):
     *
     *   0 Holder(32) -+-> 1  byte[](2 MB)               large array
     *   [GC root]     +-> 2  byte[](2 MB)               large array
     *                 +-> 3  Object[1000] (100 filled)  sparse
     *                 +-> 4  Object[1000] (100 filled)  sparse
     *                 +-> 5  Object[1000] (100 filled)  sparse
     *                 +-> 6  Object[100]  (100 filled)  full, should not be flagged
     *   Elements of 3..6 all point to 7..106 (100 Leaf(16) instances)
     *
     *   107 Thread(48) -> 108 ThreadLocalMap(24) -> 109 Entry[2](24)
     *                                               -> 110 Entry(32) -> 111 byte[](512 KB)
     *   [GC root, ROOT_THREAD_OBJECT]
     */
    private Path writeHeap() throws IOException {
        Path file = tempDir.resolve("inspection.vlxsnap");
        int leafCount = SPARSE_FILLED;
        int firstLeaf = 7;
        int thread = firstLeaf + leafCount;          // 107
        int tlMap = thread + 1;                      // 108
        int entryArray = thread + 2;                 // 109
        int entry = thread + 3;                      // 110
        int tlValue = thread + 4;                    // 111
        int objectCount = tlValue + 1;               // 112

        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21");
            assertEquals(BYTES_CLS, w.internClass("[B", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY | ClassTable.FLAG_PRIMITIVE_ARRAY));
            assertEquals(OBJ_ARRAY_CLS, w.internClass("[Ljava/lang/Object;", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY));
            assertEquals(LEAF_CLS, w.internClass("com/demo/Leaf", "app", 16, -1, 0));
            assertEquals(THREAD_CLS, w.internClass("java/lang/Thread", "bootstrap", 48, -1, 0));
            assertEquals(TL_MAP_CLS, w.internClass("java/lang/ThreadLocal$ThreadLocalMap",
                    "bootstrap", 24, -1, 0));
            assertEquals(TL_ENTRY_ARRAY_CLS, w.internClass(
                    "[Ljava/lang/ThreadLocal$ThreadLocalMap$Entry;", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY));
            assertEquals(TL_ENTRY_CLS, w.internClass("java/lang/ThreadLocal$ThreadLocalMap$Entry",
                    "bootstrap", 32, -1, 0));
            assertEquals(HOLDER_CLS, w.internClass("com/demo/Holder", "app", 32, -1, 0));

            int[] classOf = new int[objectCount];
            long[] shallow = new long[objectCount];
            int[][] refs = new int[objectCount][];

            classOf[0] = HOLDER_CLS;
            shallow[0] = 32;
            refs[0] = new int[]{1, 2, 3, 4, 5, 6};

            classOf[1] = BYTES_CLS;
            shallow[1] = BIG;
            refs[1] = new int[0];
            classOf[2] = BYTES_CLS;
            shallow[2] = BIG;
            refs[2] = new int[0];

            int[] filled = new int[SPARSE_FILLED];
            for (int i = 0; i < SPARSE_FILLED; i++) {
                filled[i] = firstLeaf + i;
            }
            for (int i = 3; i <= 5; i++) {
                classOf[i] = OBJ_ARRAY_CLS;
                shallow[i] = SPARSE_SHALLOW;
                refs[i] = filled;
            }
            // Full array: capacity equals filled count, enabling ArrayShape to calibrate compressed oops.
            classOf[6] = OBJ_ARRAY_CLS;
            shallow[6] = HEADER + (long) SPARSE_FILLED * WIDTH;
            refs[6] = filled;

            for (int i = 0; i < leafCount; i++) {
                classOf[firstLeaf + i] = LEAF_CLS;
                shallow[firstLeaf + i] = 16;
                refs[firstLeaf + i] = new int[0];
            }

            classOf[thread] = THREAD_CLS;
            shallow[thread] = 48;
            refs[thread] = new int[]{tlMap};
            classOf[tlMap] = TL_MAP_CLS;
            shallow[tlMap] = 24;
            refs[tlMap] = new int[]{entryArray};
            classOf[entryArray] = TL_ENTRY_ARRAY_CLS;
            shallow[entryArray] = HEADER + 2L * WIDTH;
            refs[entryArray] = new int[]{entry};
            classOf[entry] = TL_ENTRY_CLS;
            shallow[entry] = 32;
            refs[entry] = new int[]{tlValue};
            classOf[tlValue] = BYTES_CLS;
            shallow[tlValue] = THREAD_LOCAL_BYTES;
            refs[tlValue] = new int[0];

            long totalRefs = 0;
            for (int[] out : refs) {
                totalRefs += out.length;
            }

            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(objectCount)) {
                long refStart = 0;
                for (int i = 0; i < objectCount; i++) {
                    int flags = (i == 0 || i == thread) ? HeapGraph.FLAG_GC_ROOT : 0;
                    ow.add(classOf[i], shallow[i], refStart, refs[i].length, flags);
                    refStart += refs[i].length;
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(totalRefs)) {
                for (int i = 0; i < objectCount; i++) {
                    boolean array = classOf[i] == OBJ_ARRAY_CLS || classOf[i] == TL_ENTRY_ARRAY_CLS;
                    for (int to : refs[i]) {
                        rw.add(to, array ? VlxFormat.REF_ARRAY_ELEMENT : VlxFormat.REF_FIELD, 0);
                    }
                }
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, -1, -1);
                rr.add(thread, VlxFormat.ROOT_THREAD_OBJECT, -1, -1);
            }
        }
        return file;
    }

    private interface Body {
        void run(Inspections inspections, HeapGraph graph, DominatorTree dominators) throws Exception;
    }

    private void onHeap(Body body) throws Exception {
        onHeap(InspectionOptions.defaults(), body);
    }

    private void onHeap(InspectionOptions options, Body body) throws Exception {
        Path file = writeHeap();
        try (SnapshotReader reader = SnapshotReader.open(file);
             HeapGraph graph = reader.heapGraph();
             DominatorTree dominators = DominatorTree.compute(graph, StorageMode.HEAP)) {
            InspectionContext context = new InspectionContext(graph, dominators,
                    RefEdgeCodec.detect(graph), options);
            body.run(new Inspections(context), graph, dominators);
        }
    }

    private static InspectionReport report(Inspections inspections, String id) {
        InspectionReport r = inspections.report(id);
        assertNotNull(r, "Missing inspection: " + id);
        return r;
    }

    @Test
    void arrayShapeCalibratesCompressedOopsFromFullArray() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            ArrayShape shape = inspections.context().arrayShape();
            assertTrue(shape.calibrated(), "Full array in heap should allow calibration");
            assertTrue(shape.compressedOops());
            assertEquals(HEADER, shape.header());
            assertEquals(WIDTH, shape.elementWidth());
            // Estimated capacity must match the actual capacity used when building the heap
            assertEquals(SPARSE_CAPACITY, shape.capacityOf(SPARSE_SHALLOW));
        });
    }

    @Test
    void nullSlotsDoNotEmitArrayElementEdges() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            // Premise of sparse array detection: a 1000-slot array with 100 non-null elements
            // emits exactly 100 REF_ARRAY_ELEMENT edges.
            assertEquals(SPARSE_FILLED, inspections.context().arrayElementCount(3));
            assertEquals(SPARSE_FILLED, inspections.context().arrayElementCount(6));
        });
    }

    @Test
    void largeArraysReportsOnlyArraysAboveThreshold() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            InspectionReport r = report(inspections, "large-arrays");
            assertTrue(r.available());
            // Two 2 MB byte[] arrays exceed the 1 MB threshold; the 512 KB ThreadLocal byte[] does not.
            assertEquals(1, r.findings().size());
            Finding f = r.findings().get(0);
            assertEquals(2, f.objectCount());
            assertEquals(2 * BIG, f.shallowBytes());
            assertEquals(2 * BIG, f.savingsBytes());
            assertEquals(0, f.index());
            assertEquals("inspection:large-arrays/0", f.walkerSpec());
            assertFalse(f.truncated());
        });
    }

    @Test
    void loweringLargeArrayThresholdIncludesThreadLocalArray() throws Exception {
        onHeap(InspectionOptions.defaults().withLargeArrayBytes(1024), (inspections, g, d) -> {
            Finding f = report(inspections, "large-arrays").findings().get(0);
            assertEquals(3, f.objectCount());
            assertEquals(2 * BIG + THREAD_LOCAL_BYTES, f.savingsBytes());
        });
    }

    @Test
    void sparseArraysReportsOnlyUnderfilledArrays() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            InspectionReport r = report(inspections, "sparse-arrays");
            assertEquals(1, r.findings().size(), "Only Object[] is sparse");
            Finding f = r.findings().get(0);
            assertEquals(SPARSE_COUNT, f.objectCount(), "Full array must not be included");
            // Each sparse array has 900 empty slots at 4 bytes per slot
            long expected = (long) SPARSE_COUNT * (SPARSE_CAPACITY - SPARSE_FILLED) * WIDTH;
            assertEquals(expected, f.savingsBytes());
            assertEquals((long) SPARSE_COUNT * SPARSE_SHALLOW, f.shallowBytes());
        });
    }

    @Test
    void threadLocalInspectionReportsRetainedHalfMegabytePayload() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            InspectionReport r = report(inspections, "thread-local");
            assertTrue(r.available());
            // Only byte[] exceeds minSavingsBytes; Map, Entry[], and Entry total only 80 bytes.
            assertEquals(1, r.findings().size());
            Finding f = r.findings().get(0);
            assertEquals(1, f.objectCount());
            assertEquals(THREAD_LOCAL_BYTES, f.savingsBytes());
            assertTrue(f.title().contains("byte[]"), "Title should include class name: " + f.title());
        });
    }

    @Test
    void unavailableInspectionExplainsReasonInsteadOfReportingZeroFindings() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            InspectionReport r = InspectionReport.unavailable(new ThreadLocalInspection(), "No instances");
            assertFalse(r.available());
            assertEquals("No instances", r.unavailableReason());
            assertTrue(r.findings().isEmpty());
        });
    }

    @Test
    void findingsAreSortedBySavingsDescendingWithContiguousIndices() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            for (InspectionReport r : inspections.runAll()) {
                long previous = Long.MAX_VALUE;
                for (int i = 0; i < r.findings().size(); i++) {
                    Finding f = r.findings().get(i);
                    assertEquals(i, f.index(), "Indices must be contiguous for URL addressing");
                    assertTrue(f.savingsBytes() <= previous, "Findings must be sorted descending by savings");
                    previous = f.savingsBytes();
                }
            }
        });
    }

    @Test
    void runningTwiceProducesIdenticalResults() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            List<InspectionReport> first = inspections.runAll();
            List<InspectionReport> second = inspections.runAll();
            assertEquals(first.toString(), second.toString());
            for (int i = 0; i < first.size(); i++) {
                assertEquals(first.get(i).findings(), second.get(i).findings());
            }
        });
    }

    @Test
    void everyFindingDrillsDownInHeapWalker() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            try (ReverseRefIndex reverse = ReverseRefIndex.build(graph);
                 HeapWalker walker = new HeapWalker(graph, dominators, reverse, StorageMode.HEAP)) {
                walker.findingResolver(inspections);
                int checked = 0;
                for (InspectionReport r : inspections.runAll()) {
                    for (Finding f : r.findings()) {
                        List<HeapWalker.ChainStep> chain = walker.describe(f.walkerSpec());
                        assertEquals(1, chain.size());
                        HeapWalker.ChainStep step = chain.get(0);
                        assertEquals(f.objectIds().length, step.objectCount(),
                                f.walkerSpec() + " drill-down count must match finding object IDs");
                        assertEquals(f.shallowBytes(), step.shallowSize());
                        assertEquals(f.title(), step.title(), "Chain step should display finding title");
                        checked++;
                    }
                }
                assertTrue(checked >= 3, "Expected at least 3 findings across inspections, checked " + checked);
            }
        });
    }

    @Test
    void heapWalkerWithoutResolverRejectsInspectionStep() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            try (ReverseRefIndex reverse = ReverseRefIndex.build(graph);
                 HeapWalker walker = new HeapWalker(graph, dominators, reverse, StorageMode.HEAP)) {
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> walker.describe("inspection:large-arrays/0"));
                assertTrue(e.getMessage().contains("Inspections"), e.getMessage());
            }
        });
    }

    @Test
    void invalidFindingArgumentsReportSpecificErrors() throws Exception {
        onHeap((inspections, graph, dominators) -> {
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> inspections.findingOf("large-arrays")).getMessage()
                    .contains("<inspection-id>/<finding-index>"));
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> inspections.findingOf("no-such-inspection/0")).getMessage()
                    .contains("Unknown inspection"));
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> inspections.findingOf("large-arrays/99")).getMessage()
                    .contains("index out of range: 99"));
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> inspections.findingOf("large-arrays/x")).getMessage()
                    .contains("not an integer"));
        });
    }
}
