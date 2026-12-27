package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies reference-strength filtering when computing Dominator Trees and Retained Sizes on
 * {@link StrengthHeap}.
 */
class RetainedStrengthTest {

    @TempDir
    Path tempDir;

    private static final long ALL_TOTAL = StrengthHeap.HOLDER_SIZE + 4 * StrengthHeap.REF_SIZE
            + StrengthHeap.SOFT_BYTES + StrengthHeap.WEAK_BYTES + StrengthHeap.PHANTOM_BYTES
            + StrengthHeap.FINALIZER_BYTES + StrengthHeap.STRONG_BYTES;

    /** Under strong-only mode, the four non-strong payloads are excluded. */
    private static final long STRONG_TOTAL = StrengthHeap.HOLDER_SIZE + 4 * StrengthHeap.REF_SIZE
            + StrengthHeap.STRONG_BYTES;

    @Test
    void strongOnlyDefaultExcludesSoftlyReachablePayloadsFromHolder() throws IOException {
        Path file = tempDir.resolve("strength.vlxsnap");
        StrengthHeap.write(file);

        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            // Edge 5 (after Holder's 5 outgoing edges) is the SoftReference referent edge.
            assertEquals(1, graph.refStrengthAt(5), "Soft reference edge strength");
            assertEquals(0, graph.refKindAt(5), "Soft reference edge kind remains REF_FIELD");

            long defaultHolder;
            long defaultSoftRef;
            try (DominatorTree dom = DominatorTree.compute(graph)) {
                assertEquals(RetainedOptions.STRONG_ONLY, dom.options(), "Default options");
                defaultHolder = dom.retainedSize(StrengthHeap.HOLDER);
                defaultSoftRef = dom.retainedSize(StrengthHeap.SOFT_REF);

                assertEquals(STRONG_TOTAL, defaultHolder, "Holder retained size under strong-only");
                assertEquals(StrengthHeap.REF_SIZE, defaultSoftRef,
                        "SoftReference retains only its own shallow size under strong-only");
                assertEquals(0, dom.retainedSize(StrengthHeap.SOFT_PAYLOAD),
                        "Soft-only payload has 0 retained size");
                assertFalse(dom.isReachable(StrengthHeap.SOFT_PAYLOAD),
                        "Soft-only payload is unreachable in strong-only dominator tree");
                assertFalse(dom.isReachable(StrengthHeap.WEAK_PAYLOAD));
                assertFalse(dom.isReachable(StrengthHeap.PHANTOM_PAYLOAD));
                assertFalse(dom.isReachable(StrengthHeap.FINALIZER_PAYLOAD));
                assertEquals(6, dom.reachableCount(), "Reachable: Holder, 4 Reference objects, and strong Payload");
                assertEquals(STRONG_TOTAL, dom.totalReachableSize());
            }

            long allHolder;
            long allSoftRef;
            try (DominatorTree dom = DominatorTree.compute(graph, RetainedOptions.ALL)) {
                allHolder = dom.retainedSize(StrengthHeap.HOLDER);
                allSoftRef = dom.retainedSize(StrengthHeap.SOFT_REF);

                assertEquals(ALL_TOTAL, allHolder, "Holder retained size with all strengths enabled");
                assertEquals(StrengthHeap.REF_SIZE + StrengthHeap.SOFT_BYTES, allSoftRef,
                        "SoftReference retains its referent payload when all strengths are enabled");
                assertEquals(StrengthHeap.SOFT_BYTES,
                        dom.retainedSize(StrengthHeap.SOFT_PAYLOAD));
                assertTrue(dom.isReachable(StrengthHeap.SOFT_PAYLOAD));
                assertEquals(10, dom.reachableCount());
                assertEquals(ALL_TOTAL, dom.totalReachableSize());
            }

            System.out.printf("""
                            [RefStrength] SoftReference holding %,d B cache
                              Default (%s): Holder retains %,d B, SoftReference retains %,d B
                              All     (%s): Holder retains %,d B, SoftReference retains %,d B
                              Delta: %,d B
                            %n""",
                    StrengthHeap.SOFT_BYTES,
                    RetainedOptions.STRONG_ONLY, defaultHolder, defaultSoftRef,
                    RetainedOptions.ALL, allHolder, allSoftRef,
                    allHolder - defaultHolder);
        }
    }

    @Test
    void eachStrengthToggleOperatesIndependently() throws IOException {
        Path file = tempDir.resolve("strength.vlxsnap");
        StrengthHeap.write(file);

        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();

            assertRetained(graph, RetainedOptions.STRONG_ONLY.withSoft(true),
                    StrengthHeap.SOFT_PAYLOAD, StrengthHeap.SOFT_BYTES,
                    STRONG_TOTAL + StrengthHeap.SOFT_BYTES);
            assertRetained(graph, RetainedOptions.STRONG_ONLY.withWeak(true),
                    StrengthHeap.WEAK_PAYLOAD, StrengthHeap.WEAK_BYTES,
                    STRONG_TOTAL + StrengthHeap.WEAK_BYTES);
            assertRetained(graph, RetainedOptions.STRONG_ONLY.withPhantom(true),
                    StrengthHeap.PHANTOM_PAYLOAD, StrengthHeap.PHANTOM_BYTES,
                    STRONG_TOTAL + StrengthHeap.PHANTOM_BYTES);
            assertRetained(graph, RetainedOptions.STRONG_ONLY.withFinalizer(true),
                    StrengthHeap.FINALIZER_PAYLOAD, StrengthHeap.FINALIZER_BYTES,
                    STRONG_TOTAL + StrengthHeap.FINALIZER_BYTES);
        }
    }

    private void assertRetained(HeapGraph graph, RetainedOptions options,
                                int payload, long payloadRetained, long holderRetained) {
        try (DominatorTree dom = DominatorTree.compute(graph, options)) {
            assertEquals(payloadRetained, dom.retainedSize(payload),
                    options + ": retained size of object " + payload);
            assertEquals(holderRetained, dom.retainedSize(StrengthHeap.HOLDER),
                    options + ": retained size of Holder");
            assertEquals(7, dom.reachableCount(), options + ": reachable object count");
        }
    }

    @Test
    void diskAndHeapStorageProduceIdenticalResultsForEveryOption() throws IOException {
        Path file = tempDir.resolve("strength.vlxsnap");
        StrengthHeap.write(file);

        RetainedOptions[] all = {
                RetainedOptions.STRONG_ONLY,
                RetainedOptions.STRONG_ONLY.withSoft(true),
                RetainedOptions.STRONG_ONLY.withWeak(true).withPhantom(true),
                RetainedOptions.ALL,
        };
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            for (RetainedOptions options : all) {
                try (DominatorTree inHeap = DominatorTree.compute(graph, StorageMode.HEAP, options);
                     DominatorTree onDisk = DominatorTree.compute(graph, StorageMode.DISK, options)) {
                    for (int oid = 0; oid < graph.objectCount(); oid++) {
                        assertEquals(inHeap.idomOf(oid), onDisk.idomOf(oid),
                                options + ": immediate dominator of object " + oid);
                        assertEquals(inHeap.retainedSize(oid), onDisk.retainedSize(oid),
                                options + ": retained size of object " + oid);
                    }
                }
            }
        }
    }

    @Test
    void bitmaskRoundTripsLosslessly() {
        RetainedOptions[] all = {
                RetainedOptions.STRONG_ONLY,
                RetainedOptions.ALL,
                RetainedOptions.STRONG_ONLY.withSoft(true),
                RetainedOptions.STRONG_ONLY.withWeak(true).withFinalizer(true),
        };
        for (RetainedOptions options : all) {
            assertEquals(options, RetainedOptions.ofMask(options.mask()), options.toString());
        }
        // Strong references cannot be disabled.
        assertTrue(RetainedOptions.ofMask(0).retains(0));
        // Future unknown strength codes default conservatively to retained.
        assertTrue(RetainedOptions.STRONG_ONLY.retains(6));
    }
}
