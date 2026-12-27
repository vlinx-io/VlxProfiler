package io.vlx.bench;

/**
 * A benchmark workload.
 *
 * <p>Each of the first five implementations stresses a single orthogonal dimension: CPU,
 * allocation, I/O, lock contention, or thread count. Unlike mixed demo apps, keeping dimensions
 * isolated makes it clear which collector causes any observed overhead. The sixth implementation,
 * {@code jdbc}, stresses middleware calls and is the only workload that triggers probes (probes
 * never fire on the other five).
 */
public interface Workload {

    /** Workload identifier, matching the CLI option value. */
    String name();

    /** One-time initialization (such as creating thread pools or temp files), excluded from timed runs. */
    void setup(Options options) throws Exception;

    /**
     * Executes the requested number of operations and returns a checksum consumed by the harness
     * to prevent dead-code elimination by the JIT compiler.
     */
    long run(long ops) throws Exception;

    /** Releases resources such as temp files and worker threads. */
    void teardown() throws Exception;

    /**
     * Per-operation latency histogram. Non-null only when a single operation is a meaningful
     * discrete event (such as an I/O read/write pair, a lock acquisition, or a SQL query). CPU and
     * allocation operations take only a few nanoseconds, where timing calls would cost more than
     * the operation itself, so they return {@code null}.
     */
    Histogram opLatency();

    /** Called after warmup and before timed measurement to discard warmup latency samples. */
    default void resetLatency() {
        Histogram h = opLatency();
        if (h != null) h.reset();
    }

    /** Approximate bytes processed or allocated per operation. Used for allocation/I/O throughput; returns 0 when not applicable. */
    long bytesPerOp();

    /** One-line summary of what this workload stresses, written to result JSON and cited in reports. */
    String description();
}
