package io.vlinx.profiler.snapshot;

import java.io.Closeable;
import java.io.IOException;
import java.util.Map;

/**
 * Primitive summary values for heap objects: array length, {@code String} content hash and length,
 * and collection size.
 *
 * <h2>Why a Separate Section</h2>
 *
 * <p>Extending the 24-byte {@code HEAP_OBJECTS} record would break binary compatibility with
 * existing snapshots, whereas an optional section is purely additive and safely skipped by older
 * readers.
 *
 * <h2>Sparse Sorted Layout</h2>
 *
 * <p>Only objects with recorded primitive summary data appear in this section. A dense parallel
 * array over 100 million objects would cost 1.6 GB even when only a tenth of objects carry values.
 * Records are sorted in ascending unsigned {@code objectId} order so {@link #valueOf(int)}
 * resolves in logarithmic time via binary search.
 *
 * <h2>Distinguishing Unrecorded from Zero</h2>
 *
 * <p>An actual array length or collection size of 0 differs from an unrecorded object. Lookups
 * for absent IDs return {@link #NOT_RECORDED} ({@code -1}) rather than {@code 0} so heap
 * inspections (such as empty-collection checks) do not misclassify unrecorded objects as empty.
 */
public final class HeapPrimitives implements Closeable {

    /** Sentinel indicating no primitive summary was recorded for an object (distinct from 0). */
    public static final int NOT_RECORDED = -1;

    // Field offsets within a 16-byte record
    private static final int REC_OBJECT_ID = 0;
    private static final int REC_VALUE = 4;
    private static final int REC_HASH = 8;

    private final MappedRecordArray records;
    /** Content hash to sampled string content (stored only for a subset of strings). */
    private final Map<Long, String> samples;

    public HeapPrimitives(MappedRecordArray records, Map<Long, String> samples) {
        this.records = records;
        this.samples = samples;
    }

    /** Returns an empty instance when the snapshot omits this section, avoiding null checks at callers. */
    public static HeapPrimitives empty() {
        return new HeapPrimitives(null, Map.of());
    }

    /** Returns true if no primitive records were captured. */
    public boolean isEmpty() {
        return records == null || records.recordCount() == 0;
    }

    /** Number of recorded object entries. */
    public long recordCount() {
        return records == null ? 0 : records.recordCount();
    }

    /**
     * Returns the recorded value for {@code objectId}: array length, {@code String} character count,
     * or collection size.
     *
     * @return recorded value, or {@link #NOT_RECORDED} if absent
     */
    public int valueOf(int objectId) {
        long index = indexOf(objectId);
        return index < 0 ? NOT_RECORDED : records.getInt(index, REC_VALUE);
    }

    /** Returns the content hash of a {@code String} object, or 0 if not a {@code String} or unrecorded. */
    public long hashOf(int objectId) {
        long index = indexOf(objectId);
        return index < 0 ? 0 : records.getLong(index, REC_HASH);
    }

    /** Returns sampled string text for {@code hash}, or {@code null} if no text sample was kept. */
    public String sampleOf(long hash) {
        return samples.get(hash);
    }

    /** Number of sampled string text entries. */
    public int sampleCount() {
        return samples.size();
    }

    /** Binary search by unsigned {@code objectId}; returns -1 if absent. */
    private long indexOf(int objectId) {
        if (records == null) {
            return -1;
        }
        long low = 0;
        long high = records.recordCount() - 1;
        while (low <= high) {
            long mid = (low + high) >>> 1;
            int probe = records.getInt(mid, REC_OBJECT_ID);
            if (probe == objectId) {
                return mid;
            }
            // Compare objectId as unsigned u32
            if (Integer.compareUnsigned(probe, objectId) < 0) {
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return -1;
    }

    @Override
    public void close() throws IOException {
        if (records != null) {
            records.close();
        }
    }
}
