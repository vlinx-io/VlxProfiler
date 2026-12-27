package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies heap-mark representation at the snapshot format layer: round-tripping the
 * {@link HeapGraph#FLAG_OLD} bit on object records and gating new-object semantics on
 * the {@code heap.marked} metadata entry.
 */
class HeapMarkTest {

    @TempDir
    Path tempDir;

    private Path write(String name, boolean marked) throws IOException {
        Path file = tempDir.resolve(name);
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            if (marked) {
                w.putMeta("heap.marked", "true");
                w.putMeta("heap.markedObjects", "17");
            }
            int cls = w.internClass("com/demo/Thing", "app", 16, -1, 0);
            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(3)) {
                ow.add(cls, 16, 0, 0, HeapGraph.FLAG_GC_ROOT | HeapGraph.FLAG_OLD);
                ow.add(cls, 16, 0, 0, HeapGraph.FLAG_OLD);
                ow.add(cls, 16, 0, 0, 0);
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(0)) {
                // No outgoing edges
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
            }
        }
        return file;
    }

    @Test
    void oldObjectFlagRoundTripsWhenMarked() throws Exception {
        try (SnapshotReader reader = SnapshotReader.open(write("marked.vlxsnap", true))) {
            assertTrue(reader.meta().heapMarked());
            assertEquals(17, reader.meta().heapMarkedObjects());
            HeapGraph graph = reader.heapGraph();
            assertTrue(graph.markPresent());
            assertFalse(graph.isNewSinceMark(0), "Object 0 carries FLAG_OLD");
            assertFalse(graph.isNewSinceMark(1), "Object 1 carries FLAG_OLD");
            assertTrue(graph.isNewSinceMark(2), "Object 2 lacks FLAG_OLD and is new since mark");
            // FLAG_OLD and FLAG_GC_ROOT must not interfere with each other
            assertTrue(graph.isGcRoot(0));
            assertFalse(graph.isGcRoot(1));
        }
    }

    @Test
    void unmarkedSnapshotReportsNoNewObjects() throws Exception {
        try (SnapshotReader reader = SnapshotReader.open(write("plain.vlxsnap", false))) {
            assertFalse(reader.meta().heapMarked(), "heap.marked absent from META");
            assertEquals(0, reader.meta().heapMarkedObjects());
            HeapGraph graph = reader.heapGraph();
            assertFalse(graph.markPresent());
            for (int oid = 0; oid < graph.objectCount(); oid++) {
                assertFalse(graph.isNewSinceMark(oid),
                        "Unmarked snapshot must not report object as new: #" + oid);
            }
        }
    }
}
