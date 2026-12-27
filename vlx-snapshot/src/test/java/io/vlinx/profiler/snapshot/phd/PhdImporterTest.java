package io.vlinx.profiler.snapshot.phd;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.HeapRoots;
import io.vlinx.profiler.snapshot.SnapshotFormatException;
import io.vlinx.profiler.snapshot.SnapshotReader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Converts synthetic PHD heap dumps to VLX snapshots and verifies classes, objects, shallow sizes,
 * reference edges, inferred GC roots, and error handling.
 *
 * <p>Real OpenJ9 dump validation lives in {@code tools/phd_import_check.py}. These unit tests
 * cover option flags and synthetic edge cases (orphan objects, unknown record tags, truncated files,
 * and garbage array-class {@code instanceSize} values).
 */
class PhdImporterTest {

    // ---- Class object addresses ----
    private static final long OBJECT_CLASS = 0x1000;
    private static final long CLASS_CLASS = 0x1100;
    private static final long STRING_CLASS = 0x1200;
    private static final long HOLDER_CLASS = 0x1300;
    private static final long BYTE_ARRAY_CLASS = 0x1400;
    private static final long ORPHAN_CLASS = 0x1500;

    // ---- Instance addresses ----
    private static final long HOLDER = 0x2000;
    private static final long HOLDER2 = 0x2100;
    private static final long ORPHAN = 0x2200;
    private static final long PAYLOAD = 0x3000;
    private static final long ROSTER = 0x4000;

    /** Instance shallow size of {@code java/lang/Class}, used as the shallow size of class objects. */
    private static final int CLASS_INSTANCE_SIZE = 200;

    @TempDir
    static Path tempDir;

    private static Path snapshot;

    /** Builds a small PHD dump with 6 classes, 2 Holders, 1 unreferenced Orphan, 1 byte[], and 1 Object[]. */
    private static PhdBuilder sample() {
        PhdBuilder b = new PhdBuilder();
        b.classRecord(OBJECT_CLASS, 0, 16, "java/lang/Object");
        b.classRecord(CLASS_CLASS, OBJECT_CLASS, CLASS_INSTANCE_SIZE, "java/lang/Class");
        b.classRecord(STRING_CLASS, OBJECT_CLASS, 32, "java/lang/String");
        // Static reference keeps HOLDER reachable so it is not treated as an orphan root
        b.classRecord(HOLDER_CLASS, OBJECT_CLASS, 40, "com/example/Holder", HOLDER);
        // OpenJ9 writes low pointer bits (often negative 32-bit ints) in TAG_CLASS.instanceSize
        // for array classes; ClassTable must normalize array class instanceSize to 0.
        b.classRecord(BYTE_ARRAY_CLASS, OBJECT_CLASS, -1578078968, "[B");
        b.classRecord(ORPHAN_CLASS, OBJECT_CLASS, 24, "com/example/Orphan");

        b.object(HOLDER, HOLDER_CLASS, PAYLOAD, ROSTER);
        // Short object record resolves HOLDER_CLASS through the 4-slot class cache populated above
        b.shortObject(HOLDER2, HOLDER_CLASS, PAYLOAD);
        b.object(ORPHAN, ORPHAN_CLASS);
        b.primitiveArray(PAYLOAD, PhdBuilder.PRIM_BYTE, 100, 120);
        // Element class is java/lang/Object; importer derives [Ljava/lang/Object;.
        // True length is 3 while only 2 non-null references are serialized.
        b.objectArray(ROSTER, OBJECT_CLASS, 3, 40, HOLDER, HOLDER2);
        return b;
    }

    @BeforeAll
    static void convert() throws IOException {
        snapshot = tempDir.resolve("built.vlxsnap");
        PhdImporter.Result result = PhdImporter.convert(
                sample().write(tempDir.resolve("built.phd")), snapshot,
                new PhdImporter.Options(), null);
        assertEquals(0, result.danglingRefs, "Synthetic PHD dump must not contain dangling references");
        assertEquals(0, result.duplicateObjects);
        assertEquals(0, result.objectsWithUnknownClass);
        assertEquals(6, result.phdVersion);
        assertEquals(8, result.wordSize);
    }

    @Test
    void objectsAndClassesAreCounted() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            // 6 class objects + 3 instances + 1 byte[] + 1 Object[]
            assertEquals(6 + 3 + 1 + 1, g.objectCount());
            ClassTable classes = reader.classes();
            assertTrue(classes.findByName("com/example/Holder") >= 0);
            assertEquals(classes.findByName("java/lang/Object"),
                    classes.superClassId(classes.findByName("com/example/Holder")));
        }
    }

    @Test
    void arrayClassNameIsBuiltFromTheElementClass() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            ClassTable classes = reader.classes();
            // Object array record stores element class java/lang/Object; importer derives [Ljava/lang/Object;
            int arrayClass = classes.findByName("[Ljava/lang/Object;");
            assertTrue(arrayClass >= 0, "Object array class name was not derived from element class");
            assertTrue(classes.isArray(arrayClass));
            assertFalse((classes.flags(arrayClass) & ClassTable.FLAG_PRIMITIVE_ARRAY) != 0);

            int byteArray = classes.findByName("[B");
            assertTrue(byteArray >= 0);
            assertTrue((classes.flags(byteArray) & ClassTable.FLAG_PRIMITIVE_ARRAY) != 0);
            // Non-size garbage int in array TAG_CLASS record must be normalized to 0 in ClassTable
            assertEquals(0, classes.instanceSize(byteArray));
        }
    }

    @Test
    void shallowSizesComeFromTheFileNotFromAGuess() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            // Ordinary instance shallow size comes directly from TAG_CLASS.instanceSize
            assertEquals(40, g.shallowSizeOf(findInstanceOf(g, "com/example/Holder")));
            // Array shallow sizes come directly from the v6 array size word field
            assertEquals(120, g.shallowSizeOf(findInstanceOf(g, "[B")));
            assertEquals(40, g.shallowSizeOf(findInstanceOf(g, "[Ljava/lang/Object;")));
            // Class objects use java/lang/Class's instanceSize
            assertEquals(CLASS_INSTANCE_SIZE,
                    g.shallowSizeOf(findClassObjectOf(g, "com/example/Holder")));
        }
    }

    @Test
    void shortRecordsResolveTheirClassThroughTheCache() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            int found = 0;
            for (int i = 0; i < g.objectCount(); i++) {
                if ((g.flagsOf(i) & HeapGraph.FLAG_CLASS) == 0
                        && "com/example/Holder".equals(g.classes().name(g.classIdOf(i)))) {
                    found++;
                }
            }
            // One emitted as a long object record, one emitted as a short cache-indexed record
            assertEquals(2, found, "Short object record failed to resolve its class from the cache");
        }
    }

    @Test
    void edgeKindsFollowTheRecordTheyCameFrom() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            int holder = findInstanceOf(g, "com/example/Holder");
            // Two field edges plus one REF_CLASS edge
            assertEquals(3, g.refCountOf(holder));
            long first = g.refStartOf(holder);
            assertEquals(VlxFormat.REF_FIELD, g.refKindAt(first));
            // PHD omits field names and referent metadata
            assertEquals("", g.refNameAt(first));
            assertEquals(VlxFormat.REF_STRENGTH_STRONG, g.refStrengthAt(first));

            int roster = findInstanceOf(g, "[Ljava/lang/Object;");
            assertEquals(2, g.refCountOf(roster), "Two non-null array element edges (no REF_CLASS edge on PHD arrays)");
            assertEquals(VlxFormat.REF_ARRAY_ELEMENT, g.refKindAt(g.refStartOf(roster)));

            int holderClass = findClassObjectOf(g, "com/example/Holder");
            // One static field edge plus one REF_SUPERCLASS edge
            assertEquals(2, g.refCountOf(holderClass));
            assertEquals(VlxFormat.REF_STATIC_FIELD, g.refKindAt(g.refStartOf(holderClass)));
            assertEquals(holder, g.refTargetAt(g.refStartOf(holderClass)));
            assertEquals(VlxFormat.REF_SUPERCLASS, g.refKindAt(g.refStartOf(holderClass) + 1));
        }
    }

    @Test
    void rootsAreInferredFromClassObjectsAndOrphans() throws IOException {
        try (SnapshotReader reader = SnapshotReader.open(snapshot);
             HeapGraph g = reader.heapGraph()) {
            HeapRoots roots = g.roots();
            // 6 class objects + 1 unreferenced Orphan instance
            assertEquals(6 + 1, roots.count());

            int orphan = findInstanceOf(g, "com/example/Orphan");
            assertTrue(g.isGcRoot(orphan), "Unreferenced instance must be promoted to an inferred GC root");
            // Referenced by static field, so not an orphan
            assertFalse(g.isGcRoot(findInstanceOf(g, "com/example/Holder")));
            // Referenced by array element/field, so not an orphan
            assertFalse(g.isGcRoot(findInstanceOf(g, "[B")));

            boolean sawSticky = false;
            boolean sawUnknown = false;
            for (int i = 0; i < roots.count(); i++) {
                if (roots.objectIdAt(i) == orphan) {
                    assertEquals(VlxFormat.ROOT_UNKNOWN, roots.rootTypeAt(i),
                            "Inferred orphan roots must use ROOT_UNKNOWN");
                    sawUnknown = true;
                } else {
                    assertEquals(VlxFormat.ROOT_STICKY_CLASS, roots.rootTypeAt(i));
                    sawSticky = true;
                }
            }
            assertTrue(sawSticky);
            assertTrue(sawUnknown);
        }
    }

    @Test
    void orphanRootsCanBeTurnedOff() throws IOException {
        Path out = tempDir.resolve("noorphan.vlxsnap");
        PhdImporter.Options options = new PhdImporter.Options();
        options.orphanRoots = false;
        PhdImporter.Result result = PhdImporter.convert(
                sample().write(tempDir.resolve("noorphan.phd")), out, options, null);
        assertEquals(6, result.rootCount, "Only class objects should be roots when orphanRoots is false");
        assertEquals(6, result.classRoots);
        assertEquals(0, result.orphanRoots);
        try (SnapshotReader reader = SnapshotReader.open(out);
             HeapGraph g = reader.heapGraph()) {
            assertFalse(g.isGcRoot(findInstanceOf(g, "com/example/Orphan")));
        }
    }

    @Test
    void classRefsCanBeTurnedOff() throws IOException {
        Path out = tempDir.resolve("noclassrefs.vlxsnap");
        PhdImporter.Options options = new PhdImporter.Options();
        options.classRefs = false;
        PhdImporter.Result result = PhdImporter.convert(
                sample().write(tempDir.resolve("noclassrefs.phd")), out, options, null);
        // 6 serialized edges (Holder x2, Holder2 x1, Object[] x2, static x1) + 5 superclass edges
        assertEquals(6 + 5, result.refCount);
        try (SnapshotReader reader = SnapshotReader.open(out);
             HeapGraph g = reader.heapGraph()) {
            assertEquals(2, g.refCountOf(findInstanceOf(g, "com/example/Holder")),
                    "REF_CLASS edges must be omitted when classRefs is false");
        }
    }

    /**
     * Verifies that array header size and heap reference width (4 vs. 8 bytes) are measured directly
     * from primitive and object array records rather than guessed from dump file size.
     */
    @Test
    void referenceWidthIsMeasuredFromTheArrayRecords() throws IOException {
        // 16-byte array header + 16 * 4-byte references = 80 bytes (compressed references)
        assertEquals(4, measureReferenceWidth(80, "compressed"));
        // 16-byte array header + 16 * 8-byte references = 144 bytes (uncompressed references)
        assertEquals(8, measureReferenceWidth(144, "uncompressed"));
    }

    private static int measureReferenceWidth(int objectArraySizeBytes, String name)
            throws IOException {
        PhdBuilder b = new PhdBuilder();
        b.classRecord(OBJECT_CLASS, 0, 16, "java/lang/Object");
        b.classRecord(CLASS_CLASS, OBJECT_CLASS, CLASS_INSTANCE_SIZE, "java/lang/Class");
        // byte[100] occupies 120 bytes: 100 payload bytes aligned to 104 + 16-byte array header
        b.primitiveArray(PAYLOAD, PhdBuilder.PRIM_BYTE, 100, 120);
        b.objectArray(ROSTER, OBJECT_CLASS, 16, objectArraySizeBytes);
        PhdImporter.Result r = PhdImporter.convert(
                b.write(tempDir.resolve(name + ".phd")), tempDir.resolve(name + ".vlxsnap"),
                new PhdImporter.Options(), null);
        assertEquals(16, r.arrayHeaderBytes, "Measured array header byte size mismatch");
        return r.heapReferenceBytes;
    }

    @Test
    void unsupportedVersionIsRefusedInsteadOfGuessed() throws IOException {
        Path phd = sample().version(5).write(tempDir.resolve("v5.phd"));
        SnapshotFormatException e = assertThrows(SnapshotFormatException.class,
                () -> PhdImporter.convert(phd, tempDir.resolve("v5.vlxsnap")));
        assertTrue(e.getMessage().contains("version 5"), e.getMessage());
        assertTrue(e.getMessage().contains("version 6"), e.getMessage());
    }

    @Test
    void allObjectsHashedIsRefusedBecauseThereIsNoSampleToCheckAgainst() throws IOException {
        Path phd = sample().flags(1 | 2 | 4).write(tempDir.resolve("hashed.phd"));
        SnapshotFormatException e = assertThrows(SnapshotFormatException.class,
                () -> PhdImporter.convert(phd, tempDir.resolve("hashed.vlxsnap")));
        assertTrue(e.getMessage().contains("hash code"), e.getMessage());
    }

    /**
     * Unrecognized record tags must fail fast with both the tag value and the file offset because
     * PHD records lack length prefixes and cannot be skipped safely.
     */
    @Test
    void unknownRecordTagStopsAndSaysWhereItIs() throws IOException {
        PhdBuilder b = sample();
        b.rawByte(0x01);
        Path phd = b.write(tempDir.resolve("badtag.phd"));
        SnapshotFormatException e = assertThrows(SnapshotFormatException.class,
                () -> PhdImporter.convert(phd, tempDir.resolve("badtag.vlxsnap")));
        assertTrue(e.getMessage().contains("0x1"), e.getMessage());
        assertTrue(e.getMessage().contains("file offset"), e.getMessage());
    }

    @Test
    void truncatedFileIsRefused() throws IOException {
        Path phd = sample().writeWithoutEndTag(tempDir.resolve("truncated.phd"));
        SnapshotFormatException e = assertThrows(SnapshotFormatException.class,
                () -> PhdImporter.convert(phd, tempDir.resolve("truncated.vlxsnap")));
        assertTrue(e.getMessage().contains("Unexpected end of PHD file"), e.getMessage());
    }

    @Test
    void headerIsRecognisedByItsFirstBytes() throws IOException {
        Path phd = sample().write(tempDir.resolve("magic.phd"));
        assertTrue(PhdImporter.looksLikePhd(phd));

        Path notPhd = tempDir.resolve("notphd.bin");
        Files.write(notPhd, "JAVA PROFILE 1.0.2\0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertFalse(PhdImporter.looksLikePhd(notPhd));

        Path tooShort = tempDir.resolve("short.bin");
        Files.write(tooShort, new byte[]{0, 0x12});
        assertFalse(PhdImporter.looksLikePhd(tooShort));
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
}
