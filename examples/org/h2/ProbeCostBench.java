package org.h2;

/**
 * Measures the per-event latency of a probe in nanoseconds.
 *
 * <p>Why measure in isolation: against a real JDBC target, executing a single SQL
 * statement takes tens of microseconds, so a few microseconds of probe overhead fall
 * within machine noise and produce inconclusive positive/negative deltas across runs.
 * To isolate the probe's own overhead, the intercepted method must be cheap enough that
 * probe cost dominates.
 *
 * <p>This class resides in a package matching the JDBC probe prefix, so {@code execute}
 * gets instrumented. The method body is a fixed spin loop with constant cost, making
 * the difference between baseline and instrumented runs equal to the probe overhead.
 *
 * <p>Usage:
 * <pre>
 *   Baseline:   java -cp classes org.h2.ProbeCostBench
 *   With probe: java -agentpath:libvlxagent...=probestack=N -javaagent:vlx-agent.jar=probes=jdbc \
 *                    -cp classes org.h2.ProbeCostBench
 * </pre>
 */
public class ProbeCostBench {

    private static final String SQL = "select name, city from users where id = 4271 and status = 'ACTIVE'";

    private static long sink;

    /** Method intercepted by the JDBC probe, with a constant-cost body. */
    public boolean execute(String sql) {
        long acc = 0;
        for (int i = 0; i < 40; i++) {
            acc += i * 31L;
        }
        sink += acc;
        return true;
    }

    /**
     * Two argument modes corresponding to the two cache tiers.
     *
     * <p>{@code constant} always passes the same String instance, hitting the first tier
     * without scanning the string - modeling SQL literals hardcoded in source code.
     * {@code concat} allocates a new String on every call, requiring normalization and
     * content-based lookup - modeling dynamically concatenated SQL, the primary case
     * normalization is designed to handle.
     *
     * <p>The baseline run in {@code concat} mode performs the same string concatenation,
     * so concatenation cost cancels out and the delta reflects only probe overhead.
     */
    public static void main(String[] args) {
        int iterations = args.length > 0 ? Integer.parseInt(args[0]) : 2_000_000;
        String mode = args.length > 1 ? args[1] : "constant";
        ProbeCostBench target = new ProbeCostBench();
        boolean concat = "concat".equals(mode);

        // Warm up until JIT compilation settles; un-warmed runs measure interpreted execution rather than production behavior.
        for (int i = 0; i < 200_000; i++) {
            target.execute(concat ? SQL + " -- " + i : SQL);
        }

        long best = Long.MAX_VALUE;
        for (int round = 0; round < 12; round++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < iterations; i++) {
                target.execute(concat ? SQL + " -- " + i : SQL);
            }
            long elapsed = System.nanoTime() - t0;
            if (elapsed < best) {
                best = elapsed;
            }
        }
        // Take the fastest of 12 rounds rather than the mean: we are measuring the
        // minimum time this code requires, and slower rounds only add system noise.
        System.out.printf("%s: %.1f ns/call (%d iterations x 12 rounds, best; sink=%d)%n",
                mode, best / (double) iterations, iterations, sink);
    }
}
