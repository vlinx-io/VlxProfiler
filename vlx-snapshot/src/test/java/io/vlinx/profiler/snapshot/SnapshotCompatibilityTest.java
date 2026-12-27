package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compatibility contracts: skip unknown section types cleanly and reject bad magic or major versions. */
class SnapshotCompatibilityTest {

    @TempDir
    Path tempDir;

    @Test
    void skipsUnknownSectionsWithoutFailing() throws IOException {
        Path file = tempDir.resolve("future.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            TestSnapshotFactory.fillCpu(w);
            // Simulate a future section type unknown to the current engine.
            try (SnapshotWriter.SectionBuffer s = w.beginSection(99)) {
                s.varint(1);
                s.utf8("future section payload");
                s.endRecord();
            }
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertEquals(5, r.cpuSamples().size(), "Unknown sections must not affect parsing known sections");
            assertTrue(r.hasSection(99));
            assertArrayEquals(new int[]{99}, r.unknownSectionTypes());
        }
    }

    @Test
    void legacySnapshotWithoutThreadDumpsReturnsEmptyDumps() throws IOException {
        // Snapshots recorded before section 18 (Thread Dumps) must yield empty dumps rather than failing.
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("nodumps.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertEquals(0, r.threadDumps().count());
            assertEquals(5, r.cpuSamples().size());
            assertEquals(0, r.unknownSectionTypes().length);
        }
    }

    @Test
    void snapshotWithThreadDumpsAndUnknownFutureSectionOpensCleanly() throws IOException {
        // Forward compatibility: snapshots carrying newer unknown sections must still expose known sections.
        Path file = tempDir.resolve("newer.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            TestSnapshotFactory.fillCpu(w);
            TestSnapshotFactory.fillThreadDumps(w);
            try (SnapshotWriter.SectionBuffer s = w.beginSection(120)) {
                s.varint(1);
                s.endRecord();
            }
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertEquals(2, r.threadDumps().count());
            assertEquals(5, r.cpuSamples().size());
            assertArrayEquals(new int[]{120}, r.unknownSectionTypes());
        }
    }

    @Test
    void invalidMagicThrowsFormatException() throws IOException {
        Path file = tempDir.resolve("garbage.vlxsnap");
        Files.write(file, new byte[128]);
        SnapshotFormatException e = assertThrows(SnapshotFormatException.class,
                () -> SnapshotReader.open(file));
        assertTrue(e.getMessage().contains("magic"));
    }

    @Test
    void incompatibleMajorVersionIsRejected() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("v2.vlxsnap"));
        // Patch header major version to 2 to simulate an incompatible future format revision.
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ByteBuffer bb = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN);
            bb.putShort((short) 2).flip();
            ch.write(bb, 8);
        }
        SnapshotFormatException e = assertThrows(SnapshotFormatException.class,
                () -> SnapshotReader.open(file));
        assertTrue(e.getMessage().contains("major version"));
    }

    @Test
    void sectionTableOffsetsAndLengthsFitWithinFile() throws IOException {
        Path file = TestSnapshotFactory.writeFullSnapshot(tempDir.resolve("full.vlxsnap"));
        long size = Files.size(file);
        try (SnapshotReader r = SnapshotReader.open(file)) {
            for (SectionEntry e : r.sections()) {
                assertTrue(e.offset() >= VlxFormat.HEADER_SIZE, "Section must not overlap file header");
                assertTrue(e.offset() + e.storedLength() <= size, "Section must not exceed file end");
                assertTrue(e.elementCount() >= 0);
            }
            // All expected sections of a full snapshot must be present.
            assertTrue(r.hasSection(VlxFormat.SECTION_META));
            assertTrue(r.hasSection(VlxFormat.SECTION_STRINGS));
            assertTrue(r.hasSection(VlxFormat.SECTION_METHODS));
            assertTrue(r.hasSection(VlxFormat.SECTION_STACKS));
            assertTrue(r.hasSection(VlxFormat.SECTION_CPU_SAMPLES));
            assertTrue(r.hasSection(VlxFormat.SECTION_HEAP_OBJECTS));
            assertTrue(r.hasSection(VlxFormat.SECTION_HEAP_REFS));
            assertTrue(r.hasSection(VlxFormat.SECTION_HEAP_ROOTS));
            assertEquals(0, r.unknownSectionTypes().length);
        }
    }

    @Test
    void openingSecondSectionConcurrentlyIsRejected() throws IOException {
        Path file = tempDir.resolve("nested.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            SnapshotWriter.SectionBuffer first = w.beginSection(VlxFormat.SECTION_BOOKMARKS);
            assertThrows(IllegalStateException.class,
                    () -> w.beginSection(VlxFormat.SECTION_PROBE_EVENTS));
            first.close();
        }
    }

    @Test
    void mismatchedHeapObjectCountThrowsOnClose() throws IOException {
        Path file = tempDir.resolve("badcount.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(3);
            ow.add(0, 16, 0, 0, 0);
            IOException e = assertThrows(IOException.class, ow::close);
            assertTrue(e.getMessage().contains("wrote"));
        }
    }

    @Test
    void byteCodecBoundaryValues() {
        ByteBuf buf = new ByteBuf(8);
        buf.varint(0);
        buf.varint(127);
        buf.varint(128);
        buf.varint(Long.MAX_VALUE);
        buf.svarint(-1);
        buf.svarint(Long.MIN_VALUE);
        buf.u32(-1);
        buf.u64(Long.MIN_VALUE);
        buf.utf8("\u4e2d\u6587 and ascii");

        ByteReader r = new ByteReader(buf.toByteArray());
        assertEquals(0, r.varint());
        assertEquals(127, r.varint());
        assertEquals(128, r.varint());
        assertEquals(Long.MAX_VALUE, r.varint());
        assertEquals(-1, r.svarint());
        assertEquals(Long.MIN_VALUE, r.svarint());
        assertEquals(-1, r.u32());
        assertEquals(Long.MIN_VALUE, r.u64());
        assertEquals("\u4e2d\u6587 and ascii", r.utf8());
        assertEquals(0, r.remaining());
    }
}
