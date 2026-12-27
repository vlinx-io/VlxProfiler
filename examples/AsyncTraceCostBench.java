import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Measures cross-thread context propagation overhead in nanoseconds per task submission.
 *
 * <p>Answers two questions:
 *
 * <ol>
 *   <li><b>Zero overhead when disabled:</b> With {@code asynctrace=off}, the
 *       transformer is not registered at all, bytecode is untouched, and the JIT
 *       sees the exact original code.</li>
 *   <li><b>Per-submission cost when enabled:</b> Determines whether propagation is
 *       affordable for applications with very high submission rates.</li>
 * </ol>
 *
 * <h2>Why not use a real thread pool?</h2>
 *
 * <p>Measuring a real thread pool is noisy: the producer outpaces worker threads by
 * an order of magnitude, backing up hundreds of thousands of queued tasks, so the
 * timing mostly reflects queue growth and GC rather than submission itself.
 * Back-to-back runs can vary by 3x, whereas this benchmark targets differences of
 * a few nanoseconds.
 *
 * <p>Instead, this benchmark uses an <b>inline</b> {@code Executor}: {@code Runnable::run}.
 * It still invokes {@code Executor.execute(Runnable)}—matching the exact signature
 * targeted by instrumentation so rewriting runs normally—while eliminating queuing
 * and context switches to isolate pure submission cost.
 *
 * <h2>Why measure in batches and take the fastest batch?</h2>
 *
 * <p>An earlier version warmed up one loop and timed a second loop inside {@code main}.
 * Because the timed loop ran cold without reusing the warmup loop's OSR compilation,
 * interpreter execution and on-the-fly compilation skewed results by +/-40% in CI
 * (sometimes making "attached but off" appear 2.5x faster than "unattached").
 *
 * <p>Isolating the submission loop in its own method allows full method JIT
 * compilation during warmup, after which {@link #BATCHES} timed batches are run and
 * the minimum duration is reported. The minimum best approximates uninterrupted
 * cost, filtering out OS scheduling, GC, and CPU contention noise.
 *
 * <p>Usage: {@code java AsyncTraceCostBench <submissionsPerBatch>}; prints a single
 * nanosecond-per-submission value to stdout.
 */
public final class AsyncTraceCostBench {

    /** Number of warmup batches so the JIT compiles the submit method and wrapper fully. */
    private static final int WARMUP_BATCHES = 10;

    /** Number of timed batches. */
    private static final int BATCHES = 15;

    private static final AtomicLong SINK = new AtomicLong();

    /**
     * Inline executor.
     *
     * <p>Declared with static type {@code Executor} rather than a concrete lambda
     * type because bytecode records the declared owner type at the call site, which
     * is what instrumentation matches. Changing the declared type would bypass
     * instrumentation and invalidate the measurement.
     */
    private static final Executor DIRECT = Runnable::run;

    private AsyncTraceCostBench() {
    }

    public static void main(String[] args) {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 2_000_000;
        Runnable task = SINK::incrementAndGet;

        for (int i = 0; i < WARMUP_BATCHES; i++) {
            submit(task, rounds);
        }

        long best = Long.MAX_VALUE;
        for (int i = 0; i < BATCHES; i++) {
            long start = System.nanoTime();
            submit(task, rounds);
            best = Math.min(best, System.nanoTime() - start);
        }

        System.out.printf("%.3f%n", best / (double) rounds);
        if (SINK.get() == Long.MIN_VALUE) {
            System.out.println(SINK.get());   // Prevent JIT dead-code elimination of the loop
        }
    }

    /** Timed submission loop, extracted into its own method for clean JIT compilation. */
    private static void submit(Runnable task, int rounds) {
        for (int i = 0; i < rounds; i++) {
            DIRECT.execute(task);
        }
    }
}
