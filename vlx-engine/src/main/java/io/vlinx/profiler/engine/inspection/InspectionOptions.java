package io.vlinx.profiler.engine.inspection;

/**
 * Configurable thresholds for heap inspections.
 *
 * <p>What qualifies as wasteful varies by workload: a 10 MB {@code byte[]} is normal working data
 * in an image-processing pipeline, whereas a 1 MB array in a typical transactional service warrants
 * inspection. Defaults target general-purpose Java services.
 *
 * @param largeArrayBytes    minimum shallow size in bytes for an array to be flagged as large
 * @param sparseFillRatio    maximum non-null fill ratio below which a reference array is considered sparse
 * @param sparseMinCapacity  minimum slot capacity for sparse array detection; tiny arrays (e.g. capacity 4
 *                           with 1 element) waste only a few bytes and would drown out real findings
 * @param minSavingsBytes    minimum estimated savings in bytes required to report a finding
 * @param maxFindings        maximum number of findings retained per inspection
 */
public record InspectionOptions(long largeArrayBytes, double sparseFillRatio,
                                int sparseMinCapacity, long minSavingsBytes, int maxFindings) {

    public static final long DEFAULT_LARGE_ARRAY_BYTES = 1024 * 1024;
    public static final double DEFAULT_SPARSE_FILL_RATIO = 0.20;
    public static final int DEFAULT_SPARSE_MIN_CAPACITY = 32;
    public static final long DEFAULT_MIN_SAVINGS_BYTES = 4096;
    public static final int DEFAULT_MAX_FINDINGS = 50;

    public static InspectionOptions defaults() {
        return new InspectionOptions(DEFAULT_LARGE_ARRAY_BYTES, DEFAULT_SPARSE_FILL_RATIO,
                DEFAULT_SPARSE_MIN_CAPACITY, DEFAULT_MIN_SAVINGS_BYTES, DEFAULT_MAX_FINDINGS);
    }

    public InspectionOptions withLargeArrayBytes(long bytes) {
        return new InspectionOptions(Math.max(1, bytes), sparseFillRatio, sparseMinCapacity,
                minSavingsBytes, maxFindings);
    }

    public InspectionOptions withSparseFillRatio(double ratio) {
        return new InspectionOptions(largeArrayBytes, Math.min(1.0, Math.max(0.0, ratio)),
                sparseMinCapacity, minSavingsBytes, maxFindings);
    }

    public InspectionOptions withMinSavingsBytes(long bytes) {
        return new InspectionOptions(largeArrayBytes, sparseFillRatio, sparseMinCapacity,
                Math.max(0, bytes), maxFindings);
    }
}
