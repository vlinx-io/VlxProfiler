package io.vlinx.profiler.engine.objectset;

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
 * Tests {@link RefEdgeCodec} decoding across all three generations of snapshot reference edge formats:
 *
 * <ol>
 *   <li><b>Swapped bit order</b>: pre-2026-08-25 native agent packing kind in the high 8 bits;
 *   <li><b>Canonical bit order with raw JVMTI field ordinals</b>: {@code agent.version} present
 *       without {@code heap.refFieldNames};
 *   <li><b>Canonical bit order with resolved string-pool field names</b>.
 * </ol>
 */
class RefEdgeCodecTest {

    @TempDir
    Path dir;

    /** Legacy native agent packing: kind in high 8 bits, field index in low 24 bits. */
    private static int agentPacked(int kind, int nameIdx) {
        return (kind << 24) | (nameIdx & 0xFFFFFF);
    }

    private Path writeHeap(Path file, boolean agentLayout) throws IOException {
        return writeHeap(file, agentLayout, null, false);
    }

    /**
     * @param agentLayout  when {@code true}, simulates pre-2026-08-25 swapped packing
     * @param fieldNames   value for {@code heap.refFieldNames} META entry, or {@code null} to omit
     * @param fromAgent    whether to write {@code agent.version} META entry
     */
    private Path writeHeap(Path file, boolean agentLayout, String fieldNames, boolean fromAgent)
            throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.1");
            if (fromAgent) {
                w.putMeta("agent.version", "0.1.0");
            }
            if (fieldNames != null) {
                w.putMeta("heap.refFieldNames", fieldNames);
            }
            int holder = w.internClass("com/demo/Holder", "app", 32, -1, 0);
            int array = w.internClass("[Ljava/lang/Object;", "bootstrap", 0, -1, ClassTable.FLAG_ARRAY);
            int bytes = w.internClass("[B", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY | ClassTable.FLAG_PRIMITIVE_ARRAY);
            int field = w.internString("data");

            // 0 Holder -[field data]-> 1 Object[] -[array element]-> 2 byte[]
            int[] classOf = {holder, array, bytes};
            long[] shallow = {32, 40, 1024};
            int[][] refs = {{1}, {2}, {}};

            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(3)) {
                long start = 0;
                for (int i = 0; i < 3; i++) {
                    ow.add(classOf[i], shallow[i], start, refs[i].length,
                            i == 0 ? HeapGraph.FLAG_GC_ROOT : 0);
                    start += refs[i].length;
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(2)) {
                if (agentLayout) {
                    int p1 = agentPacked(VlxFormat.REF_FIELD, field);
                    int p2 = agentPacked(VlxFormat.REF_ARRAY_ELEMENT, 0);
                    rw.add(1, p1 & 0xFF, p1 >>> 8);
                    rw.add(2, p2 & 0xFF, p2 >>> 8);
                } else {
                    rw.add(1, VlxFormat.REF_FIELD, field);
                    rw.add(2, VlxFormat.REF_ARRAY_ELEMENT, 0);
                }
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
            }
        }
        return file;
    }

    @Test
    void canonicalSnapshotDecodesPerSpecification() throws Exception {
        Path file = writeHeap(dir.resolve("java.vlxsnap"), false);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            RefEdgeCodec codec = RefEdgeCodec.detect(graph);
            assertFalse(codec.swapped());
            assertEquals(VlxFormat.REF_FIELD, codec.kindAt(0));
            assertEquals("data", codec.nameAt(0), "Java-written snapshot carries valid string-pool field names");
            assertEquals(VlxFormat.REF_ARRAY_ELEMENT, codec.kindAt(1));
            assertEquals("", codec.nameAt(1), "Array elements do not carry field names");
        }
    }

    @Test
    void legacySwappedAgentSnapshotIsDetectedAndDecoded() throws Exception {
        Path file = writeHeap(dir.resolve("agent.vlxsnap"), true);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();

            // Raw canonical decoding misreads at least one edge kind on swapped files.
            assertTrue(graph.refKindAt(0) != VlxFormat.REF_FIELD
                            || graph.refKindAt(1) != VlxFormat.REF_ARRAY_ELEMENT,
                    "Canonical decoding of swapped layout must differ on edge kinds");

            RefEdgeCodec codec = RefEdgeCodec.detect(graph);
            assertTrue(codec.swapped(), "Should detect legacy swapped bit layout");
            assertEquals(VlxFormat.REF_FIELD, codec.kindAt(0));
            assertEquals(VlxFormat.REF_ARRAY_ELEMENT, codec.kindAt(1));
        }
    }

    @Test
    void swappedSnapshotSuppressesFieldNamesToAvoidBogusPoolLookups() throws Exception {
        Path file = writeHeap(dir.resolve("agent2.vlxsnap"), true);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            RefEdgeCodec codec = RefEdgeCodec.detect(reader.heapGraph());
            assertEquals("", codec.nameAt(0));
            assertEquals("", codec.nameAt(1));
        }
    }

    @Test
    void agentSnapshotWithResolvedFieldNamesDisplaysFieldNames() throws Exception {
        Path file = writeHeap(dir.resolve("named.vlxsnap"), false, "true", true);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            RefEdgeCodec codec = RefEdgeCodec.detect(reader.heapGraph());
            assertFalse(codec.swapped());
            assertEquals("data", codec.nameAt(0), "Field edge should return resolved field name");
            assertEquals("", codec.nameAt(1), "Array element edge has no field name");
        }
    }

    @Test
    void canonicalAgentSnapshotWithoutFieldNamesMetaSuppressesFieldNames() throws Exception {
        Path file = writeHeap(dir.resolve("unnamed.vlxsnap"), false, null, true);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            RefEdgeCodec codec = RefEdgeCodec.detect(reader.heapGraph());
            assertFalse(codec.swapped(), "Bit order is canonical");
            assertEquals("", codec.nameAt(0),
                    "24-bit slot holds raw JVMTI field ordinal rather than string-pool index");
        }
    }

    @Test
    void snapshotExplicitlyDeclaringNoFieldNamesReturnsEmptyFieldName() throws Exception {
        Path file = writeHeap(dir.resolve("declined.vlxsnap"), false, "false", true);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            assertEquals("", RefEdgeCodec.detect(reader.heapGraph()).nameAt(0));
        }
    }

    @Test
    void nonFieldEdgeWithNonZeroNameIndexReturnsEmptyFieldName() throws Exception {
        Path file = dir.resolve("dirty.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.1");
            int array = w.internClass("[Ljava/lang/Object;", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY);
            int field = w.internString("data");
            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(2)) {
                ow.add(array, 40, 0, 1, HeapGraph.FLAG_GC_ROOT);
                ow.add(array, 40, 1, 0, 0);
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(1)) {
                rw.add(1, VlxFormat.REF_ARRAY_ELEMENT, field);
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
            }
        }
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            RefEdgeCodec codec = RefEdgeCodec.detect(reader.heapGraph());
            assertEquals(VlxFormat.REF_ARRAY_ELEMENT, codec.kindAt(0));
            assertEquals("", codec.nameAt(0), "Array element edges must never expose field names");
        }
    }

    @Test
    void heapWithZeroReferenceEdgesDefaultsToCanonicalLayout() throws Exception {
        Path file = dir.resolve("empty.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.1");
            int cls = w.internClass("com/demo/Lonely", "app", 16, -1, 0);
            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(1)) {
                ow.add(cls, 16, 0, 0, HeapGraph.FLAG_GC_ROOT);
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(0)) {
                assertEquals(0, 0, "Zero reference edges written");
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
            }
        }
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            assertFalse(RefEdgeCodec.detect(reader.heapGraph()).swapped());
        }
    }
}
