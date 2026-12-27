package io.vlinx.profiler.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies round-trip reading/writing of the sparse {@link HeapPrimitives} section and backward
 * compatibility with snapshots that predate it.
 *
 * <p>Because lookups rely on binary search over sparse records, three invariants must hold:
 * recorded values round-trip accurately, unrecorded IDs are distinguishable from a recorded value
 * of 0, and out-of-order writes fail immediately rather than silently corrupting binary search.
 */
class HeapPrimitivesTest {

    @TempDir
    Path tempDir;

    /** Writes a snapshot containing only heap primitive records; {@code ids} must be ascending. */
    private Path write(int[] ids, int[] values, long[] hashes, Map<Long, String> samples)
            throws IOException {
        Path file = tempDir.resolve("primitives.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("heap.primitives", "true");
            try (SnapshotWriter.HeapPrimitiveWriter pw = w.beginHeapPrimitives(ids.length)) {
                for (int i = 0; i < ids.length; i++) {
                    pw.add(ids[i], values[i], hashes[i]);
                }
            }
            w.putHeapStringSamples(samples);
        }
        return file;
    }

    @Test
    void recordedValuesAndHashesRoundTrip() throws IOException {
        int[] ids = {0, 3, 7, 1000, 1_000_000};
        int[] values = {0, 42, 1000, 7, Integer.MAX_VALUE};
        long[] hashes = {0, 0, 0x1122334455667788L, 0, -1L};
        Path file = write(ids, values, hashes, Map.of());

        try (SnapshotReader r = SnapshotReader.open(file);
             HeapPrimitives p = r.heapPrimitives()) {
            assertEquals(ids.length, p.recordCount());
            for (int i = 0; i < ids.length; i++) {
                assertEquals(values[i], p.valueOf(ids[i]), "Value of object " + ids[i]);
                assertEquals(hashes[i], p.hashOf(ids[i]), "Hash of object " + ids[i]);
            }
        }
    }

    @Test
    void unrecordedObjectsReturnNotRecordedInsteadOfZero() throws IOException {
        // Object 0 has an explicit value of 0, whereas object 1 was not recorded; both states must stay distinct.
        Path file = write(new int[]{0, 2}, new int[]{0, 5}, new long[]{0, 0}, Map.of());
        try (SnapshotReader r = SnapshotReader.open(file);
             HeapPrimitives p = r.heapPrimitives()) {
            assertEquals(0, p.valueOf(0));
            assertEquals(HeapPrimitives.NOT_RECORDED, p.valueOf(1));
            assertEquals(5, p.valueOf(2));
            assertEquals(HeapPrimitives.NOT_RECORDED, p.valueOf(999));
            assertEquals(HeapPrimitives.NOT_RECORDED, p.valueOf(-1));
        }
    }

    @Test
    void outOfOrderObjectIdThrowsImmediately() throws IOException {
        Path file = tempDir.resolve("bad.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            try (SnapshotWriter.HeapPrimitiveWriter pw = w.beginHeapPrimitives(2)) {
                pw.add(10, 1, 0);
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> pw.add(5, 1, 0));
                assertTrue(e.getMessage().contains("ascending"), e.getMessage());
                pw.add(11, 1, 0);
            }
        }
    }

    @Test
    void stringSamplesLookupByHash() throws IOException {
        Map<Long, String> samples = new LinkedHashMap<>();
        samples.put(0x1122334455667788L, "vlx-duplicate-payload-0");
        samples.put(-99L, "\u4e2d\u6587 and ascii");
        Path file = write(new int[]{1}, new int[]{23}, new long[]{0x1122334455667788L}, samples);

        try (SnapshotReader r = SnapshotReader.open(file);
             HeapPrimitives p = r.heapPrimitives()) {
            assertEquals(2, p.sampleCount());
            assertEquals("vlx-duplicate-payload-0", p.sampleOf(0x1122334455667788L));
            assertEquals("\u4e2d\u6587 and ascii", p.sampleOf(-99L));
            assertNull(p.sampleOf(12345L), "Unsampled hash should return null");
        }
    }

    @Test
    void missingSectionReturnsEmptyInsteadOfNull() throws IOException {
        Path file = tempDir.resolve("nothing.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("heap.primitives", "false");
        }
        try (SnapshotReader r = SnapshotReader.open(file);
             HeapPrimitives p = r.heapPrimitives()) {
            assertNotNull(p);
            assertTrue(p.isEmpty());
            assertEquals(0, p.recordCount());
            assertEquals(HeapPrimitives.NOT_RECORDED, p.valueOf(0));
        }
    }

    @Test
    void legacyAgentSnapshotsOpenCleanlyWithoutPrimitivesSection() throws IOException {
        // Real fixtures recorded before SECTION_HEAP_PRIMITIVES existed must continue to open seamlessly.
        for (String resource : new String[]{"/agent-snapshots/agent-0.1.0-uncompressed.vlxsnap",
                "/agent-snapshots/agent-0.1.0-deflate.vlxsnap"}) {
            Path target = tempDir.resolve(resource.substring(resource.lastIndexOf('/') + 1));
            try (InputStream in = HeapPrimitivesTest.class.getResourceAsStream(resource)) {
                assertNotNull(in, "Missing snapshot fixture " + resource);
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            try (SnapshotReader r = SnapshotReader.open(target);
                 HeapPrimitives p = r.heapPrimitives()) {
                assertTrue(p.isEmpty(), resource + " should not contain heap primitives");
                assertEquals(HeapPrimitives.NOT_RECORDED, p.valueOf(0));
                assertEquals(0, r.unknownSectionTypes().length, "Legacy snapshot should have no unknown sections");
                assertEquals("", r.meta().get("heap.primitives"), "heap.primitives meta key did not exist yet");
            }
        }
    }

    @Test
    void heapPrimitivesSectionRejectsBufferedWriter() {
        Path file = tempDir.resolve("x.vlxsnap");
        assertThrows(IllegalArgumentException.class, () -> {
            try (SnapshotWriter w = new SnapshotWriter(file)) {
                w.beginSection(io.vlinx.profiler.protocol.VlxFormat.SECTION_HEAP_PRIMITIVES);
            }
        });
    }
}
