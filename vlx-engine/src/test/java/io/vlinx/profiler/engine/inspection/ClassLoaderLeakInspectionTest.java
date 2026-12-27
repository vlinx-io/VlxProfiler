package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.objectset.RefEdgeCodec;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ClassLoaderLeakInspection} on a synthetic heap containing one single-instance
 * application class loader, five leaked web-app class loaders, and background objects.
 */
class ClassLoaderLeakInspectionTest {

    @TempDir
    Path tempDir;

    /** Number of leaked web-app class loaders (> MIN_INSTANCES = 3, vs. 1 app loader). */
    private static final int LEAKED_LOADERS = 5;
    private static final long LOADER_SHALLOW = 104;
    /** Bytes exclusively retained by each leaked loader so savings exceed minSavingsBytes. */
    private static final long HELD_BYTES = 64 * 1024;

    private Path writeHeap() throws IOException {
        Path file = tempDir.resolve("loaders.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21");
            // Loader types are discovered by deduplicating the defining-loader column of ClassTable.
            int appLoaderCls = w.internClass("jdk/internal/loader/ClassLoaders$AppClassLoader",
                    "bootstrap", LOADER_SHALLOW, -1, 0);
            int webLoaderCls = w.internClass("org/acme/WebAppClassLoader",
                    "jdk.internal.loader.ClassLoaders$AppClassLoader", LOADER_SHALLOW, -1, 0);
            int bytesCls = w.internClass("[B", "bootstrap", 0, -1, 0);
            // Classes defined by WebAppClassLoader register it as an active class loader type.
            int serviceCls = w.internClass("com/acme/Service", "org.acme.WebAppClassLoader",
                    32, -1, 0);
            int repoCls = w.internClass("com/acme/Repo", "org.acme.WebAppClassLoader", 32, -1, 0);

            // 0: single AppClassLoader (must not be reported)
            // 1..5: five WebAppClassLoader instances (must be reported)
            // 6..10: byte[] buffers retained by each WebAppClassLoader
            // 11, 12: background objects
            int objectCount = 1 + LEAKED_LOADERS * 2 + 2;
            int[] classOf = new int[objectCount];
            long[] shallow = new long[objectCount];
            int[][] refs = new int[objectCount][];

            classOf[0] = appLoaderCls;
            shallow[0] = LOADER_SHALLOW;
            refs[0] = new int[0];
            for (int i = 0; i < LEAKED_LOADERS; i++) {
                int loader = 1 + i;
                int held = 1 + LEAKED_LOADERS + i;
                classOf[loader] = webLoaderCls;
                shallow[loader] = LOADER_SHALLOW;
                refs[loader] = new int[]{held};
                classOf[held] = bytesCls;
                shallow[held] = HELD_BYTES;
                refs[held] = new int[0];
            }
            classOf[objectCount - 2] = serviceCls;
            shallow[objectCount - 2] = 32;
            refs[objectCount - 2] = new int[0];
            classOf[objectCount - 1] = repoCls;
            shallow[objectCount - 1] = 32;
            refs[objectCount - 1] = new int[0];

            long totalRefs = 0;
            for (int[] out : refs) {
                totalRefs += out.length;
            }
            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(objectCount)) {
                long refStart = 0;
                for (int i = 0; i < objectCount; i++) {
                    // Mark loaders as GC roots to simulate pinned references
                    int flags = i <= LEAKED_LOADERS ? HeapGraph.FLAG_GC_ROOT : 0;
                    ow.add(classOf[i], shallow[i], refStart, refs[i].length, flags);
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
                for (int i = 0; i <= LEAKED_LOADERS; i++) {
                    rr.add(i, VlxFormat.ROOT_JAVA_FRAME, -1, -1);
                }
            }
        }
        return file;
    }

    private List<Finding> run() throws Exception {
        Path file = writeHeap();
        try (SnapshotReader reader = SnapshotReader.open(file);
             HeapGraph graph = reader.heapGraph();
             DominatorTree dominators = DominatorTree.compute(graph, StorageMode.HEAP)) {
            InspectionContext context = new InspectionContext(graph, dominators,
                    RefEdgeCodec.detect(graph), InspectionOptions.defaults());
            return new ClassLoaderLeakInspection().run(context);
        }
    }

    @Test
    void reportsOnlyClassLoaderExceedingInstanceThreshold() throws Exception {
        List<Finding> findings = run();
        assertEquals(1, findings.size(),
                "Only WebAppClassLoader (5 instances) should report, not AppClassLoader (1); got: "
                        + findings);
        Finding f = findings.get(0);
        assertEquals(LEAKED_LOADERS, f.objectCount());
        assertTrue(f.title().contains("WebAppClassLoader"), f.title());
        // Two loaded classes: com.acme.Service and com.acme.Repo
        assertTrue(f.title().contains("2 loaded classes"), f.title());
    }

    @Test
    void estimatedSavingsCountExtraInstancesBeyondOneActiveLoader() throws Exception {
        Finding f = run().get(0);
        // 5 loaders each retaining 104 + 65536 bytes; reclaiming the 4 extra instances saves 4x perInstance
        long perInstance = LOADER_SHALLOW + HELD_BYTES;
        assertEquals(LEAKED_LOADERS * perInstance, f.retainedBytes());
        assertEquals((LEAKED_LOADERS - 1) * perInstance, f.savingsBytes());
    }

    @Test
    void bootstrapPlaceholderIsNotTreatedAsClassLoaderClass() throws Exception {
        List<Finding> findings = run();
        for (Finding f : findings) {
            assertTrue(!f.title().contains("bootstrap"), f.title());
        }
    }
}
