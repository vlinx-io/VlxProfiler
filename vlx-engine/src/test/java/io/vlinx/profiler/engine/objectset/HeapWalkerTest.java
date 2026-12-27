package io.vlinx.profiler.engine.objectset;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.ReverseRefIndex;
import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link HeapWalker} selection chains, merged reference views, caching, pagination, and
 * heap-vs-disk storage parity against hand-calculated expected figures.
 *
 * <p>Uses two fixtures: {@link TestSnapshotFactory#sampleHeap()} and a synthetic cache-holding-byte-arrays
 * heap modeling an end-to-end leak investigation path.
 */
class HeapWalkerTest {

    @TempDir
    Path tempDir;

    /*
     * Synthetic cache heap (arrows show outgoing references, shallow sizes in parentheses):
     *
     *   [root] 0 Cache(32) -> 1 ArrayList(24) -> 2 Object[](40) -+-> 3 byte[](4096)
     *                                                            +-> 4 byte[](4096)
     *                                                            +-> 5 byte[](4096)
     *   [root] 6 Unrelated(16) -> 7 byte[](1024)
     *
     * Immediate dominators (super-root = R):
     *   idom(0)=R idom(1)=0 idom(2)=1 idom(3)=idom(4)=idom(5)=2 idom(6)=R idom(7)=6
     *
     * Retained sizes:
     *   7=1024  6=1040  3=4=5=4096  2=12328  1=12352  0=12384
     */
    private static final int CACHE_CLS = 0;
    private static final int LIST_CLS = 1;
    private static final int ARRAY_CLS = 2;
    private static final int BYTES_CLS = 3;
    private static final int OTHER_CLS = 4;

    private Path writeCacheHeap() throws IOException {
        Path file = tempDir.resolve("cache.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.1");
            int cache = w.internClass("com/demo/Cache", "app", 32, -1, 0);
            int list = w.internClass("java/util/ArrayList", "bootstrap", 24, -1, 0);
            int array = w.internClass("[Ljava/lang/Object;", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY);
            int bytes = w.internClass("[B", "bootstrap", 0, -1,
                    ClassTable.FLAG_ARRAY | ClassTable.FLAG_PRIMITIVE_ARRAY);
            int other = w.internClass("com/demo/Unrelated", "app", 16, -1, 0);
            assertEquals(CACHE_CLS, cache);
            assertEquals(LIST_CLS, list);
            assertEquals(ARRAY_CLS, array);
            assertEquals(BYTES_CLS, bytes);
            assertEquals(OTHER_CLS, other);

            int itemsField = w.internString("items");
            int dataField = w.internString("elementData");
            int payloadField = w.internString("payload");

            int[] classOf = {cache, list, array, bytes, bytes, bytes, other, bytes};
            long[] shallow = {32, 24, 40, 4096, 4096, 4096, 16, 1024};
            int[][] refs = {{1}, {2}, {3, 4, 5}, {}, {}, {}, {7}, {}};

            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(classOf.length)) {
                long refStart = 0;
                for (int i = 0; i < classOf.length; i++) {
                    int flags = (i == 0 || i == 6) ? HeapGraph.FLAG_GC_ROOT : 0;
                    ow.add(classOf[i], shallow[i], refStart, refs[i].length, flags);
                    refStart += refs[i].length;
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(6)) {
                rw.add(1, VlxFormat.REF_FIELD, itemsField);            // 0 -> 1
                rw.add(2, VlxFormat.REF_FIELD, dataField);             // 1 -> 2
                rw.add(3, VlxFormat.REF_ARRAY_ELEMENT, 0);             // 2 -> 3
                rw.add(4, VlxFormat.REF_ARRAY_ELEMENT, 0);             // 2 -> 4
                rw.add(5, VlxFormat.REF_ARRAY_ELEMENT, 0);             // 2 -> 5
                rw.add(7, VlxFormat.REF_FIELD, payloadField);          // 6 -> 7
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
                rr.add(6, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
            }
        }
        return file;
    }

    private interface WalkerTest {
        void run(HeapWalker walker) throws Exception;
    }

    private void onCacheHeap(WalkerTest body) throws Exception {
        onHeap(writeCacheHeap(), StorageMode.HEAP, body);
    }

    private void onSampleHeap(WalkerTest body) throws Exception {
        Path file = TestSnapshotFactory.writeHeapSnapshot(tempDir.resolve("sample.vlxsnap"),
                TestSnapshotFactory.sampleHeap());
        onHeap(file, StorageMode.HEAP, body);
    }

    private void onHeap(Path file, StorageMode mode, WalkerTest body) throws Exception {
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            try (ReverseRefIndex reverse = ReverseRefIndex.build(graph);
                 DominatorTree dominators = DominatorTree.compute(graph, reverse);
                 HeapWalker walker = new HeapWalker(graph, dominators, reverse, mode)) {
                body.run(walker);
            }
        }
    }

    // ---------------- Selection Modes ----------------

    @Test
    void selectsAllInstancesByClassAndComputesExactMetrics() throws Exception {
        onSampleHeap(walker -> {
            // com.example.Big has objects 6 and 7, shallow 1024 + 2048 = 3072.
            // Object 6 dominates 7, so combined retained size is 3072 rather than 3072 + 2048.
            List<HeapWalker.ChainStep> chain = walker.describe("class:1");
            assertEquals(1, chain.size());
            assertEquals(2, chain.get(0).objectCount());
            assertEquals(3072, chain.get(0).shallowSize());
            assertEquals(3072, chain.get(0).retainedSize());
            assertEquals("All instances of com.example.Big", chain.get(0).title());
        });
    }

    @Test
    void retainedSizeDoesNotDoubleCountNestedDominatedObjects() throws Exception {
        onSampleHeap(walker -> {
            // Individual retained sizes of the 6 Nodes sum to 5840 (exceeding the live heap),
            // whereas object 0 dominates the other 5 so combined retained size is 4080.
            HeapWalker.ChainStep step = walker.describe("class:0").get(0);
            assertEquals(6, step.objectCount());
            assertEquals(1008, step.shallowSize());
            assertEquals(4080, step.retainedSize());
        });
    }

    @Test
    void unreachableObjectsHaveZeroRetainedSize() throws Exception {
        onSampleHeap(walker -> {
            HeapWalker.ChainStep step = walker.describe("class:2").get(0);
            assertEquals(1, step.objectCount(), "Only unreachable object #8");
            assertEquals(8, step.shallowSize());
            assertEquals(0, step.retainedSize(), "Unreachable objects have zero retained size");
        });
    }

    @Test
    void incomingStepSelectsReferrers() throws Exception {
        onSampleHeap(walker -> {
            // Referrers of 6 are 4 and 5; referrer of 7 is 6
            HeapWalker.ChainStep step = last(walker.describe("class:1|in"));
            assertEquals(3, step.objectCount());
            assertEquals(256 + 512 + 1024, step.shallowSize());
            assertEquals("Incoming references", step.title());
        });
    }

    @Test
    void incomingStepFiltersByReferrerClass() throws Exception {
        onSampleHeap(walker -> {
            HeapWalker.ChainStep step = last(walker.describe("class:1|in:0"));
            assertEquals(2, step.objectCount(), "Objects 4 and 5 are Node; object 6 (Big) is filtered out");
            assertEquals(256 + 512, step.shallowSize());
            assertEquals("Incoming references from com.example.Node", step.title());
        });
    }

    @Test
    void outgoingStepSelectsReferencedTargets() throws Exception {
        onSampleHeap(walker -> {
            HeapWalker.ChainStep step = last(walker.describe("class:1|out"));
            assertEquals(1, step.objectCount(), "Object 6 points to 7; 7 has no outgoing references");
            assertEquals(2048, step.shallowSize());
        });
    }

    @Test
    void dominatorStepSelectsImmediateDominators() throws Exception {
        onSampleHeap(walker -> {
            // idom(5) = 3
            assertEquals(1, last(walker.describe("objects:5|dom")).objectCount());
            // idom(0) is SUPER_ROOT, so no dominator object exists
            assertEquals(0, last(walker.describe("objects:0|dom")).objectCount());
        });
    }

    @Test
    void retainedStepSelectsEntireDominatorSubtree() throws Exception {
        onSampleHeap(walker -> {
            HeapWalker.ChainStep step = last(walker.describe("objects:6|retained"));
            assertEquals(2, step.objectCount(), "Object 6 and its dominated child 7");
            assertEquals(3072, step.shallowSize());
            assertEquals(3072, step.retainedSize());
        });
    }

    @Test
    void retainedSetOfRootEqualsAllReachableObjects() throws Exception {
        onSampleHeap(walker -> {
            HeapWalker.ChainStep step = last(walker.describe("objects:0|retained"));
            assertEquals(8, step.objectCount(), "8 of 9 objects are reachable (#8 is unreachable)");
            assertEquals(4080, step.shallowSize());
        });
    }

    @Test
    void selectsExplicitObjectIdsDirectly() throws Exception {
        onSampleHeap(walker -> {
            HeapWalker.ChainStep step = walker.describe("objects:3,4").get(0);
            assertEquals(2, step.objectCount());
            assertEquals(128 + 256, step.shallowSize());
            assertEquals(640 + 256, step.retainedSize(), "Objects 3 and 4 do not dominate each other");
            assertEquals("2 selected objects", step.title());
        });
    }

    @Test
    void narrowsCurrentSelectionByClass() throws Exception {
        onSampleHeap(walker -> {
            HeapWalker.ChainStep step = last(walker.describe("class:1|in|ofclass:0"));
            assertEquals(2, step.objectCount());
            assertEquals("Instances of com.example.Node", step.title());
        });
    }

    @Test
    void typeStepReturnsEmptySetWhenSnapshotHasNoClassEdges() throws Exception {
        onSampleHeap(walker -> {
            // Synthetic sampleHeap only writes field edges without REF_CLASS edges.
            assertEquals(0, last(walker.describe("class:0|type")).objectCount());
        });
    }

    // ---------------- End-to-End Investigation Path ----------------

    @Test
    void tracesFromByteArraysBackToOwningCache() throws Exception {
        onCacheHeap(walker -> {
            // Step 1: Select byte[] from class histogram (4 instances, 13,312 bytes)
            HeapWalker.ChainStep bytes = last(walker.describe("classname:byte[]"));
            assertEquals(4, bytes.objectCount());
            assertEquals(4096 * 3 + 1024, bytes.shallowSize());
            assertEquals(4096 * 3 + 1024, bytes.retainedSize());

            // Step 2: Inspect incoming references (Object[] holds 3, Unrelated holds 1)
            List<HeapWalker.MergedRefRow> incoming =
                    walker.mergedRefs("classname:byte[]", HeapWalker.Direction.IN, 0);
            assertEquals(2, incoming.size());
            HeapWalker.MergedRefRow top = incoming.get(0);
            assertEquals("java.lang.Object[]", top.className());
            assertEquals(1, top.objectCount());
            assertEquals(3, top.edgeCount(), "Three array element references");

            // Step 3: Follow the largest referrer to Object[]
            HeapWalker.ChainStep holder = last(walker.describe("classname:byte[]|in:" + ARRAY_CLS));
            assertEquals(1, holder.objectCount());
            assertEquals(12328, holder.retainedSize());

            // Step 4: Step up one more level to ArrayList
            HeapWalker.ChainStep list = last(walker.describe("classname:byte[]|in:" + ARRAY_CLS + "|in"));
            assertEquals(1, list.objectCount());
            assertEquals(12352, list.retainedSize());

            // Step 5: Holder of ArrayList is Cache
            List<HeapWalker.ObjectRow> owners = walker.objects(
                    "classname:byte[]|in:" + ARRAY_CLS + "|in|in", 0, 10, "retained");
            assertEquals(1, owners.size());
            assertEquals("com.demo.Cache", owners.get(0).className());
            assertEquals(12384, owners.get(0).retainedSize());
        });
    }

    @Test
    void extractsCollectionElementsSkippingInternalBackingArray() throws Exception {
        onCacheHeap(walker -> {
            // ArrayList -> Object[] -> three byte[] elements; internal Object[] backing array is skipped.
            HeapWalker.ChainStep elements = last(walker.describe("class:" + LIST_CLS + "|elements"));
            assertEquals(3, elements.objectCount());
            assertEquals(4096 * 3, elements.shallowSize());
            for (HeapWalker.ObjectRow row : walker.objects("class:" + LIST_CLS + "|elements", 0, 10, "id")) {
                assertEquals("byte[]", row.className());
            }
        });
    }

    @Test
    void selectsAllInstancesLoadedByClassLoader() throws Exception {
        onCacheHeap(walker -> {
            // "app" loader loaded Cache and Unrelated (1 instance each)
            HeapWalker.ChainStep step = walker.describe("loader:app").get(0);
            assertEquals(2, step.objectCount());
            assertEquals(32 + 16, step.shallowSize());
            assertEquals("All instances loaded by app", step.title());

            List<HeapWalker.LoaderRow> loaders = walker.loaders();
            assertEquals(2, loaders.size());
            HeapWalker.LoaderRow bootstrap = loaders.stream()
                    .filter(l -> l.name().equals("bootstrap")).findFirst().orElseThrow();
            assertEquals(3, bootstrap.classCount());
            assertEquals(6, bootstrap.instanceCount(), "1 ArrayList, 1 Object[], 4 byte[]");
        });
    }

    // ---------------- Merged Reference Views ----------------

    @Test
    void aggregatesMergedOutgoingReferencesByClass() throws Exception {
        onSampleHeap(walker -> {
            // Outgoing edges of 6 Nodes: 6 edges to 5 distinct Nodes, 2 edges to 1 Big
            List<HeapWalker.MergedRefRow> rows =
                    walker.mergedRefs("class:0", HeapWalker.Direction.OUT, 0);
            assertEquals(2, rows.size());
            HeapWalker.MergedRefRow node = row(rows, "com.example.Node");
            assertEquals(5, node.objectCount());
            assertEquals(6, node.edgeCount());
            HeapWalker.MergedRefRow big = row(rows, "com.example.Big");
            assertEquals(1, big.objectCount());
            assertEquals(2, big.edgeCount());
            assertTrue(node.fields().contains("next"), "Merged outgoing row should include sampled field name");
        });
    }

    @Test
    void aggregatesMergedIncomingReferencesByClass() throws Exception {
        onCacheHeap(walker -> {
            List<HeapWalker.MergedRefRow> rows =
                    walker.mergedRefs("classname:byte[]", HeapWalker.Direction.IN, 0);
            HeapWalker.MergedRefRow array = row(rows, "java.lang.Object[]");
            assertEquals(1, array.objectCount());
            assertEquals(3, array.edgeCount());
            assertEquals(12328, array.retainedSizeSum());
            HeapWalker.MergedRefRow other = row(rows, "com.demo.Unrelated");
            assertEquals(1, other.objectCount());
            assertTrue(other.fields().contains("payload"), "Incoming field name should be resolved from source edge");
        });
    }

    @Test
    void aggregatesMergedDominatorsAndBucketsGcRootDominatedObjects() throws Exception {
        onCacheHeap(walker -> {
            List<HeapWalker.MergedRefRow> rows =
                    walker.mergedRefs("classname:byte[]", HeapWalker.Direction.DOMINATING, 0);
            assertEquals(2, rows.size());
            assertEquals(3, row(rows, "java.lang.Object[]").edgeCount(), "Object[] dominates three byte[] instances");
            assertEquals(1, row(rows, "com.demo.Unrelated").edgeCount());

            // Top-level GC roots have no dominator object and appear in the dedicated GC-root bucket
            List<HeapWalker.MergedRefRow> roots =
                    walker.mergedRefs("objects:0,6", HeapWalker.Direction.DOMINATING, 0);
            assertEquals(1, roots.size());
            assertEquals("(Held directly by GC root)", roots.get(0).className());
            assertEquals(2, roots.get(0).objectCount());
        });
    }

    @Test
    void breaksDownCurrentSelectionByClass() throws Exception {
        onCacheHeap(walker -> {
            List<HeapWalker.ClassRow> rows = walker.classBreakdown("objects:0,1,3,4", 0);
            assertEquals(3, rows.size());
            HeapWalker.ClassRow bytes = rows.stream()
                    .filter(r -> r.className().equals("byte[]")).findFirst().orElseThrow();
            assertEquals(2, bytes.objectCount());
            assertEquals(8192, bytes.shallowSize());
        });
    }

    // ---------------- Chain Prefix Caching & Backtracking ----------------

    @Test
    void backtrackingAndBranchingPreserveCachedStepMetrics() throws Exception {
        onCacheHeap(walker -> {
            String deep = "classname:byte[]|in:" + ARRAY_CLS + "|in|retained";
            List<HeapWalker.ChainStep> full = walker.describe(deep);
            assertEquals(4, full.size());

            // Step back to step 2 by truncating trailing steps; metrics must match identically.
            List<HeapWalker.ChainStep> back = walker.describe("classname:byte[]|in:" + ARRAY_CLS);
            assertEquals(2, back.size());
            for (int i = 0; i < 2; i++) {
                assertEquals(full.get(i).spec(), back.get(i).spec());
                assertEquals(full.get(i).title(), back.get(i).title());
                assertEquals(full.get(i).objectCount(), back.get(i).objectCount());
                assertEquals(full.get(i).shallowSize(), back.get(i).shallowSize());
                assertEquals(full.get(i).retainedSize(), back.get(i).retainedSize());
            }

            // Branch in another direction from step 2; prefix metrics remain identical.
            List<HeapWalker.ChainStep> other =
                    walker.describe("classname:byte[]|in:" + ARRAY_CLS + "|out");
            assertEquals(back.get(1).objectCount(), other.get(1).objectCount());
            assertEquals(3, last(other).objectCount(), "Object[] references three byte[] elements");
        });
    }

    @Test
    void stepIndicesAndPrefixSpecsReconstructBreadcrumbUrls() throws Exception {
        onCacheHeap(walker -> {
            List<HeapWalker.ChainStep> chain = walker.describe("classname:byte[]|in|dom");
            assertEquals(0, chain.get(0).index());
            assertEquals("classname:byte[]", chain.get(0).spec());
            assertEquals("classname:byte[]|in", chain.get(1).spec());
            assertEquals("classname:byte[]|in|dom", chain.get(2).spec());
        });
    }

    @Test
    void emptySpecReturnsEmptyResults() throws Exception {
        onCacheHeap(walker -> {
            assertTrue(walker.describe("").isEmpty());
            assertTrue(walker.objects("", 0, 10, "retained").isEmpty());
            assertTrue(walker.classBreakdown("", 0).isEmpty());
            assertTrue(walker.mergedRefs("", HeapWalker.Direction.IN, 0).isEmpty());
        });
    }

    // ---------------- Pagination, Sorting & Validation ----------------

    @Test
    void paginatesObjectListSortedByRetainedSizeOrId() throws Exception {
        onCacheHeap(walker -> {
            List<HeapWalker.ObjectRow> first = walker.objects("classname:byte[]", 0, 2, "retained");
            assertEquals(2, first.size());
            assertEquals(4096, first.get(0).retainedSize());
            List<HeapWalker.ObjectRow> second = walker.objects("classname:byte[]", 2, 2, "retained");
            assertEquals(2, second.size());
            assertEquals(1024, second.get(1).retainedSize(), "Smallest object sorts last");

            List<HeapWalker.ObjectRow> byId = walker.objects("classname:byte[]", 0, 10, "id");
            assertEquals(List.of(3, 4, 5, 7),
                    byId.stream().map(HeapWalker.ObjectRow::objectId).toList());
        });
    }

    @Test
    void topObjectsSelectsHighestRetainedSizes() throws Exception {
        onCacheHeap(walker -> {
            int[] top = walker.topObjects("classname:byte[]", 2);
            assertEquals(2, top.length);
            assertTrue(top[0] >= 3 && top[0] <= 5, "Top two must come from the 4096-byte arrays");
        });
    }

    @Test
    void unknownClassNameOrClassLoaderThrowsDescriptiveException() throws Exception {
        onCacheHeap(walker -> {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> walker.describe("classname:com.nowhere.Nope"));
            assertTrue(e.getMessage().contains("com.nowhere.Nope"));
            assertThrows(IllegalArgumentException.class, () -> walker.describe("loader:nosuchloader"));
            assertThrows(IllegalArgumentException.class, () -> walker.describe("class:9999"));
        });
    }

    @Test
    void acceptsBothSourceClassNameAndJvmDescriptor() throws Exception {
        onCacheHeap(walker -> {
            // UI displays byte[] whereas snapshots store [B; both must resolve identically.
            assertEquals(walker.describe("classname:byte[]").get(0).objectCount(),
                    walker.describe("classname:[B").get(0).objectCount());
        });
    }

    // ---------------- Heap vs. Disk Storage Parity ----------------

    @Test
    void diskAndHeapStorageModesProduceIdenticalResults() throws Exception {
        Path file = writeCacheHeap();
        String[] specs = {
                "classname:byte[]",
                "classname:byte[]|in",
                "classname:byte[]|in|in",
                "class:" + LIST_CLS + "|elements",
                "objects:0|retained",
                "loader:app",
        };
        @SuppressWarnings("unchecked")
        List<HeapWalker.ChainStep>[] heapResults = new List[specs.length];
        @SuppressWarnings("unchecked")
        List<HeapWalker.MergedRefRow>[] heapRefs = new List[specs.length];
        onHeap(file, StorageMode.HEAP, walker -> {
            for (int i = 0; i < specs.length; i++) {
                heapResults[i] = walker.describe(specs[i]);
                heapRefs[i] = walker.mergedRefs(specs[i], HeapWalker.Direction.IN, 0);
            }
            assertTrue(walker.storageSummary().toLowerCase(Locale.ROOT).contains("heap"),
                    "Heap mode should report JVM heap storage: " + walker.storageSummary());
        });
        onHeap(file, StorageMode.DISK, walker -> {
            for (int i = 0; i < specs.length; i++) {
                assertEquals(heapResults[i], walker.describe(specs[i]),
                        specs[i] + " chain step statistics mismatch");
                assertEquals(heapRefs[i], walker.mergedRefs(specs[i], HeapWalker.Direction.IN, 0),
                        specs[i] + " merged incoming references mismatch");
            }
            assertTrue(walker.storageSummary().toLowerCase(Locale.ROOT).contains("page"),
                    "Disk mode should report page cache statistics: " + walker.storageSummary());
        });
    }

    @Test
    void closedWalkerRejectsFurtherQueries() throws Exception {
        Path file = writeCacheHeap();
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            try (ReverseRefIndex reverse = ReverseRefIndex.build(graph);
                 DominatorTree dominators = DominatorTree.compute(graph, reverse)) {
                HeapWalker walker = new HeapWalker(graph, dominators, reverse, StorageMode.HEAP);
                assertNotNull(walker.describe("class:0"));
                walker.close();
                walker.close();   // Closing twice must be idempotent
                assertThrows(IllegalStateException.class, () -> walker.describe("class:0"));
            }
        }
    }

    // ---------------- Step CacheHit Identity ----------------

    @Test
    void repeatedDescribeReusesCachedChainStep() throws Exception {
        onSampleHeap(walker -> {
            List<HeapWalker.ChainStep> a = walker.describe("class:0");
            List<HeapWalker.ChainStep> b = walker.describe("class:0");
            assertEquals(a, b);
            assertSame(a.get(0).spec(), b.get(0).spec());
        });
    }

    private static HeapWalker.ChainStep last(List<HeapWalker.ChainStep> chain) {
        return chain.get(chain.size() - 1);
    }

    private static HeapWalker.MergedRefRow row(List<HeapWalker.MergedRefRow> rows, String className) {
        return rows.stream().filter(r -> r.className().equals(className)).findFirst()
                .orElseThrow(() -> new AssertionError("Missing row for " + className + " in " + rows));
    }
}
