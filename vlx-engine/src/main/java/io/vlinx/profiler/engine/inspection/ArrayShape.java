package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;

/**
 * Infers reference-array element capacity from shallow object size by calibrating JVM reference
 * layout (compressed oops vs. wide 64-bit references).
 *
 * <h2>Why Calibration Is Needed</h2>
 *
 * <p>Legacy heap snapshots record an array's shallow byte size and outgoing non-null element edges,
 * without an explicit array length column. Sparse-array inspection needs total capacity versus
 * populated element count, where {@code capacity = (shallowSize - headerBytes) / elementWidth}.
 *
 * <h2>Header and Reference Width Depend on Compressed Oops</h2>
 *
 * <p>With compressed oops enabled (HotSpot default below 32 GB heap), reference arrays use a
 * 16-byte header and 4-byte references; with compressed oops disabled, they use a 24-byte header
 * (8-byte mark + 8-byte klass + 4-byte length + 4-byte alignment padding) and 8-byte references.
 *
 * <h2>Calibration Rule</h2>
 *
 * <p>Both layouts are scored across sampled non-empty reference arrays using two signals:
 *
 * <ul>
 *   <li><b>Impossible fit</b>: non-null element count exceeds implied capacity, disqualifying that
 *       layout immediately;
 *   <li><b>Exact full match</b>: non-null element count equals implied capacity (fully populated
 *       {@code new Object[n]} arrays are ubiquitous in real heaps).
 * </ul>
 */
public final class ArrayShape {

    /** Maximum objects scanned during layout calibration. */
    private static final int SAMPLE_LIMIT = 100_000;

    /** Compressed oops enabled: 8-byte mark + 4-byte compressed klass + 4-byte length. */
    private static final int COMPRESSED_HEADER = 16;
    private static final int COMPRESSED_WIDTH = 4;

    /** Compressed oops disabled: 8-byte mark + 8-byte klass + 4-byte length + 4-byte alignment. */
    private static final int WIDE_HEADER = 24;
    private static final int WIDE_WIDTH = 8;

    private final int header;
    private final int width;
    private final boolean calibrated;

    private ArrayShape(int header, int width, boolean calibrated) {
        this.header = header;
        this.width = width;
        this.calibrated = calibrated;
    }

    /** Default compressed-oops layout, used as fallback when no reference arrays exist. */
    public static ArrayShape compressed() {
        return new ArrayShape(COMPRESSED_HEADER, COMPRESSED_WIDTH, false);
    }

    public static ArrayShape wide() {
        return new ArrayShape(WIDE_HEADER, WIDE_WIDTH, false);
    }

    /** Calibrates the reference-array layout used in {@code context}. */
    public static ArrayShape calibrate(InspectionContext context) {
        HeapGraph graph = context.graph();
        ClassTable classes = context.classes();
        int objectCount = context.objectCount();

        long compressedExact = 0;
        long compressedImpossible = 0;
        long wideExact = 0;
        long wideImpossible = 0;
        int sampled = 0;

        for (int oid = 0; oid < objectCount && sampled < SAMPLE_LIMIT; oid++) {
            int cid = graph.classIdOf(oid);
            if (cid < 0 || cid >= classes.size() || !isReferenceArray(classes, cid)) {
                continue;
            }
            long shallow = graph.shallowSizeOf(oid);
            int filled = context.arrayElementCount(oid);
            if (filled == 0) {
                continue;   // Empty arrays fit either layout and carry no signal
            }
            sampled++;
            long compressedCapacity = capacity(shallow, COMPRESSED_HEADER, COMPRESSED_WIDTH);
            long wideCapacity = capacity(shallow, WIDE_HEADER, WIDE_WIDTH);
            if (filled > compressedCapacity) {
                compressedImpossible++;
            } else if (filled == compressedCapacity) {
                compressedExact++;
            }
            if (filled > wideCapacity) {
                wideImpossible++;
            } else if (filled == wideCapacity) {
                wideExact++;
            }
        }

        if (sampled == 0) {
            return compressed();
        }
        // Disqualification by impossible element count takes precedence
        if (compressedImpossible == 0 && wideImpossible > 0) {
            return new ArrayShape(COMPRESSED_HEADER, COMPRESSED_WIDTH, true);
        }
        if (wideImpossible == 0 && compressedImpossible > 0) {
            return new ArrayShape(WIDE_HEADER, WIDE_WIDTH, true);
        }
        // When both layouts are feasible, pick the one with more exact full-array matches
        if (wideExact > compressedExact) {
            return new ArrayShape(WIDE_HEADER, WIDE_WIDTH, true);
        }
        return new ArrayShape(COMPRESSED_HEADER, COMPRESSED_WIDTH, compressedExact > 0);
    }

    /** Returns true if {@code classId} represents an object/reference array (non-primitive array). */
    public static boolean isReferenceArray(ClassTable classes, int classId) {
        int flags = classes.flags(classId);
        return (flags & ClassTable.FLAG_ARRAY) != 0
                && (flags & ClassTable.FLAG_PRIMITIVE_ARRAY) == 0;
    }

    /** Array header size in bytes. */
    public int header() {
        return header;
    }

    /** Bytes per reference element slot. */
    public int elementWidth() {
        return width;
    }

    /** True if layout was empirically confirmed from array data rather than defaulted. */
    public boolean calibrated() {
        return calibrated;
    }

    /** True if this layout uses 4-byte compressed oops. */
    public boolean compressedOops() {
        return width == COMPRESSED_WIDTH;
    }

    /** Computes maximum reference element capacity for an array of {@code shallowSize} bytes. */
    public long capacityOf(long shallowSize) {
        return capacity(shallowSize, header, width);
    }

    private static long capacity(long shallowSize, int header, int width) {
        long body = shallowSize - header;
        return body <= 0 ? 0 : body / width;
    }

    @Override
    public String toString() {
        return "array header " + header + " B, element width " + width + " B"
                + (calibrated ? " (calibrated from snapshot)" : " (default, uncalibrated)");
    }
}
