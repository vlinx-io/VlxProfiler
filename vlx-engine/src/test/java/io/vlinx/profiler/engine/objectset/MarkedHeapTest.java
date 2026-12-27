package io.vlinx.profiler.engine.objectset;

import io.vlinx.profiler.engine.ClassHistogram;
import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.ReverseRefIndex;
import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.protocol.VlxFormat;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests marked-heap tracking ("objects allocated since mark").
 *
 * <p>Models the case where total instance count stays constant while object identity changes:
 * {@code com/demo/Widget} has 6 instances (4 pre-existing at mark time, 2 allocated after mark).
 * Simple histogram subtraction would report 0 net change, whereas per-object mark tracking reports 2.
 */
class MarkedHeapTest {

    @TempDir
    Path tempDir;

    /** Total Widget instances. */
    private static final int WIDGETS = 6;
    /** Widget instances allocated after the mark. */
    private static final int NEW_WIDGETS = 2;
    /** Gadget instances (0 existed at mark time; all allocated after mark). */
    private static final int GADGETS = 3;

    /*
     * Object 0 is the old root holding everything; 1..6 are Widgets (5 and 6 allocated after mark);
     * 7..9 are Gadgets (all allocated after mark).
     */
    private Path writeMarkedHeap(boolean marked) throws IOException {
        Path file = tempDir.resolve(marked ? "marked.vlxsnap" : "plain.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.1");
            if (marked) {
                w.putMeta("heap.marked", "true");
                w.putMeta("heap.markedObjects", "5");
            }
            int root = w.internClass("com/demo/Root", "app", 16, -1, 0);
            int widget = w.internClass("com/demo/Widget", "app", 24, -1, 0);
            int gadget = w.internClass("com/demo/Gadget", "app", 16, -1, 0);
            int field = w.internString("held");

            int total = 1 + WIDGETS + GADGETS;
            int[] classOf = new int[total];
            classOf[0] = root;
            for (int i = 1; i <= WIDGETS; i++) {
                classOf[i] = widget;
            }
            for (int i = WIDGETS + 1; i < total; i++) {
                classOf[i] = gadget;
            }
            // Widgets 1..4 existed at mark time; Widgets 5..6 and all Gadgets were allocated later.
            boolean[] old = new boolean[total];
            old[0] = true;
            for (int i = 1; i <= WIDGETS - NEW_WIDGETS; i++) {
                old[i] = true;
            }

            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(total)) {
                // Object 0 references all others; leaf objects have no outgoing edges.
                ow.add(classOf[0], 16, 0, total - 1,
                        HeapGraph.FLAG_GC_ROOT | HeapGraph.FLAG_OLD);
                for (int i = 1; i < total; i++) {
                    ow.add(classOf[i], classOf[i] == widget ? 24 : 16, total - 1, 0,
                            old[i] ? HeapGraph.FLAG_OLD : 0);
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(total - 1)) {
                for (int i = 1; i < total; i++) {
                    rw.add(i, VlxFormat.REF_FIELD, field);
                }
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
            }
        }
        return file;
    }

    private interface Body {
        void run(HeapGraph graph, HeapWalker walker) throws Exception;
    }

    private void onHeap(boolean marked, Body body) throws Exception {
        Path file = writeMarkedHeap(marked);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            try (ReverseRefIndex reverse = ReverseRefIndex.build(graph);
                 DominatorTree dominators = DominatorTree.compute(graph, reverse);
                 HeapWalker walker = new HeapWalker(graph, dominators, reverse, StorageMode.HEAP)) {
                body.run(graph, walker);
            }
        }
    }

    @Test
    void markedSnapshotIdentifiesNewlyAllocatedObjects() throws Exception {
        onHeap(true, (graph, walker) -> {
            assertTrue(graph.markPresent(), "META carries heap.marked=true");
            List<HeapWalker.ClassRow> rows = walker.classBreakdown("new", 10);
            assertEquals(2, rows.size(), "Only Widget and Gadget have newly allocated instances");
            long widgets = rows.stream().filter(r -> r.className().endsWith("Widget"))
                    .mapToLong(HeapWalker.ClassRow::objectCount).sum();
            long gadgets = rows.stream().filter(r -> r.className().endsWith("Gadget"))
                    .mapToLong(HeapWalker.ClassRow::objectCount).sum();
            assertEquals(NEW_WIDGETS, widgets);
            assertEquals(GADGETS, gadgets);
        });
    }

    @Test
    void enumeratesExactNewlyAllocatedObjectIds() throws Exception {
        onHeap(true, (graph, walker) -> {
            List<HeapWalker.ObjectRow> rows = walker.objects("new", 0, 100, "shallow");
            assertEquals(NEW_WIDGETS + GADGETS, rows.size());
            for (HeapWalker.ObjectRow row : rows) {
                assertTrue(graph.isNewSinceMark(row.objectId()),
                        "Listed object must lack FLAG_OLD: #" + row.objectId());
            }
        });
    }

    @Test
    void countsNewInstancesAccuratelyEvenWhenTotalInstanceCountMatchesPreMark() throws Exception {
        onHeap(true, (graph, walker) -> {
            // Distinguishes per-object marking from histogram delta subtraction:
            // Widget has 6 total instances, of which 2 are new since mark.
            long allWidgets = walker.classBreakdown("classname:com.demo.Widget", 10).stream()
                    .mapToLong(HeapWalker.ClassRow::objectCount).sum();
            long newWidgets = walker.classBreakdown("new", 10).stream()
                    .filter(r -> r.className().endsWith("Widget"))
                    .mapToLong(HeapWalker.ClassRow::objectCount).sum();
            assertEquals(WIDGETS, allWidgets);
            assertEquals(NEW_WIDGETS, newWidgets);
            assertEquals(WIDGETS - NEW_WIDGETS, allWidgets - newWidgets);
        });
    }

    @Test
    void unmarkedSnapshotRejectsNewSelectionStepWithMarkHeapGuidance() throws Exception {
        onHeap(false, (graph, walker) -> {
            assertFalse(graph.markPresent());
            for (int oid = 0; oid < graph.objectCount(); oid++) {
                assertFalse(graph.isNewSinceMark(oid), "No object can be new when snapshot is unmarked");
            }
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> walker.classBreakdown("new", 10));
            assertTrue(e.getMessage().contains("markHeap"), "Error message should mention markHeap trigger action");
        });
    }

    @Test
    void classHistogramReportsNewInstanceCountsPerClass() throws Exception {
        onHeap(true, (graph, walker) -> {
            ClassHistogram histogram = ClassHistogram.compute(graph);
            assertTrue(histogram.markPresent());
            ClassHistogram.Entry widget = histogram.ofClassName("com.demo.Widget");
            ClassHistogram.Entry gadget = histogram.ofClassName("com.demo.Gadget");
            ClassHistogram.Entry root = histogram.ofClassName("com.demo.Root");
            assertEquals(WIDGETS, widget.instanceCount());
            assertEquals(NEW_WIDGETS, widget.newInstances());
            assertEquals(NEW_WIDGETS * 24L, widget.newShallowSize());
            assertEquals(GADGETS, gadget.newInstances());
            assertEquals(0, root.newInstances());
            assertEquals(NEW_WIDGETS + GADGETS, histogram.newInstances(), "Total new instances across heap");
            assertEquals(NEW_WIDGETS * 24L + GADGETS * 16L, histogram.newShallowSize());
            List<ClassHistogram.Entry> fresh = histogram.entriesWithNewInstances();
            assertEquals(2, fresh.size(), "Only Widget and Gadget have new instances");
            assertTrue(fresh.stream().noneMatch(e -> e.className().endsWith("Root")));
        });
    }

    @Test
    void unmarkedSnapshotClassHistogramReportsZeroNewInstances() throws Exception {
        onHeap(false, (graph, walker) -> {
            ClassHistogram histogram = ClassHistogram.compute(graph);
            assertFalse(histogram.markPresent());
            assertEquals(0, histogram.newInstances());
            assertEquals(0, histogram.newShallowSize());
            assertTrue(histogram.entriesWithNewInstances().isEmpty());
            for (ClassHistogram.Entry e : histogram.entries()) {
                assertEquals(0, e.newInstances(), "Unmarked snapshot must report 0 new instances for " + e.className());
            }
        });
    }
}
