package io.vlx.bench;

/**
 * Logarithmically bucketed histogram for recording latency samples.
 *
 * <p>Why not store every sample in an array: a single measurement iteration can execute hundreds
 * of thousands of operations; saving raw samples would write tens of megabytes per run and
 * require sorting to compute percentiles. Logarithmic bucketing splits the range into power-of-two
 * coarse buckets and subdivides each into 32 sub-buckets, bounding relative error within a bucket
 * to 1/32 (~3.1%). That precision is more than enough for percentiles, and histograms from
 * multiple runs can be merged by direct addition, which the driver script relies on to aggregate
 * across forks.
 *
 * <p>Bucket indexing: values below 32 get one exact bucket per integer; larger values take the
 * highest set bit position {@code e} and use the next 5 lower bits as the sub-bucket index.
 */
public final class Histogram {

    /** Number of sub-bucket bits. 5 bits subdivide each power-of-two range into 32 sub-buckets. */
    public static final int SUB_BITS = 5;
    private static final int SUB_COUNT = 1 << SUB_BITS;

    private final long[] counts = new long[(64 - SUB_BITS + 1) * SUB_COUNT];
    private long total;
    private long min = Long.MAX_VALUE;
    private long max = Long.MIN_VALUE;

    public static int bucketOf(long value) {
        if (value < 0) value = 0;
        if (value < SUB_COUNT) {
            return (int) value;
        }
        int exponent = 63 - Long.numberOfLeadingZeros(value);
        int sub = (int) ((value >>> (exponent - SUB_BITS)) & (SUB_COUNT - 1));
        return ((exponent - SUB_BITS + 1) << SUB_BITS) + sub;
    }

    public void record(long value) {
        counts[bucketOf(value)]++;
        total++;
        if (value < min) min = value;
        if (value > max) max = value;
    }

    /** Clears recorded samples. Warmup samples must be discarded so unoptimized pre-JIT runs do not skew percentiles. */
    public void reset() {
        java.util.Arrays.fill(counts, 0L);
        total = 0;
        min = Long.MAX_VALUE;
        max = Long.MIN_VALUE;
    }

    /** Merges another histogram into this one. Multi-threaded workloads record per-thread histograms and merge them at the end. */
    public void add(Histogram other) {
        for (int i = 0; i < counts.length; i++) {
            counts[i] += other.counts[i];
        }
        total += other.total;
        if (other.total > 0) {
            if (other.min < min) min = other.min;
            if (other.max > max) max = other.max;
        }
    }

    public long count() {
        return total;
    }

    public long min() {
        return total == 0 ? 0 : min;
    }

    public long max() {
        return total == 0 ? 0 : max;
    }

    /** Serializes as a JSON object containing only non-zero buckets to keep output compact. */
    public String toJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"sub_bits\":").append(SUB_BITS);
        sb.append(",\"count\":").append(total);
        sb.append(",\"min\":").append(min());
        sb.append(",\"max\":").append(max());
        sb.append(",\"buckets\":{");
        boolean first = true;
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] == 0) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(i).append("\":").append(counts[i]);
        }
        sb.append("}}");
        return sb.toString();
    }
}
