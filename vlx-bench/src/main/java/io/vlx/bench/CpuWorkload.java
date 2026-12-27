package io.vlx.bench;

/**
 * CPU-bound workload: an integer-mixing loop that performs no allocations and no memory accesses.
 *
 * <p>This loop shape is deliberate. The body executes entirely in registers with no safepoints
 * inside the loop, which is the exact class of code that a JVMTI sampler (relying on
 * {@code GetAllStackTraces}, which forces threads to a safepoint) misses, while a signal-based
 * sampler captures. Agent overhead here measures pure signal-interruption and stack-unwinding
 * cost without confounding noise.
 */
public final class CpuWorkload implements Workload {

    private long state = 0x2545F4914F6CDD1DL;

    @Override
    public String name() {
        return "cpu";
    }

    @Override
    public void setup(Options options) {
        // Nothing to prepare.
    }

    @Override
    public long run(long ops) {
        long h = state;
        for (long i = 0; i < ops; i++) {
            h ^= h << 13;
            h ^= h >>> 7;
            h ^= h << 17;
            h = h * 0x9E3779B97F4A7C15L + 0x0123456789ABCDEFL;
            h = Long.rotateLeft(h, 23) ^ (h >>> 29);
        }
        state = h;
        return h;
    }

    @Override
    public void teardown() {
        // Nothing to clean up.
    }

    @Override
    public Histogram opLatency() {
        return null;
    }

    @Override
    public long bytesPerOp() {
        return 0;
    }

    @Override
    public String description() {
        return "Single-threaded integer-mixing loop (xorshift64 plus multiplicative mixing), no allocations, no memory access, no safepoints";
    }
}
