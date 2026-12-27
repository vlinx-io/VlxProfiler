package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.ReverseRefIndex;
import io.vlinx.profiler.engine.objectset.HeapWalker;
import io.vlinx.profiler.engine.objectset.RefEdgeCodec;
import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.HeapPrimitives;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests inspections backed by {@link HeapPrimitives} metadata: duplicate strings and empty collections.
 *
 * <p>Builds a synthetic heap with exact counts ({@link #DUP_GROUPS} duplicate string groups of
 * {@link #DUP_PER_GROUP} instances each, {@link #EMPTY_LISTS} empty {@code ArrayList}s,
 * {@link #NON_EMPTY_LISTS} populated {@code ArrayList}s, and {@link #EMPTY_MAPS} empty {@code HashMap}s)
 * and verifies exact reported object counts and savings bytes.
 */
class PrimitiveInspectionsTest {

    @TempDir
    Path tempDir;

    private static final int STRING_CLS = 0;
    private static final int BYTES_CLS = 1;
    private static final int LIST_CLS = 2;
    private static final int MAP_CLS = 3;
    private static final int HOLDER_CLS = 4;

    private static final int DUP_GROUPS = 3;
    private static final int DUP_PER_GROUP = 10;
    /** Unique strings appearing once; none should be flagged. */
    private static final int UNIQUE_STRINGS = 5;
    private static final int EMPTY_LISTS = 12;
    private static final int NON_EMPTY_LISTS = 4;
    private static final int EMPTY_MAPS = 7;

    /** Each String is 24 bytes and exclusively retains a 24-byte backing byte[] (16-byte header + 8-byte payload). */
    private static final long STRING_SHALLOW = 24;
    private static final long VALUE_SHALLOW = 24;
    private static final long STRING_RETAINED = STRING_SHALLOW + VALUE_SHALLOW;
    private static final long LIST_SHALLOW = 24;
    private static final long MAP_SHALLOW = 48;

    /*
     * Synthetic heap layout:
     *   0 Holder(32) [GC root] -> all String, ArrayList, and HashMap instances
     *   Each String -> its own backing byte[] (unshared, so each String retains 24 + 24 = 48 bytes)
     *   Empty ArrayList / HashMap instances have no outgoing references
     */
    private Path writeHeap(boolean withPrimitives) throws IOException {
        Path file = tempDir.resolve("primitive-" + withPrimitives + ".vlxsnap");
        int dupTotal = DUP_GROUPS * DUP_PER_GROUP;
        int stringTotal = dupTotal + UNIQUE_STRINGS;
        int firstString = 1;
        int firstValue = firstString + stringTotal;
        int firstEmptyList = firstValue + stringTotal;
        int firstFullList = firstEmptyList + EMPTY_LISTS;
        int firstEmptyMap = firstFullList + NON_EMPTY_LISTS;
        int objectCount = firstEmptyMap + EMPTY_MAPS;

        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("heap.primitives", String.valueOf(withPrimitives));
            assertEquals(STRING_CLS, w.internClass("java/lang/String", "bootstrap", 24, -1, 0));
            assertEquals(BYTES_CLS, w.internClass("[B", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY | ClassTable.FLAG_PRIMITIVE_ARRAY));
            assertEquals(LIST_CLS, w.internClass("java/util/ArrayList", "bootstrap", 24, -1, 0));
            assertEquals(MAP_CLS, w.internClass("java/util/HashMap", "bootstrap", 48, -1, 0));
            assertEquals(HOLDER_CLS, w.internClass("com/demo/Holder", "app", 32, -1, 0));

            int[] classOf = new int[objectCount];
            long[] shallow = new long[objectCount];
            int[][] refs = new int[objectCount][];

            // Holder references only the String and collection instances, not the backing byte[] arrays,
            // so each String dominates its backing byte[] just as in a real heap.
            int[] held = new int[stringTotal + EMPTY_LISTS + NON_EMPTY_LISTS + EMPTY_MAPS];
            int at = 0;
            for (int i = 0; i < stringTotal; i++) {
                held[at++] = firstString + i;
            }
            for (int i = firstEmptyList; i < objectCount; i++) {
                held[at++] = i;
            }
            classOf[0] = HOLDER_CLS;
            shallow[0] = 32;
            refs[0] = held;

            for (int i = 0; i < stringTotal; i++) {
                classOf[firstString + i] = STRING_CLS;
                shallow[firstString + i] = STRING_SHALLOW;
                refs[firstString + i] = new int[]{firstValue + i};
                classOf[firstValue + i] = BYTES_CLS;
                shallow[firstValue + i] = VALUE_SHALLOW;
                refs[firstValue + i] = new int[0];
            }
            for (int i = 0; i < EMPTY_LISTS + NON_EMPTY_LISTS; i++) {
                classOf[firstEmptyList + i] = LIST_CLS;
                shallow[firstEmptyList + i] = LIST_SHALLOW;
                refs[firstEmptyList + i] = new int[0];
            }
            for (int i = 0; i < EMPTY_MAPS; i++) {
                classOf[firstEmptyMap + i] = MAP_CLS;
                shallow[firstEmptyMap + i] = MAP_SHALLOW;
                refs[firstEmptyMap + i] = new int[0];
            }

            long totalRefs = 0;
            for (int[] out : refs) {
                totalRefs += out.length;
            }
            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(objectCount)) {
                long refStart = 0;
                for (int i = 0; i < objectCount; i++) {
                    ow.add(classOf[i], shallow[i], refStart, refs[i].length,
                            i == 0 ? HeapGraph.FLAG_GC_ROOT : 0);
                    refStart += refs[i].length;
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(totalRefs)) {
                for (int[] out : refs) {
                    for (int to : out) {
                        rw.add(to, VlxFormat.REF_FIELD, 0);
                    }
                }
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, -1, -1);
            }

            if (withPrimitives) {
                // Records must be written in ascending objectId order: strings first, then collections.
                Map<Long, String> samples = new LinkedHashMap<>();
                int records = stringTotal + EMPTY_LISTS + NON_EMPTY_LISTS + EMPTY_MAPS;
                try (SnapshotWriter.HeapPrimitiveWriter pw = w.beginHeapPrimitives(records)) {
                    for (int i = 0; i < stringTotal; i++) {
                        long hash;
                        if (i < dupTotal) {
                            hash = 1000 + i / DUP_PER_GROUP;   // Shared hash within each duplicate group
                        } else {
                            hash = 9000 + i;                    // Distinct hash per unique string
                        }
                        pw.add(firstString + i, 8, hash);
                    }
                    for (int i = 0; i < EMPTY_LISTS; i++) {
                        pw.add(firstEmptyList + i, 0, 0);
                    }
                    for (int i = 0; i < NON_EMPTY_LISTS; i++) {
                        pw.add(firstFullList + i, 3, 0);
                    }
                    for (int i = 0; i < EMPTY_MAPS; i++) {
                        pw.add(firstEmptyMap + i, 0, 0);
                    }
                }
                for (int g = 0; g < DUP_GROUPS; g++) {
                    samples.put(1000L + g, "dup-sample-" + g);
                }
                w.putHeapStringSamples(samples);
            }
        }
        return file;
    }

    private interface Body {
        void run(Inspections inspections) throws Exception;
    }

    private void onHeap(boolean withPrimitives, Body body) throws Exception {
        Path file = writeHeap(withPrimitives);
        try (SnapshotReader reader = SnapshotReader.open(file);
             HeapGraph graph = reader.heapGraph();
             DominatorTree dominators = DominatorTree.compute(graph, StorageMode.HEAP)) {
            HeapPrimitives primitives = reader.heapPrimitives();
            InspectionContext context = new InspectionContext(graph, dominators,
                    RefEdgeCodec.detect(graph), InspectionOptions.defaults().withMinSavingsBytes(0),
                    primitives);
            body.run(new Inspections(context));
        }
    }

    private static InspectionReport report(Inspections inspections, String id) {
        InspectionReport r = inspections.report(id);
        assertNotNull(r, "Missing inspection: " + id);
        return r;
    }

    @Test
    void duplicateStringsGroupedIntoThreeFindingsOfTenInstancesEach() throws Exception {
        onHeap(true, inspections -> {
            InspectionReport r = report(inspections, "duplicate-strings");
            assertTrue(r.available(), r.unavailableReason());
            assertEquals(DUP_GROUPS, r.findings().size(), "Unique strings must not be reported");
            for (Finding f : r.findings()) {
                assertEquals(DUP_PER_GROUP, f.objectCount());
                // Deduplicating keeps 1 instance and saves (10 - 1) * (24 + 24) bytes
                assertEquals((DUP_PER_GROUP - 1) * STRING_RETAINED, f.savingsBytes());
                assertEquals(DUP_PER_GROUP * STRING_SHALLOW, f.shallowBytes());
                assertTrue(f.title().contains("dup-sample-"), "Title should include sample text: " + f.title());
            }
        });
    }

    @Test
    void emptyCollectionsReportsExactCountsPerCollectionClass() throws Exception {
        onHeap(true, inspections -> {
            InspectionReport r = report(inspections, "empty-collections");
            assertTrue(r.available(), r.unavailableReason());
            assertEquals(2, r.findings().size());
            long lists = 0;
            long maps = 0;
            for (Finding f : r.findings()) {
                if (f.title().contains("ArrayList")) {
                    lists = f.objectCount();
                    assertEquals(EMPTY_LISTS * LIST_SHALLOW, f.savingsBytes());
                } else if (f.title().contains("HashMap")) {
                    maps = f.objectCount();
                    assertEquals(EMPTY_MAPS * MAP_SHALLOW, f.savingsBytes());
                }
            }
            assertEquals(EMPTY_LISTS, lists, "Non-empty lists must not be counted");
            assertEquals(EMPTY_MAPS, maps);
        });
    }

    @Test
    void missingPrimitiveDataMarksInspectionsUnavailableWithAgentOptionHint() throws Exception {
        onHeap(false, inspections -> {
            for (String id : new String[]{"duplicate-strings", "empty-collections"}) {
                InspectionReport r = report(inspections, id);
                assertFalse(r.available(), id + " should be unavailable without primitive metadata");
                assertTrue(r.unavailableReason().contains("heap.primitives"),
                        "Reason should mention required capture option: " + r.unavailableReason());
                assertTrue(r.findings().isEmpty());
            }
            // Structural inspections remain available without heap.primitives
            assertTrue(report(inspections, "large-arrays").available());
            assertTrue(report(inspections, "sparse-arrays").available());
        });
    }

    @Test
    void recordedArrayLengthsMarkLengthAsExact() throws Exception {
        onHeap(true, inspections -> assertTrue(inspections.context().arrayLengthIsExact()));
        onHeap(false, inspections -> assertFalse(inspections.context().arrayLengthIsExact()));
    }

    @Test
    void primitiveInspectionFindingsDrillDownInHeapWalker() throws Exception {
        onHeap(true, inspections -> {
            InspectionContext context = inspections.context();
            try (ReverseRefIndex reverse = ReverseRefIndex.build(context.graph());
                 HeapWalker walker = new HeapWalker(context.graph(), context.dominators(),
                         reverse, StorageMode.HEAP)) {
                walker.findingResolver(inspections);
                for (String id : new String[]{"duplicate-strings", "empty-collections"}) {
                    List<Finding> findings = report(inspections, id).findings();
                    assertFalse(findings.isEmpty(), id + " should produce findings");
                    for (Finding f : findings) {
                        List<HeapWalker.ChainStep> chain = walker.describe(f.walkerSpec());
                        assertEquals(f.objectIds().length,
                                chain.get(chain.size() - 1).objectCount(), f.walkerSpec());
                    }
                }
            }
        });
    }
}
