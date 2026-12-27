/**
 * Target workload for instrumentation profiling mode.
 *
 * <p>Demonstrates what sampling cannot provide: exact invocation counts. Every expected call
 * count is defined as a public constant so verification checks can read them via reflection
 * instead of duplicating numbers and drifting out of sync.
 *
 * <p>The three-level call chain is deliberate: the outer method is slow (hundreds of
 * microseconds), the middle method is moderate, and the leaf method is far too fast for
 * periodic sampling (tens of nanoseconds). Sampling cannot produce meaningful counts for the
 * leaf method, whereas instrumentation records its exact invocation count.
 *
 * <p>Also includes an over-instrumented method {@link Trivial}: it performs almost no work
 * yet runs millions of times. Auto-tuning should flag it immediately because instrumentation
 * overhead exceeds the method's own execution time.
 *
 * <p>Usage: {@code java InstrumentDemo}
 */
public final class InstrumentDemo {

    // ---- Expected values read reflectively by verification checks ----

    /** Total calls to the outer method. */
    public static final int OUTER_CALLS = 200;
    /** Calls to the middle method per outer call. */
    public static final int MIDDLE_PER_OUTER = 3;
    /** Calls to the leaf method per middle call. */
    public static final int LEAF_PER_MIDDLE = 5;
    /** Calls to the trivial method used to test auto-tuning recommendations. */
    public static final int TRIVIAL_CALLS = 2_000_000;

    /** Total calls to the middle method. */
    public static final int MIDDLE_CALLS = OUTER_CALLS * MIDDLE_PER_OUTER;
    /** Total calls to the leaf method. */
    public static final int LEAF_CALLS = MIDDLE_CALLS * LEAF_PER_MIDDLE;

    /** Minimum sleep duration per outer call, providing a lower bound for elapsed-time checks. */
    public static final int OUTER_SLEEP_MICROS = 300;

    private static long sink;

    private InstrumentDemo() {
    }

    public static void main(String[] args) throws Exception {
        Worker worker = new Worker();
        for (int i = 0; i < OUTER_CALLS; i++) {
            worker.outer(i);
        }
        Trivial trivial = new Trivial();
        for (int i = 0; i < TRIVIAL_CALLS; i++) {
            sink += trivial.value();
        }
        System.out.println("outer=" + OUTER_CALLS + ", middle=" + MIDDLE_CALLS
                + ", leaf=" + LEAF_CALLS + ", trivial=" + TRIVIAL_CALLS);
        System.out.println("sink=" + sink);
    }

    /** Three-level call chain split into separate methods to create a three-level Call Tree. */
    public static final class Worker {

        /** Outer method: slow (hundreds of microseconds), easily visible to sampling. */
        public void outer(int round) throws InterruptedException {
            for (int i = 0; i < MIDDLE_PER_OUTER; i++) {
                middle(round + i);
            }
            // Sleep to enforce a deterministic lower bound on wall time so exit hooks are verified.
            Thread.sleep(0, OUTER_SLEEP_MICROS * 1000);
        }

        /** Middle method: moderate duration (a few microseconds per call). */
        public long middle(int seed) {
            long acc = 0;
            for (int i = 0; i < LEAF_PER_MIDDLE; i++) {
                acc += leaf(seed + i);
            }
            return acc;
        }

        /**
         * Leaf method: too fast for periodic CPU sampling.
         *
         * <p>Each call takes tens of nanoseconds while default CPU sampling runs every 10 ms.
         * Across 3,000 invocations the total duration is only tens of microseconds, so sampling
         * has near-zero probability of capturing it.
         */
        public long leaf(int seed) {
            return (seed * 31L + 7L) ^ (seed >>> 3);
        }
    }

    /**
     * Trivial getter invoked two million times.
     *
     * <p>Designed for auto-tuning verification: each call takes 1-2 ns while instrumentation
     * adds tens of nanoseconds, turning the measurement itself into a hot spot. Auto-tuning
     * should identify it and recommend adding it to the exclusion list.
     */
    public static final class Trivial {
        private final int value = 3;

        public int value() {
            return value;
        }
    }
}
