package io.vlx.bench;

/**
 * Allocation-intensive workload: continuously allocates small byte arrays, most of which die
 * immediately, generating sustained young-generation GC pressure.
 *
 * <p>Allocated arrays rotate through a fixed-size slot ring buffer so the live object set remains
 * constant and each GC cycle copies a steady volume of survivors, avoiding the progressive slowdown
 * of an ever-growing list. On the agent side this exercises JVMTI {@code SampledObjectAlloc},
 * which fires every 512 KB of allocations by default and unwinds the allocating thread's stack.
 */
public final class AllocWorkload implements Workload {

    /** Rotate across eight sizes so the JIT compiler cannot constant-fold the allocation size. */
    private static final int[] SIZES = {16, 24, 40, 64, 96, 160, 256, 512};

    private static final int SLOTS = 1024;

    private byte[][] slots;
    private long checksum;

    @Override
    public String name() {
        return "alloc";
    }

    @Override
    public void setup(Options options) {
        slots = new byte[SLOTS][];
    }

    @Override
    public long run(long ops) {
        long sum = checksum;
        byte[][] local = slots;
        for (long i = 0; i < ops; i++) {
            int size = SIZES[(int) (i & 7)];
            byte[] b = new byte[size];
            b[0] = (byte) i;
            b[size - 1] = (byte) size;
            local[(int) (i & (SLOTS - 1))] = b;
            sum += b[0] + b[size - 1];
        }
        checksum = sum;
        return sum;
    }

    @Override
    public void teardown() {
        slots = null;
    }

    @Override
    public Histogram opLatency() {
        return null;
    }

    @Override
    public long bytesPerOp() {
        // Average of the eight payload sizes plus the 16-byte array header (8-byte mark word + 4-byte klass + 4-byte length).
        long sum = 0;
        for (int s : SIZES) sum += s + 16;
        return sum / SIZES.length;
    }

    @Override
    public String description() {
        return "Single-threaded loop allocating 16-512 byte[] arrays into a 1024-slot ring buffer with constant live object count";
    }
}
