package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests writing and memory-mapped reading of the heap object graph. */
class HeapGraphTest {

    @TempDir
    Path tempDir;

    @Test
    void objectsAndReferencesRoundTrip() throws IOException {
        TestSnapshotFactory.HeapSpec spec = TestSnapshotFactory.sampleHeap();
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("heap.vlxsnap"), spec);
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertTrue(r.meta().hasHeap(), "Header flag HAS_HEAP must be set when heap objects exist");
            HeapGraph graph = r.heapGraph();
            assertNotNull(graph);
            assertEquals(9, graph.objectCount());
            assertEquals(9, graph.refCount());

            for (int i = 0; i < spec.objectCount(); i++) {
                assertEquals(spec.shallowSize()[i], graph.shallowSizeOf(i),
                        "Shallow size of object " + i);
                assertEquals(spec.outRefs()[i].length, graph.refCountOf(i),
                        "Outgoing reference count of object " + i);
            }
            assertEquals(4080 + 8, graph.totalShallowSize());

            List<Integer> targets = new ArrayList<>();
            graph.forEachOutRef(1, (from, to, kind, name) -> {
                assertEquals(1, from);
                assertEquals(VlxFormat.REF_FIELD, kind);
                assertEquals("next", graph.strings().get(name));
                targets.add(to);
            });
            assertEquals(List.of(3, 4), targets);
        }
    }

    @Test
    void gcRootsRoundTrip() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("heap.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader r = SnapshotReader.open(file)) {
            HeapRoots roots = r.heapRoots();
            assertEquals(1, roots.count());
            assertEquals(0, roots.objectIdAt(0));
            assertEquals(VlxFormat.ROOT_JAVA_FRAME, roots.rootTypeAt(0));
            assertEquals(0, roots.threadIdAt(0));
            assertEquals(-1, roots.stackIdAt(0), "Missing stack ID must decode as -1");

            HeapGraph graph = r.heapGraph();
            assertTrue(graph.isGcRoot(0));
            assertFalse(graph.isGcRoot(1));
            assertEquals("com.example.Node @0", graph.describe(0));
        }
    }

    @Test
    void heapSectionsRemainUncompressed() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("heap.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader r = SnapshotReader.open(file)) {
            for (SectionEntry e : r.sections()) {
                boolean heapSection = e.type() == VlxFormat.SECTION_HEAP_OBJECTS
                        || e.type() == VlxFormat.SECTION_HEAP_REFS;
                if (heapSection) {
                    assertFalse(e.isCompressed(), "Heap sections must stay uncompressed for mmap");
                    assertEquals(e.storedLength(), e.rawLength());
                } else {
                    assertTrue(e.isCompressed(), "Non-heap sections should be deflate-compressed");
                }
            }
        }
    }

    @Test
    void findsEdgeBetweenAdjacentObjects() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("heap.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader r = SnapshotReader.open(file)) {
            HeapGraph graph = r.heapGraph();
            long edge = graph.findEdge(1, 4);
            assertTrue(edge >= 0);
            assertEquals(4, graph.refTargetAt(edge));
            assertEquals("next", graph.refNameAt(edge));
            assertEquals(-1, graph.findEdge(1, 7), "Object 1 does not directly reference object 7");
        }
    }

    @Test
    void largerRandomHeapGraphRoundTrips() throws IOException {
        Path file = TestSnapshotFactory.writeRandomHeapSnapshot(
                tempDir.resolve("random.vlxsnap"), 20_000, 2, 42);
        assertTrue(Files.size(file) > 0);
        try (SnapshotReader r = SnapshotReader.open(file)) {
            HeapGraph graph = r.heapGraph();
            assertEquals(20_000, graph.objectCount());
            // 19,999 backbone edges plus 2 random edges per object.
            assertEquals(19_999 + 40_000, graph.refCount());
            assertTrue(graph.isGcRoot(0));
        }
    }
}
