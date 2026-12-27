package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that parallel {@link DominatorTree} and {@link ClassHistogram} computations match
 * single-threaded results bit-for-bit across every object and class row.
 *
 * <p>The only metric allowed to differ is {@link DominatorTree#iterationPasses()}, which reflects
 * intermediate convergence speed rather than the unique fixed-point Dominator Tree.
 *
 * <p>Tests parallelism levels 2, 3, and 9 against serial level 1, plus repeated runs at level 9
 * to verify determinism despite atomic cursor contention during predecessor filling.
 */
class DominatorTreeParallelConsistencyTest {

    /**
     * 600,000 objects spans 9 slots at {@link EngineParallelism#MIN_ELEMENTS_PER_SLOT} (65,536)
     * while remaining fast enough for default {@code mvn test} runs.
     */
    private static final int OBJECT_COUNT = 600_000;
    private static final int FANOUT = 8;
    private static final int CROSS_REFS = 2;
    /** Parallelism levels tested against serial baseline (1). */
    private static final int[] LEVELS = {2, 3, 9};

    @TempDir
    Path tempDir;

    private String saved;

    @AfterEach
    void restoreParallelism() {
        if (saved == null) {
            System.clearProperty(EngineParallelism.PROPERTY);
        } else {
            System.setProperty(EngineParallelism.PROPERTY, saved);
        }
    }

    @Test
    void parallelDominatorTreeMatchesSerialBitForBit() throws IOException {
        Path file = tempDir.resolve("parallel.vlxsnap");
        SyntheticHeap.write(file, OBJECT_COUNT, FANOUT, CROSS_REFS, 20260902L);

        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            assertEquals(OBJECT_COUNT, graph.objectCount());

            saved = System.getProperty(EngineParallelism.PROPERTY);
            System.setProperty(EngineParallelism.PROPERTY, "1");
            try (DominatorTree serial = DominatorTree.compute(graph, StorageMode.HEAP)) {
                assertEquals(OBJECT_COUNT, serial.reachableCount(), "spanning tree guarantees full reachability");
                for (int level : LEVELS) {
                    System.setProperty(EngineParallelism.PROPERTY, String.valueOf(level));
                    try (DominatorTree parallel = DominatorTree.compute(graph, StorageMode.HEAP)) {
                        assertMatches(serial, parallel, "parallelism " + level, OBJECT_COUNT);
                        System.out.printf("[Parallel Consistency] level %d: bit-for-bit match (serial %d passes, "
                                        + "parallel %d passes)%n",
                                level, serial.iterationPasses(), parallel.iterationPasses());
                    }
                }
                // Run twice at level 9 to verify non-deterministic predecessor fill order yields identical trees.
                System.setProperty(EngineParallelism.PROPERTY, "9");
                try (DominatorTree first = DominatorTree.compute(graph, StorageMode.HEAP);
                     DominatorTree second = DominatorTree.compute(graph, StorageMode.HEAP)) {
                    assertMatches(first, second, "parallelism 9 repeated run", OBJECT_COUNT);
                }
            }
        }
    }

    /**
     * Exercises the parallel two-pass outgoing-reference filter under mixed reference strengths.
     */
    @Test
    void parallelDominatorTreeMatchesSerialUnderMixedReferenceStrengths() throws IOException {
        Path file = tempDir.resolve("parallel-strength.vlxsnap");
        SyntheticHeap.write(file, OBJECT_COUNT, FANOUT, CROSS_REFS, 20260902L, true);

        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            saved = System.getProperty(EngineParallelism.PROPERTY);

            RetainedOptions[] cases = {
                    RetainedOptions.STRONG_ONLY,
                    RetainedOptions.STRONG_ONLY.withSoft(true),
                    RetainedOptions.ALL,
            };
            for (RetainedOptions options : cases) {
                System.setProperty(EngineParallelism.PROPERTY, "1");
                try (DominatorTree serial =
                             DominatorTree.compute(graph, StorageMode.HEAP, options)) {
                    System.setProperty(EngineParallelism.PROPERTY, "9");
                    try (DominatorTree parallel =
                                 DominatorTree.compute(graph, StorageMode.HEAP, options)) {
                        assertMatches(serial, parallel, options.toString(), OBJECT_COUNT);
                    }
                    if (options == RetainedOptions.STRONG_ONLY) {
                        assertTrue(serial.reachableCount() < OBJECT_COUNT,
                                "strong-only mode on mixed-strength heap must leave some objects unreachable");
                    }
                }
            }
            System.out.printf("[Parallel Consistency] bit-for-bit match across all 3 reference strength options%n");
        }
    }

    /** Verifies parallel {@link ClassHistogram} accumulation against single-threaded results. */
    @Test
    void parallelClassHistogramMatchesSerialBitForBit() throws IOException {
        Path file = tempDir.resolve("histogram.vlxsnap");
        SyntheticHeap.write(file, OBJECT_COUNT, FANOUT, CROSS_REFS, 20260902L);

        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            saved = System.getProperty(EngineParallelism.PROPERTY);
            System.setProperty(EngineParallelism.PROPERTY, "1");
            try (DominatorTree dom = DominatorTree.compute(graph, StorageMode.HEAP)) {
                ClassHistogram serial = ClassHistogram.compute(graph, dom);
                ClassHistogram serialNoDom = ClassHistogram.compute(graph);
                for (int level : LEVELS) {
                    System.setProperty(EngineParallelism.PROPERTY, String.valueOf(level));
                    assertMatches(serial, ClassHistogram.compute(graph, dom),
                            "with DominatorTree, parallelism " + level);
                    assertMatches(serialNoDom, ClassHistogram.compute(graph),
                            "without DominatorTree, parallelism " + level);
                }
                System.out.printf("[Parallel Consistency] ClassHistogram %d rows, %,d instances: "
                                + "identical across parallelism 1/2/3/9%n",
                        serial.entries().size(), serial.totalInstances());
            }
        }
    }

    private static void assertMatches(DominatorTree expected, DominatorTree actual, String what, int n) {
        assertEquals(expected.reachableCount(), actual.reachableCount(), what + ": reachable count");
        assertEquals(expected.totalReachableSize(), actual.totalReachableSize(), what + ": total reachable size");
        // Parallel execution must not allocate additional shared work arrays.
        assertEquals(expected.peakWorkArrayBytes(), actual.peakWorkArrayBytes(),
                what + ": peak work array bytes");
        for (int oid = 0; oid < n; oid++) {
            int want = expected.idomOf(oid);
            int got = actual.idomOf(oid);
            if (want != got) {
                throw new AssertionError(what + ": object " + oid + " idom expected "
                        + want + ", got " + got);
            }
            long wantRetained = expected.retainedSize(oid);
            long gotRetained = actual.retainedSize(oid);
            if (wantRetained != gotRetained) {
                throw new AssertionError(what + ": object " + oid + " retainedSize expected "
                        + wantRetained + ", got " + gotRetained);
            }
        }
        assertArrayEquals(expected.topDominators(100), actual.topDominators(100),
                what + ": top 100 dominators");
        assertArrayEquals(expected.topLevelObjects(), actual.topLevelObjects(),
                what + ": top-level dominators");
    }

    private static void assertMatches(ClassHistogram expected, ClassHistogram actual, String what) {
        assertEquals(expected.totalInstances(), actual.totalInstances(), what + ": total instances");
        assertEquals(expected.totalShallowSize(), actual.totalShallowSize(), what + ": total shallow size");
        List<ClassHistogram.Entry> want = expected.entries();
        List<ClassHistogram.Entry> got = actual.entries();
        assertEquals(want.size(), got.size(), what + ": row count");
        for (int i = 0; i < want.size(); i++) {
            assertEquals(want.get(i), got.get(i), what + ": row " + i);
        }
    }
}
