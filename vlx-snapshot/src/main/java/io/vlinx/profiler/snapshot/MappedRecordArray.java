package io.vlinx.profiler.snapshot;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Memory-maps a contiguous region of fixed-width records in a snapshot file for indexed random access.
 *
 * <p>Memory mapping allows multi-tens-of-GB heap object and reference tables to be queried
 * without loading them into the JVM heap; the OS faults in only touched pages.
 *
 * <p>Because a single {@link FileChannel#map} call is bounded by {@code Integer.MAX_VALUE} bytes
 * (~2 GB), the region is split into record-aligned chunks so no record ever straddles a chunk
 * boundary.
 */
public final class MappedRecordArray implements Closeable {

    /** Target chunk size (1 GB), leaving ample headroom below the 2 GB single-map limit for record alignment. */
    private static final long CHUNK_TARGET = 1L << 30;

    private final int recordSize;
    private final long recordCount;
    private final long recordsPerChunk;
    private MappedByteBuffer[] chunks;

    public MappedRecordArray(FileChannel channel, long fileOffset, long recordCount, int recordSize)
            throws IOException {
        if (recordSize <= 0) {
            throw new IllegalArgumentException("Record size must be positive: " + recordSize);
        }
        this.recordSize = recordSize;
        this.recordCount = recordCount;
        this.recordsPerChunk = Math.max(1, CHUNK_TARGET / recordSize);

        long chunkCount = recordCount == 0 ? 0 : (recordCount + recordsPerChunk - 1) / recordsPerChunk;
        if (chunkCount > Integer.MAX_VALUE) {
            throw new IOException("Section too large: mapped chunk count exceeds int limit");
        }
        this.chunks = new MappedByteBuffer[(int) chunkCount];
        for (int i = 0; i < chunkCount; i++) {
            long first = (long) i * recordsPerChunk;
            long count = Math.min(recordsPerChunk, recordCount - first);
            long offset = fileOffset + first * recordSize;
            long length = count * recordSize;
            MappedByteBuffer buf = channel.map(FileChannel.MapMode.READ_ONLY, offset, length);
            buf.order(ByteOrder.LITTLE_ENDIAN);
            chunks[i] = buf;
        }
    }

    public long recordCount() {
        return recordCount;
    }

    public int recordSize() {
        return recordSize;
    }

    /** Reads a 4-byte little-endian integer at {@code fieldOffset} within {@code record}. */
    public int getInt(long record, int fieldOffset) {
        checkRecord(record);
        int chunk = (int) (record / recordsPerChunk);
        long within = record - (long) chunk * recordsPerChunk;
        return chunks[chunk].getInt((int) (within * recordSize + fieldOffset));
    }

    /** Reads an 8-byte little-endian integer at {@code fieldOffset} within {@code record}. */
    public long getLong(long record, int fieldOffset) {
        checkRecord(record);
        int chunk = (int) (record / recordsPerChunk);
        long within = record - (long) chunk * recordsPerChunk;
        return chunks[chunk].getLong((int) (within * recordSize + fieldOffset));
    }

    private void checkRecord(long record) {
        if (record < 0 || record >= recordCount) {
            throw new IndexOutOfBoundsException(
                    "Record index " + record + " out of bounds for range [0, " + recordCount + ")");
        }
    }

    /**
     * Explicitly unmaps all backing buffers.
     *
     * <p>Relying on GC finalization keeps mapped files locked on Windows, preventing deletion
     * or overwriting when re-recording to the same path; see {@link Unmapper}.
     *
     * <p>{@code chunks} is replaced with an empty array before invoking the cleaner so any
     * accidental read after {@code close()} throws an {@link ArrayIndexOutOfBoundsException}
     * rather than faulting on unmapped virtual memory.
     */
    @Override
    public void close() throws IOException {
        MappedByteBuffer[] old = chunks;
        chunks = new MappedByteBuffer[0];
        for (MappedByteBuffer buf : old) {
            Unmapper.unmap(buf);
        }
    }
}
