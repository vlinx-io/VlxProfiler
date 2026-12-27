/**
 * Microbenchmark for instrumentation mode overhead: measures nanoseconds added per method
 * invocation and how much overhead method filtering eliminates.
 *
 * <p>The workload is intentionally split into two halves. {@code Business} models application
 * logic: few methods with moderate work per call. {@code Plumbing} models tiny low-level
 * helpers invoked millions of times (getters, collection wrappers, logger guards).
 *
 * <p>Narrowing the instrumentation filter to {@code Business} eliminates millions of hook
 * invocations on {@code Plumbing}. This benchmark isolates and measures that difference.
 *
 * <p>Usage: {@code java InstrumentCostBench <rounds>}, printing nanoseconds per round to stdout.
 */
public final class InstrumentCostBench {

    /** Warmup iterations so JIT compiles the instrumentation hooks before timing begins. */
    private static final int WARMUP = 200_000;

    /** Number of plumbing helper calls per business invocation. */
    private static final int PLUMBING_PER_ROUND = 8;

    private static long sink;

    private InstrumentCostBench() {
    }

    public static void main(String[] args) {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 2_000_000;
        Business business = new Business();
        for (int i = 0; i < WARMUP; i++) {
            sink += business.handle(i);
        }
        long start = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            sink += business.handle(i);
        }
        long elapsed = System.nanoTime() - start;
        // Print nanoseconds per round with three decimals to preserve single-digit nanosecond deltas.
        System.out.printf("%.3f%n", elapsed / (double) rounds);
        // Prevent JIT from eliminating the loop as dead code.
        if (sink == Long.MIN_VALUE) {
            System.out.println(sink);
        }
    }

    /** Business half: few methods performing moderate work per invocation. */
    public static final class Business {
        private final Plumbing plumbing = new Plumbing();

        public long handle(int seed) {
            long acc = seed;
            for (int i = 0; i < PLUMBING_PER_ROUND; i++) {
                acc += plumbing.wrap(acc, i);
            }
            return acc;
        }
    }

    /**
     * Low-level helper half: trivial work called millions of times.
     *
     * <p>Real applications are full of such methods (getters, {@code Collection.size()},
     * {@code isDebugEnabled()}). Each takes only 1-2 ns, whereas an instrumentation hook
     * costs tens of nanoseconds, turning profiling overhead into the dominant runtime cost.
     */
    public static final class Plumbing {
        public long wrap(long acc, int i) {
            return (acc ^ i) + 1;
        }
    }
}
