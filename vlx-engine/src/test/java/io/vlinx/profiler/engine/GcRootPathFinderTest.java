package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for {@link ReverseRefIndex} and {@link GcRootPathFinder}. */
class GcRootPathFinderTest {

    @TempDir
    Path tempDir;

    @Test
    void reverseIndexFindsAllPredecessors() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            ReverseRefIndex reverse = ReverseRefIndex.build(reader.heapGraph());
            assertArrayEquals(new int[0], reverse.predecessorsOf(0), "root has no predecessors");
            assertArrayEquals(new int[]{0}, reverse.predecessorsOf(1));
            assertArrayEquals(new int[]{1, 2}, reverse.predecessorsOf(3), "object 3 is referenced by 1 and 2");
            assertArrayEquals(new int[]{4, 5}, reverse.predecessorsOf(6));
            assertEquals(0, reverse.predecessorCount(8), "orphan object has no incoming references");
        }
    }

    @Test
    void findsShortestPathToGcRoot() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            GcRootPathFinder finder = new GcRootPathFinder(graph);
            // Shortest path to 7 is 0 -> 1 -> 4 -> 6 -> 7 (5 objects) rather than 0 -> 1 -> 3 -> 5 -> 6 -> 7 (6 objects)
            GcRootPathFinder.Path path = finder.shortestPathToRoot(7);
            assertArrayEquals(new int[]{0, 1, 4, 6, 7}, path.objectIds());
            assertEquals(0, path.rootObject());
            assertEquals(7, path.targetObject());
            assertEquals(4, path.edges().length);
            for (long edge : path.edges()) {
                assertTrue(edge >= 0, "every step on the path must resolve its reference edge");
            }
        }
    }

    @Test
    void describeIncludesGcRootMarkerAndFieldNames() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            GcRootPathFinder finder = new GcRootPathFinder(reader.heapGraph());
            String text = finder.describe(finder.shortestPathToRoot(5));
            assertTrue(text.contains("GC root"));
            assertTrue(text.contains("next"), "field name on reference edge must appear in formatted output");
            assertTrue(text.contains("com.example.Node @5"));
        }
    }

    @Test
    void returnsNullAndEmptyListForUnreachableObject() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            GcRootPathFinder finder = new GcRootPathFinder(reader.heapGraph());
            assertNull(finder.shortestPathToRoot(8));
            assertTrue(finder.shortestPathsToRoot(8, 3).isEmpty());
        }
    }

    @Test
    void returnsPathsFromMultipleDistinctGcRoots() throws IOException {
        // Objects 0 and 1 are independent GC roots both referencing object 2.
        TestSnapshotFactory.HeapSpec spec = new TestSnapshotFactory.HeapSpec(
                new String[]{"com/example/N"},
                new int[]{0, 0, 0},
                new long[]{16, 16, 32},
                new int[][]{{2}, {2}, {}},
                new int[]{0, 1});
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("two.vlxsnap"), spec);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            GcRootPathFinder finder = new GcRootPathFinder(reader.heapGraph());
            List<GcRootPathFinder.Path> paths = finder.shortestPathsToRoot(2, 5);
            assertEquals(2, paths.size());
            for (GcRootPathFinder.Path p : paths) {
                assertEquals(2, p.targetObject());
                assertEquals(2, p.length());
            }
            assertTrue(paths.get(0).rootObject() != paths.get(1).rootObject(),
                    "paths must originate from distinct GC roots");
        }
    }

    @Test
    void finderCanBeReusedAcrossMultipleQueries() throws IOException {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("h.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            GcRootPathFinder finder = new GcRootPathFinder(reader.heapGraph());
            // Reused work arrays rely on visit stamps across repeated lookups.
            assertArrayEquals(finder.shortestPathToRoot(7).objectIds(),
                    finder.shortestPathToRoot(7).objectIds());
            assertEquals(1, finder.shortestPathToRoot(0).length(), "root path to itself has length 1");
        }
    }
}
