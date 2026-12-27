package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.FrameCodec;
import io.vlinx.profiler.protocol.HeapChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests chunked heap staging in {@link LiveHeapStaging}.
 *
 * <p>Core invariant: <b>a partially received heap dump must never commit</b>. A truncated object
 * graph still computes dominator trees and class histograms with silently wrong numbers, so
 * mid-transfer disconnects, count mismatches, and explicit aborts are each verified alongside the
 * happy path.
 */
class LiveHeapStagingTest {

    @TempDir
    Path dir;

    // ---------------- Chunk builders ----------------

    private static byte[] begin(long objects, long refs, long roots, long primitives,
                                boolean marked, long newSinceMark, long id) {
        return new FrameCodec.Builder()
                .varint(HeapChunk.KIND_BEGIN)
                .varint(objects).varint(refs).varint(roots).varint(primitives)
                .bool(marked).varint(newSinceMark).varint(id)
                .toByteArray();
    }

    /** Generates distinct object records so misalignment can be detected on readback. */
    private static byte[] objects(long first, int count) {
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(HeapChunk.KIND_OBJECTS).varint(first).varint(count);
        for (int i = 0; i < count; i++) {
            long id = first + i;
            b.varint(100 + id)        // classId
                    .varint(16 + id)  // shallowSize
                    .varint(id * 2)   // refStart
                    .varint(2)        // refCount
                    .varint(0);       // flags
        }
        return b.toByteArray();
    }

    private static byte[] refs(long first, int count) {
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(HeapChunk.KIND_REFS).varint(first).varint(count);
        for (int i = 0; i < count; i++) {
            long at = first + i;
            // High 8 bits carry reference kind; low 24 bits carry field-name index.
            b.varint(at + 1).varint((3 << 24) | (int) (at & 0xFFFF));
        }
        return b.toByteArray();
    }

    private static byte[] roots(int first, int count) {
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(HeapChunk.KIND_ROOTS).varint(first).varint(count);
        for (int i = 0; i < count; i++) {
            b.varint(first + i).varint(7).varint(0).varint(0);
        }
        return b.toByteArray();
    }

    private static byte[] end(long id, long objects) {
        return new FrameCodec.Builder()
                .varint(HeapChunk.KIND_END).varint(id).varint(objects).toByteArray();
    }

    private static byte[] abort(long id, String reason) {
        return new FrameCodec.Builder()
                .varint(HeapChunk.KIND_ABORT).varint(id).text(reason).toByteArray();
    }

    // ---------------- Complete transfer ----------------

    @Test
    void commitsOnlyWhenCompleteAndPreservesEveryRecord() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            staging.accept(begin(10, 20, 3, 0, false, 0, 1));
            assertTrue(staging.isReceiving());
            assertNull(staging.committed(), "Must not commit right after BEGIN");

            staging.accept(objects(0, 6));
            assertNull(staging.committed(), "Must not commit a half-received dump");

            staging.accept(objects(6, 4));
            staging.accept(refs(0, 20));
            staging.accept(roots(0, 3));
            staging.accept(end(1, 10));

            LiveHeapStaging.Committed heap = staging.committed();
            assertNotNull(heap, "Complete transfer should commit");
            assertEquals(10, heap.objectCount);
            assertEquals(20, heap.refCount);
            assertEquals(3, heap.rootObjectIds.length);
            assertTrue(Files.exists(heap.objectsFile));
            assertTrue(Files.exists(heap.refsFile));

            // Read back every record to verify binary alignment.
            List<long[]> read = new ArrayList<>();
            LiveHeapStaging.readObjects(heap,
                    (classId, shallow, refStart, refCount, flags) ->
                            read.add(new long[]{classId, shallow, refStart, refCount, flags}));
            assertEquals(10, read.size());
            for (int i = 0; i < 10; i++) {
                assertEquals(100 + i, read.get(i)[0], "classId of object " + i);
                assertEquals(16 + i, read.get(i)[1], "shallowSize of object " + i);
                assertEquals(i * 2L, read.get(i)[2], "refStart of object " + i);
            }

            List<int[]> readRefs = new ArrayList<>();
            LiveHeapStaging.readRefs(heap,
                    (target, kind, nameIdx) -> readRefs.add(new int[]{target, kind, nameIdx}));
            assertEquals(20, readRefs.size());
            assertEquals(1, readRefs.get(0)[0]);
            assertEquals(3, readRefs.get(0)[1], "Reference kind is in the high 8 bits");
            assertEquals(0, readRefs.get(0)[2], "Field name index is in the low 24 bits");
            assertEquals(20, readRefs.get(19)[0]);
        }
    }

    @Test
    void preservesHeapMarkMetadata() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            staging.accept(begin(2, 0, 0, 0, true, 777, 1));
            staging.accept(objects(0, 2));
            staging.accept(end(1, 2));

            LiveHeapStaging.Committed heap = staging.committed();
            assertNotNull(heap);
            assertTrue(heap.marked);
            assertEquals(777, heap.newSinceMark);
        }
    }

    // ---------------- Incomplete / aborted transfers ----------------

    @Test
    void discardsTransferTruncatedBeforeEndChunk() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            staging.accept(begin(10, 0, 0, 0, false, 0, 1));
            staging.accept(objects(0, 6));
            // Connection drops without an END chunk.
            assertNull(staging.committed(),
                    "A truncated object graph must not be committed");
        }
    }

    @Test
    void discardsTransferWhenCountsDoNotMatch() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            staging.accept(begin(10, 0, 0, 0, false, 0, 1));
            staging.accept(objects(0, 6));
            // END arrives, but only 6 of the expected 10 objects were received.
            staging.accept(end(1, 10));
            assertNull(staging.committed(), "Mismatched record count must discard the entire dump");
            assertTrue(staging.isReceiving() == false, "Aborted transfer must clear receiving state");
        }
    }

    @Test
    void abortsImmediatelyOnNonContiguousChunkOffset() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            staging.accept(begin(10, 0, 0, 0, false, 0, 1));
            staging.accept(objects(0, 4));
            // Next batch should start at 4, but starts at 7 (3 objects missing).
            staging.accept(objects(7, 3));
            staging.accept(end(1, 10));
            assertNull(staging.committed());
        }
    }

    @Test
    void explicitAbortClearsReceivingStateImmediately() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            staging.accept(begin(10, 0, 0, 0, false, 0, 1));
            staging.accept(objects(0, 4));
            staging.accept(abort(1, "transfer failed"));
            assertNull(staging.committed());
            assertTrue(!staging.isReceiving(),
                    "Explicit abort should stop waiting for an END chunk");
        }
    }

    @Test
    void deletesPartialStagingFilesOnAbort() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            staging.accept(begin(10, 0, 0, 0, false, 0, 1));
            staging.accept(objects(0, 4));
            staging.accept(abort(1, "transfer failed"));
            try (var files = Files.list(dir)) {
                assertEquals(0, files.filter(f -> f.toString().endsWith(".partial")).count(),
                        "Partial staging files must not remain on disk after abort");
            }
        }
    }

    // ---------------- Subsequent transfers ----------------

    @Test
    void keepsPreviousCommittedHeapAvailableWhileNextTransferIsInFlight() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            staging.accept(begin(4, 0, 0, 0, false, 0, 1));
            staging.accept(objects(0, 4));
            staging.accept(end(1, 4));
            LiveHeapStaging.Committed first = staging.committed();
            assertNotNull(first);

            // Start a second heap capture and send only part of it.
            staging.accept(begin(8, 0, 0, 0, false, 0, 2));
            staging.accept(objects(0, 3));
            assertEquals(first, staging.committed(),
                    "Previous heap dump must stay available until the new dump finishes");

            // Complete the second transfer and verify replacement.
            staging.accept(objects(3, 5));
            staging.accept(end(2, 8));
            LiveHeapStaging.Committed second = staging.committed();
            assertNotNull(second);
            assertEquals(8, second.objectCount);
        }
    }

    @Test
    void ignoresChunksReceivedWithoutBegin() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            // Trailing chunks arriving after an aborted transfer should be ignored safely.
            staging.accept(objects(0, 4));
            staging.accept(end(1, 4));
            assertNull(staging.committed());
        }
    }

    @Test
    void skipsUnrecognizedChunkKindsWithoutAborting() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            staging.accept(begin(2, 0, 0, 0, false, 0, 1));
            // Unknown chunk kinds from a newer agent should be skipped rather than aborting the dump.
            staging.accept(new FrameCodec.Builder().varint(99).varint(1).toByteArray());
            staging.accept(objects(0, 2));
            staging.accept(end(1, 2));
            assertNotNull(staging.committed(), "Unknown chunk kind should not abort the transfer");
        }
    }

    @Test
    void deletesStagingFilesOnClose() throws IOException {
        LiveHeapStaging staging = new LiveHeapStaging(dir, "s1");
        staging.accept(begin(2, 0, 0, 0, false, 0, 1));
        staging.accept(objects(0, 2));
        staging.accept(end(1, 2));
        assertNotNull(staging.committed());
        staging.close();
        try (var files = Files.list(dir)) {
            assertEquals(0, files.count(), "Staging files must be deleted when session closes");
        }
    }

    @Test
    void reportsTransferProgressInPermyriad() throws IOException {
        try (LiveHeapStaging staging = new LiveHeapStaging(dir, "s1")) {
            assertEquals(0, staging.progressPermyriad(), "Progress is 0 when idle");
            staging.accept(begin(10, 10, 0, 0, false, 0, 1));
            staging.accept(objects(0, 5));
            assertEquals(2500, staging.progressPermyriad(), "5 of 20 records received");
            staging.accept(objects(5, 5));
            staging.accept(refs(0, 10));
            assertEquals(10_000, staging.progressPermyriad());
        }
    }
}
