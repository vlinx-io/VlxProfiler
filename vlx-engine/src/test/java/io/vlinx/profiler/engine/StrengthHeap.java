package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotWriter;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Hand-calculated synthetic heap containing all five Java reference strengths, used to test
 * reference-strength filtering in {@link RetainedOptions} and {@link DominatorTree}.
 *
 * <h2>Graph Topology</h2>
 *
 * <pre>
 *   0 Holder (GC root, 32 B)
 *     +-- strong ----&gt; 1 SoftReference (32 B)
 *     |                  +-- soft ------&gt; 2 byte[] (1,000,000 B)
 *     +-- strong ----&gt; 3 WeakReference (32 B)
 *     |                  +-- weak ------&gt; 4 byte[] (200,000 B)
 *     +-- strong ----&gt; 5 PhantomReference (32 B)
 *     |                  +-- phantom ---&gt; 6 byte[] (30,000 B)
 *     +-- strong ----&gt; 7 Finalizer (32 B)
 *     |                  +-- finalizer -&gt; 8 byte[] (4,000 B)
 *     +-- strong ----&gt; 9 Payload (64 B)
 * </pre>
 *
 * <p>Each non-strong payload has no other incoming edges, so disabling its reference strength makes
 * that payload unreachable (0 retained size) and subtracts its bytes from {@code Holder}.
 */
final class StrengthHeap {

    static final int HOLDER = 0;
    static final int SOFT_REF = 1;
    static final int SOFT_PAYLOAD = 2;
    static final int WEAK_REF = 3;
    static final int WEAK_PAYLOAD = 4;
    static final int PHANTOM_REF = 5;
    static final int PHANTOM_PAYLOAD = 6;
    static final int FINALIZER_REF = 7;
    static final int FINALIZER_PAYLOAD = 8;
    static final int STRONG_PAYLOAD = 9;

    static final long HOLDER_SIZE = 32;
    static final long REF_SIZE = 32;
    static final long SOFT_BYTES = 1_000_000;
    static final long WEAK_BYTES = 200_000;
    static final long PHANTOM_BYTES = 30_000;
    static final long FINALIZER_BYTES = 4_000;
    static final long STRONG_BYTES = 64;

    private StrengthHeap() {
    }

    static void write(Path file) throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.10");
            int holderClass = w.internClass("com/example/Holder", null, 32, -1, 0);
            int refClass = w.internClass("java/lang/ref/Reference", null, 32, -1, 0);
            int arrayClass = w.internClass("[B", null, 16, -1, 0);
            int payloadClass = w.internClass("com/example/Payload", null, 64, -1, 0);
            int fieldName = w.internString("referent");

            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(10)) {
                //     classId,     shallowSize, refStart, refCount, flags
                ow.add(holderClass, HOLDER_SIZE, 0, 5, HeapGraph.FLAG_GC_ROOT);
                ow.add(refClass, REF_SIZE, 5, 1, 0);
                ow.add(arrayClass, SOFT_BYTES, 6, 0, 0);
                ow.add(refClass, REF_SIZE, 6, 1, 0);
                ow.add(arrayClass, WEAK_BYTES, 7, 0, 0);
                ow.add(refClass, REF_SIZE, 7, 1, 0);
                ow.add(arrayClass, PHANTOM_BYTES, 8, 0, 0);
                ow.add(refClass, REF_SIZE, 8, 1, 0);
                ow.add(arrayClass, FINALIZER_BYTES, 9, 0, 0);
                ow.add(payloadClass, STRONG_BYTES, 9, 0, 0);
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(9)) {
                int strong = VlxFormat.REF_STRENGTH_STRONG;
                rw.add(SOFT_REF, VlxFormat.REF_FIELD, strong, fieldName);
                rw.add(WEAK_REF, VlxFormat.REF_FIELD, strong, fieldName);
                rw.add(PHANTOM_REF, VlxFormat.REF_FIELD, strong, fieldName);
                rw.add(FINALIZER_REF, VlxFormat.REF_FIELD, strong, fieldName);
                rw.add(STRONG_PAYLOAD, VlxFormat.REF_FIELD, strong, fieldName);
                rw.add(SOFT_PAYLOAD, VlxFormat.REF_FIELD, VlxFormat.REF_STRENGTH_SOFT, fieldName);
                rw.add(WEAK_PAYLOAD, VlxFormat.REF_FIELD, VlxFormat.REF_STRENGTH_WEAK, fieldName);
                rw.add(PHANTOM_PAYLOAD, VlxFormat.REF_FIELD, VlxFormat.REF_STRENGTH_PHANTOM, fieldName);
                rw.add(FINALIZER_PAYLOAD, VlxFormat.REF_FIELD, VlxFormat.REF_STRENGTH_FINALIZER, fieldName);
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(HOLDER, VlxFormat.ROOT_STICKY_CLASS, -1, -1);
            }
        }
    }
}
