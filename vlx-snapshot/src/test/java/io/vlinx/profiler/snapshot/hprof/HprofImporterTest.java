package io.vlinx.profiler.snapshot.hprof;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.HeapRoots;
import io.vlinx.profiler.snapshot.SnapshotReader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Converts a synthetic HPROF dump to a VLX snapshot and verifies classes, objects, reference edges, and GC roots. */
class HprofImporterTest {

    // ---- Class object addresses ----
    private static final long OBJECT_CLASS = 0x1000;
    private static final long REFERENCE_CLASS = 0x1010;
    private static final long SOFT_CLASS = 0x1020;
    private static final long WEAK_CLASS = 0x1030;
    private static final long PHANTOM_CLASS = 0x1040;
    private static final long FINAL_CLASS = 0x1050;
    private static final long FINALIZER_CLASS = 0x1060;
    private static final long HOLDER_CLASS = 0x1070;
    private static final long BYTE_ARRAY_CLASS = 0x1080;
    private static final long OBJECT_ARRAY_CLASS = 0x1090;
    private static final long TRAP_CLASS = 0x10A0;

    // ---- Instance addresses ----
    private static final long HOLDER = 0x2000;
    private static final long SOFT_REF = 0x2010;
    private static final long WEAK_REF = 0x2020;
    private static final long PHANTOM_REF = 0x2030;
    private static final long FINALIZER = 0x2040;
    private static final long TRAP = 0x2050;
    private static final long PAYLOAD = 0x3000;
    private static final long SOFT_PAYLOAD = 0x3010;
    private static final long WEAK_PAYLOAD = 0x3020;
    private static final long PHANTOM_PAYLOAD = 0x3030;
    private static final long FINALIZER_PAYLOAD = 0x3040;
    private static final long TRAP_PAYLOAD = 0x3050;
    private static final long ROSTER = 0x4000;

    @TempDir
    static Path tempDir;

    private static Path snapshot;

    @BeforeAll
    static void convert() throws IOException {
        HprofBuilder b = new HprofBuilder();
        b.loadClass(OBJECT_CLASS, "java/lang/Object");
        b.loadClass(REFERENCE_CLASS, "java/lang/ref/Reference");
        b.loadClass(SOFT_CLASS, "java/lang/ref/SoftReference");
        b.loadClass(WEAK_CLASS, "java/lang/ref/WeakReference");
        b.loadClass(PHANTOM_CLASS, "java/lang/ref/PhantomReference");
        b.loadClass(FINAL_CLASS, "java/lang/ref/FinalReference");
        b.loadClass(FINALIZER_CLASS, "java/lang/ref/Finalizer");
        b.loadClass(HOLDER_CLASS, "com/example/Holder");
        b.loadClass(TRAP_CLASS, "com/example/Trap");
        b.loadClass(BYTE_ARRAY_CLASS, "[B");
        b.loadClass(OBJECT_ARRAY_CLASS, "[Ljava/lang/Object;");
        b.startThread(1, 0, "main", "main");

        b.classDump(OBJECT_CLASS, 0, 0, List.of(), List.of());
        b.classDump(REFERENCE_CLASS, OBJECT_CLASS, 0,
                List.of(new HprofBuilder.Field("referent", HprofBuilder.TYPE_OBJECT),
                        new HprofBuilder.Field("queue", HprofBuilder.TYPE_OBJECT)),
                List.of());
        b.classDump(SOFT_CLASS, REFERENCE_CLASS, 0, List.of(), List.of());
        b.classDump(WEAK_CLASS, REFERENCE_CLASS, 0, List.of(), List.of());
        b.classDump(PHANTOM_CLASS, REFERENCE_CLASS, 0, List.of(), List.of());
        b.classDump(FINAL_CLASS, REFERENCE_CLASS, 0, List.of(), List.of());
        b.classDump(FINALIZER_CLASS, FINAL_CLASS, 0, List.of(), List.of());
        // Static field CACHE points to HOLDER to test REF_STATIC_FIELD emission
        b.classDump(HOLDER_CLASS, OBJECT_CLASS, 0,
                List.of(new HprofBuilder.Field("payload", HprofBuilder.TYPE_OBJECT),
                        new HprofBuilder.Field("count", HprofBuilder.TYPE_INT)),
                List.of(new HprofBuilder.Static("CACHE", HprofBuilder.TYPE_OBJECT, HOLDER)));
        // Ordinary class declaring its own field named "referent"; must remain REF_STRENGTH_STRONG
        b.classDump(TRAP_CLASS, OBJECT_CLASS, 0,
                List.of(new HprofBuilder.Field("referent", HprofBuilder.TYPE_OBJECT)),
                List.of());
        b.classDump(BYTE_ARRAY_CLASS, 0, 0, List.of(), List.of());
        b.classDump(OBJECT_ARRAY_CLASS, OBJECT_CLASS, 0, List.of(), List.of());

        b.instanceDump(HOLDER, HOLDER_CLASS,
                List.of(new HprofBuilder.Value(HprofBuilder.TYPE_OBJECT, PAYLOAD),
                        new HprofBuilder.Value(HprofBuilder.TYPE_INT, 7)));
        b.instanceDump(SOFT_REF, SOFT_CLASS,
                List.of(new HprofBuilder.Value(HprofBuilder.TYPE_OBJECT, SOFT_PAYLOAD),
                        new HprofBuilder.Value(HprofBuilder.TYPE_OBJECT, 0)));
        b.instanceDump(WEAK_REF, WEAK_CLASS,
                List.of(new HprofBuilder.Value(HprofBuilder.TYPE_OBJECT, WEAK_PAYLOAD),
                        new HprofBuilder.Value(HprofBuilder.TYPE_OBJECT, 0)));
        b.instanceDump(PHANTOM_REF, PHANTOM_CLASS,
                List.of(new HprofBuilder.Value(HprofBuilder.TYPE_OBJECT, PHANTOM_PAYLOAD),
                        new HprofBuilder.Value(HprofBuilder.TYPE_OBJECT, 0)));
        b.instanceDump(FINALIZER, FINALIZER_CLASS,
                List.of(new HprofBuilder.Value(HprofBuilder.TYPE_OBJECT, FINALIZER_PAYLOAD),
                        new HprofBuilder.Value(HprofBuilder.TYPE_OBJECT, 0)));
        b.instanceDump(TRAP, TRAP_CLASS,
                List.of(new HprofBuilder.Value(HprofBuilder.TYPE_OBJECT, TRAP_PAYLOAD)));

        b.primitiveArrayDump(PAYLOAD, HprofBuilder.TYPE_BYTE, 100);
        b.primitiveArrayDump(SOFT_PAYLOAD, HprofBuilder.TYPE_BYTE, 200);
        b.primitiveArrayDump(WEAK_PAYLOAD, HprofBuilder.TYPE_BYTE, 300);
        b.primitiveArrayDump(PHANTOM_PAYLOAD, HprofBuilder.TYPE_BYTE, 400);
        b.primitiveArrayDump(FINALIZER_PAYLOAD, HprofBuilder.TYPE_BYTE, 500);
        b.primitiveArrayDump(TRAP_PAYLOAD, HprofBuilder.TYPE_BYTE, 600);
        // Middle 0 element is a null reference and must be omitted from reference edges
        b.objectArrayDump(ROSTER, OBJECT_ARRAY_CLASS, new long[]{HOLDER, 0, SOFT_REF});

        b.root(0x05, HOLDER_CLASS, null, null);              // sticky class
        b.root(0x03, HOLDER, 1, 0);                          // java frame on thread serial 1
        b.rootJniGlobal(ROSTER);

        snapshot = tempDir.resolve("built.vlxsnap");
        HprofImporter.Options options = new HprofImporter.Options();
        HprofImporter.Result result = HprofImporter.convert(
                b.write(tempDir.resolve("built.hprof")), snapshot, options, null);
        assertEquals(0, result.danglingRefs, "Synthetic HPROF dump must not contain dangling references");
        assertEquals(0, result.duplicateObjects);
    }

    @Test
    void objectsAndClassesAreCounted() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            // 11 class objects + 6 instances + 6 byte[] + 1 Object[]
            assertEquals(11 + 6 + 6 + 1, g.objectCount());
            ClassTable classes = reader.classes();
            assertTrue(classes.findByName("com/example/Holder") >= 0);
            assertTrue(classes.findByName("[B") >= 0);
            assertTrue(classes.isArray(classes.findByName("[B")));
            assertEquals(classes.findByName("java/lang/Object"),
                    classes.superClassId(classes.findByName("com/example/Holder")));
        }
    }

    @Test
    void referentEdgesCarryTheRightStrength() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            assertEquals(VlxFormat.REF_STRENGTH_SOFT,
                    strengthOfReferent(g, "java/lang/ref/SoftReference"));
            assertEquals(VlxFormat.REF_STRENGTH_WEAK,
                    strengthOfReferent(g, "java/lang/ref/WeakReference"));
            assertEquals(VlxFormat.REF_STRENGTH_PHANTOM,
                    strengthOfReferent(g, "java/lang/ref/PhantomReference"));
            // Finalizer inherits from FinalReference; strength must resolve up the hierarchy
            assertEquals(VlxFormat.REF_STRENGTH_FINALIZER,
                    strengthOfReferent(g, "java/lang/ref/Finalizer"));
            // Ordinary class with a field named "referent" must not be misclassified
            assertEquals(VlxFormat.REF_STRENGTH_STRONG,
                    strengthOfReferent(g, "com/example/Trap"));
        }
    }

    @Test
    void ordinaryEdgesStayStrongAndKeepTheirKind() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            int holder = findInstanceOf(g, "com/example/Holder");
            long edge = -1;
            for (int i = 0; i < g.refCountOf(holder); i++) {
                long e = g.refStartOf(holder) + i;
                if ("payload".equals(g.refNameAt(e))) {
                    edge = e;
                }
            }
            assertTrue(edge >= 0, "Missing Holder.payload reference edge");
            assertEquals(VlxFormat.REF_FIELD, g.refKindAt(edge));
            assertEquals(VlxFormat.REF_STRENGTH_STRONG, g.refStrengthAt(edge));
            assertEquals("[B", g.classes().name(g.classIdOf(g.refTargetAt(edge))));

            // Array element edges have kind REF_ARRAY_ELEMENT, empty field name, and omit null slots
            int roster = findInstanceOf(g, "[Ljava/lang/Object;");
            assertEquals(2 + 1, g.refCountOf(roster), "Two non-null elements plus one REF_CLASS edge");
            long first = g.refStartOf(roster);
            assertEquals(VlxFormat.REF_ARRAY_ELEMENT, g.refKindAt(first));
            assertEquals("", g.refNameAt(first));

            // Static field edge on class object
            int holderClass = findClassObjectOf(g, "com/example/Holder");
            boolean sawStatic = false;
            for (int i = 0; i < g.refCountOf(holderClass); i++) {
                long e = g.refStartOf(holderClass) + i;
                if (g.refKindAt(e) == VlxFormat.REF_STATIC_FIELD) {
                    assertEquals("CACHE", g.refNameAt(e));
                    assertEquals(holder, g.refTargetAt(e));
                    sawStatic = true;
                }
            }
            assertTrue(sawStatic, "Missing REF_STATIC_FIELD edge on Holder class object");
        }
    }

    @Test
    void rootsAreRecordedAndFlagged() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            HeapRoots roots = g.roots();
            assertEquals(3, roots.count());
            int holder = findInstanceOf(g, "com/example/Holder");
            assertTrue(g.isGcRoot(holder), "Object referenced from Java frame must be flagged as GC root");

            boolean sawFrameRoot = false;
            for (int i = 0; i < roots.count(); i++) {
                if (roots.objectIdAt(i) == holder) {
                    assertEquals(VlxFormat.ROOT_JAVA_FRAME, roots.rootTypeAt(i));
                    assertEquals(0, roots.threadIdAt(i), "Java frame root must map to thread ID 0");
                    sawFrameRoot = true;
                }
            }
            assertTrue(sawFrameRoot);
            assertEquals("main", reader.threads().name(0));
        }
    }

    @Test
    void shallowSizeCountsHeaderAndPadding() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            // Holder has one oop field and one int: 12-byte header + 4 + 4 = 20, aligned to 24
            // (raw HPROF instanceSize would report 12).
            int holder = findInstanceOf(g, "com/example/Holder");
            assertEquals(24, g.shallowSizeOf(holder));
            // byte[100]: 16-byte array header + 100, aligned to 120
            int payload = g.refTargetAt(g.refStartOf(holder));
            assertEquals("[B", g.classes().name(g.classIdOf(payload)));
            assertEquals(120, g.shallowSizeOf(payload));
        }
    }

    @Test
    void classRefsCanBeTurnedOff() throws IOException {
        HprofBuilder b = new HprofBuilder();
        b.loadClass(OBJECT_CLASS, "java/lang/Object");
        b.loadClass(BYTE_ARRAY_CLASS, "[B");
        b.loadClass(OBJECT_ARRAY_CLASS, "[Ljava/lang/Object;");
        b.classDump(OBJECT_CLASS, 0, 0, List.of(), List.of());
        b.classDump(BYTE_ARRAY_CLASS, 0, 0, List.of(), List.of());
        b.classDump(OBJECT_ARRAY_CLASS, OBJECT_CLASS, 0, List.of(), List.of());
        b.primitiveArrayDump(PAYLOAD, HprofBuilder.TYPE_BYTE, 8);
        b.objectArrayDump(ROSTER, OBJECT_ARRAY_CLASS, new long[]{PAYLOAD});
        b.rootJniGlobal(ROSTER);

        Path hprof = tempDir.resolve("noclassrefs.hprof");
        Path out = tempDir.resolve("noclassrefs.vlxsnap");
        HprofImporter.Options options = new HprofImporter.Options();
        options.classRefs = false;
        HprofImporter.Result result = HprofImporter.convert(b.write(hprof), out, options, null);
        // Remaining 2 edges: one array element edge + [Ljava/lang/Object; superclass edge
        assertEquals(2, result.refCount, "REF_CLASS edges must be omitted when classRefs is false");
        assertNotNull(out);
    }

    // ---------------- Helpers ----------------

    private static int findInstanceOf(HeapGraph g, String className) {
        for (int i = 0; i < g.objectCount(); i++) {
            if ((g.flagsOf(i) & HeapGraph.FLAG_CLASS) == 0
                    && className.equals(g.classes().name(g.classIdOf(i)))) {
                return i;
            }
        }
        throw new AssertionError("No instance found for class " + className);
    }

    private static int findClassObjectOf(HeapGraph g, String className) {
        for (int i = 0; i < g.objectCount(); i++) {
            if ((g.flagsOf(i) & HeapGraph.FLAG_CLASS) != 0
                    && className.equals(g.classes().name(g.classIdOf(i)))) {
                return i;
            }
        }
        throw new AssertionError("No class object found for " + className);
    }

    private static int strengthOfReferent(HeapGraph g, String className) {
        int obj = findInstanceOf(g, className);
        for (int i = 0; i < g.refCountOf(obj); i++) {
            long e = g.refStartOf(obj) + i;
            if ("referent".equals(g.refNameAt(e))) {
                return g.refStrengthAt(e);
            }
        }
        throw new AssertionError("No referent edge found on " + className);
    }
}
