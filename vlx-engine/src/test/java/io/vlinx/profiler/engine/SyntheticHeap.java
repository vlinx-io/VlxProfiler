package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotWriter;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Constant-memory streaming generator for large synthetic heap snapshots used in scalability and
 * disk-spilling consistency tests.
 *
 * <h2>Design</h2>
 *
 * <p>Computes {@code refStart} in closed form rather than materializing per-object degree arrays,
 * keeping generator memory independent of {@code objectCount} even at 100M+ objects.
 *
 * <p>Graph topology combines a shallow {@code fanout}-ary spanning tree (object {@code i} points to
 * {@code fanout * i + 1 .. fanout * i + fanout}) with {@code crossRefs} cross-edges per object
 * (~99.9% local to nearby indices and ~0.1% global), mirroring real heap locality while forcing
 * non-trivial dominator computations.
 *
 * <p>Object {@code i} has shallow size {@code 16 + (i % 64)}, yielding an exact closed-form total
 * shallow size for assertions.
 */
final class SyntheticHeap {

    private SyntheticHeap() {
    }

    /** Shallow size of {@code objectId} in bytes. */
    static long shallowSizeOf(int objectId) {
        return 16 + (objectId % 64);
    }

    /** Exact sum of shallow sizes across {@code 0 .. objectCount - 1}. */
    static long totalShallowSize(int objectCount) {
        long full = objectCount / 64;
        long rest = objectCount % 64;
        return 16L * objectCount + full * 2016L + rest * (rest - 1) / 2;
    }

    /** Total reference edges: {@code objectCount - 1} tree edges plus {@code crossRefs * objectCount} cross-edges. */
    static long totalRefCount(int objectCount, int crossRefs) {
        return (long) objectCount - 1 + (long) crossRefs * objectCount;
    }

    /**
     * Streams a synthetic heap snapshot where all edges are strong references.
     *
     * @param fanout    branching factor of the backbone tree
     * @param crossRefs additional cross-edges per object
     */
    static void write(Path file, int objectCount, int fanout, int crossRefs, long seed)
            throws IOException {
        write(file, objectCount, fanout, crossRefs, seed, false);
    }

    /**
     * Streams a synthetic heap snapshot, optionally assigning soft/weak/phantom/finalizer strengths
     * to a subset of edges.
     *
     * @param mixedStrength if {@code true}, assigns strengths via {@link #strengthOf}; otherwise all strong
     */
    static void write(Path file, int objectCount, int fanout, int crossRefs, long seed,
                      boolean mixedStrength) throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.10");
            w.putMeta("process.name", "synthetic-big-heap");

            int classCount = 16;
            int[] classIds = new int[classCount];
            for (int i = 0; i < classCount; i++) {
                classIds[i] = w.internClass("com/example/big/Node" + i, null, 32, -1, 0);
            }
            int fieldName = w.internString("ref");

            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(objectCount)) {
                for (int i = 0; i < objectCount; i++) {
                    ow.add(classIds[i % classCount], shallowSizeOf(i),
                            refStartOf(i, objectCount, fanout, crossRefs),
                            treeChildCount(i, objectCount, fanout) + crossRefs,
                            i == 0 ? HeapGraph.FLAG_GC_ROOT : 0);
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(
                    totalRefCount(objectCount, crossRefs))) {
                for (int i = 0; i < objectCount; i++) {
                    int children = treeChildCount(i, objectCount, fanout);
                    for (int k = 0; k < children; k++) {
                        // treeChildCount guarantees target < objectCount, so casting to int is safe.
                        rw.add((int) ((long) fanout * i + 1 + k), VlxFormat.REF_FIELD,
                                mixedStrength ? strengthOf(i, k, true, seed) : 0, fieldName);
                    }
                    for (int k = 0; k < crossRefs; k++) {
                        rw.add(crossTarget(i, k, objectCount, seed), VlxFormat.REF_FIELD,
                                mixedStrength ? strengthOf(i, k, false, seed) : 0, fieldName);
                    }
                }
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_STICKY_CLASS, -1, -1);
            }
        }
    }

    /**
     * Deterministic edge strength (~1/64 of tree edges and ~1/8 of cross-edges are non-strong) so
     * reachability shifts substantially across {@link RetainedOptions} settings.
     */
    private static int strengthOf(int i, int k, boolean treeEdge, long seed) {
        long bits = mix(seed + 0x51ED270BL + (long) i * 0xD6E8FEB86659FD93L
                + (long) k * 0x9E3779B97F4A7C15L + (treeEdge ? 0 : 1)) >>> 1;
        int gate = treeEdge ? 64 : 8;
        if (bits % gate != 0) {
            return VlxFormat.REF_STRENGTH_STRONG;
        }
        return VlxFormat.REF_STRENGTH_SOFT + (int) ((bits >>> 12) % 4);
    }

    /** Number of children of object {@code i} in the backbone tree. */
    private static int treeChildCount(int i, int objectCount, int fanout) {
        long first = (long) fanout * i + 1;
        if (first >= objectCount) {
            return 0;
        }
        return (int) Math.min(fanout, objectCount - first);
    }

    /** Closed-form start index of object {@code i}'s outgoing edges in the reference section. */
    private static long refStartOf(int i, int objectCount, int fanout, int crossRefs) {
        long treeEdges = Math.min((long) fanout * i, (long) objectCount - 1);
        return treeEdges + (long) crossRefs * i;
    }

    /** Target of the {@code k}-th cross-edge of object {@code i} (~1/1024 global, rest within +4096). */
    private static int crossTarget(int i, int k, int objectCount, long seed) {
        long h = mix(seed + (long) i * 0x9E3779B97F4A7C15L + (long) k * 0xBF58476D1CE4E5B9L);
        long bits = h >>> 1;
        if ((bits & 1023L) == 0) {
            return (int) (bits % objectCount);
        }
        return (int) ((i + 1 + (bits >>> 10) % 4096) % objectCount);
    }

    /** SplitMix64 mixing function. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
