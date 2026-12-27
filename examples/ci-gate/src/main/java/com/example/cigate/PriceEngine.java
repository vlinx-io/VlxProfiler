package com.example.cigate;

/**
 * Target workload for the CI gate example project: a piece of business logic whose
 * elapsed time is monitored by the CI build.
 *
 * <p>It demonstrates one thing: <b>change a single line to slow it down and the build
 * turns red; revert it and the build turns green.</b> That line is {@link #ROUNDS} below:
 * switching it from {@link #FAST_ROUNDS} to {@link #SLOW_ROUNDS} triples the method's
 * elapsed time.
 *
 * <p>Each round performs two steps: computing a checksum (real CPU work) and pausing for
 * {@link #PAUSE_MILLIS} ms. The pause is deliberate: CI hosts often run concurrent builds,
 * causing pure CPU workloads to fluctuate with host load, whereas sleep duration is largely
 * independent of load. Combining both produces real elapsed time that is stable enough to
 * assert against.
 *
 * <p>Expected values are exposed as constants here so verification harnesses can read them
 * via reflection instead of duplicating them and drifting out of sync.
 */
public final class PriceEngine {

    // ---- Expected values read reflectively by verification harnesses ----

    /** Number of prices evaluated per round. */
    public static final int ITEMS = 200_000;

    /** Number of rounds in the baseline (fast) configuration. */
    public static final int FAST_ROUNDS = 3;

    /** Number of rounds in the regressed (slow) configuration; ratio determines expected slowdown. */
    public static final int SLOW_ROUNDS = 9;

    /**
     * Active number of rounds.
     *
     * <p><b>This is the single line to edit to inject a regression:</b> replace the right-hand
     * side with {@link #SLOW_ROUNDS}. Scripts can toggle it cleanly with {@code sed} on the
     * constant name rather than a literal number, so tuning the constants above does not break
     * automation.
     */
    public static final int ROUNDS = FAST_ROUNDS;

    /**
     * Pause duration per round in milliseconds.
     *
     * <p>Fewer, longer pauses are preferred over many short ones: OS thread wake-up latency
     * adds a few milliseconds under load <b>per wake-up</b>. For the same ~0.5 s total pause,
     * splitting into 24 pauses accumulates more than twice the jitter of 9 pauses (measured at
     * up to 26.8% drift between identical builds with 24 pauses).
     */
    public static final int PAUSE_MILLIS = 60;

    /**
     * Number of times {@link #revalue()} is invoked per test run.
     *
     * <p>Kept here rather than in the test class so verification harnesses only need to load
     * this class (without JUnit on the classpath) to read all expected constants.
     */
    public static final int CALLS_PER_TEST = 3;

    private static long sink;

    private PriceEngine() {
    }

    /**
     * Method whose cumulative total time is guarded by the CI gate.
     *
     * @return a value derived from the loop so the JIT cannot eliminate the computation as dead code
     */
    public static long revalue() {
        long total = 0;
        for (int round = 0; round < ROUNDS; round++) {
            total += checksum(round);
            pause();
        }
        sink += total;
        return total;
    }

    /** One round of real CPU work. */
    private static long checksum(int seed) {
        long acc = seed;
        for (int i = 0; i < ITEMS; i++) {
            // Multiply-add mixed with unsigned shift: prevents constant folding while staying fast
            acc += (long) i * 31 + (acc >>> 7);
        }
        return acc;
    }

    private static void pause() {
        try {
            Thread.sleep(PAUSE_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while pausing", e);
        }
    }

    /** Exposes the accumulated sink value so the class is not treated as unused. */
    public static long sink() {
        return sink;
    }
}
