package io.vlinx.profiler.engine.objectset;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ClassObjectIndex} resolution of {@code java.lang.Class} heap objects to the classes
 * they represent so static-field reference chains show the owning class name.
 */
class ClassObjectIndexTest {

    @TempDir
    Path dir;

    /*
     * Synthetic heap:
     *   0 Cache instance       -[REF_CLASS]->        2 Class object of Cache
     *   1 Cache instance       -[REF_CLASS]->        2
     *   2 Cache Class object   -[REF_STATIC_FIELD]-> 3 byte[]
     *   4 Lonely Class object  (zero instances, so no incoming REF_CLASS edge)
     */
    private Path writeHeap() throws IOException {
        Path file = dir.resolve("classobj.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.1");
            int cache = w.internClass("com/demo/Cache", "app", 32, -1, 0);
            int klass = w.internClass("java/lang/Class", "bootstrap", 128, -1, 0);
            int bytes = w.internClass("[B", "bootstrap", 0, -1, 5);

            int[] classOf = {cache, cache, klass, bytes, klass};
            long[] shallow = {32, 32, 128, 4096, 128};
            int[] flags = {0, 0, HeapGraph.FLAG_CLASS, 0, HeapGraph.FLAG_CLASS | HeapGraph.FLAG_GC_ROOT};
            int[][] refs = {{2}, {2}, {3}, {}, {}};

            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(5)) {
                long start = 0;
                for (int i = 0; i < 5; i++) {
                    int f = flags[i] | (i == 0 ? HeapGraph.FLAG_GC_ROOT : 0);
                    ow.add(classOf[i], shallow[i], start, refs[i].length, f);
                    start += refs[i].length;
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(3)) {
                rw.add(2, VlxFormat.REF_CLASS, 0);
                rw.add(2, VlxFormat.REF_CLASS, 0);
                rw.add(3, VlxFormat.REF_STATIC_FIELD, 0);
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
                rr.add(4, VlxFormat.ROOT_STICKY_CLASS, 0, -1);
            }
        }
        return file;
    }

    @Test
    void classWithLiveInstancesResolvesItsClassObject() throws Exception {
        try (SnapshotReader reader = SnapshotReader.open(writeHeap())) {
            HeapGraph graph = reader.heapGraph();
            ClassObjectIndex index = ClassObjectIndex.build(graph, RefEdgeCodec.detect(graph));
            assertEquals(1, index.size());
            assertEquals("com.demo.Cache (Class object)",
                    index.describe(graph, 2, "java.lang.Class"));
        }
    }

    @Test
    void classWithNoInstancesFallsBackToGenericClassObjectLabel() throws Exception {
        try (SnapshotReader reader = SnapshotReader.open(writeHeap())) {
            HeapGraph graph = reader.heapGraph();
            ClassObjectIndex index = ClassObjectIndex.build(graph, RefEdgeCodec.detect(graph));
            assertEquals(-1, index.classOf(4), "Cannot infer represented class without incoming REF_CLASS edges");
            assertTrue(index.describe(graph, 4, "java.lang.Class").contains("Class object"));
        }
    }

    @Test
    void ordinaryObjectsDisplayTheirFallbackClassName() throws Exception {
        try (SnapshotReader reader = SnapshotReader.open(writeHeap())) {
            HeapGraph graph = reader.heapGraph();
            ClassObjectIndex index = ClassObjectIndex.build(graph, RefEdgeCodec.detect(graph));
            assertEquals("com.demo.Cache", index.describe(graph, 0, "com.demo.Cache"));
            assertEquals("byte[]", index.describe(graph, 3, "byte[]"));
        }
    }

    @Test
    void emptyIndexResolvesNothingSafely() throws Exception {
        try (SnapshotReader reader = SnapshotReader.open(writeHeap())) {
            HeapGraph graph = reader.heapGraph();
            ClassObjectIndex empty = ClassObjectIndex.empty();
            assertEquals(0, empty.size());
            assertEquals(-1, empty.classOf(2));
            assertEquals("com.demo.Cache", empty.describe(graph, 0, "com.demo.Cache"));
        }
    }
}
