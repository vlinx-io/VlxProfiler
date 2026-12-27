package io.vlinx.profiler.engine;

/**
 * Shared range-partitioning helper for parallelizable engine scan phases: splits a contiguous index
 * range into fixed partitions, runs one thread per partition, and joins before returning.
 *
 * <h2>Why Dedicated Threads Instead of {@code parallelStream} or {@code ForkJoinPool}</h2>
 *
 * <p>Engine scans sweep flat multi-million-element index ranges without recursive divide-and-conquer.
 * Using {@code ForkJoinPool.commonPool()} inside a server process contends with unrelated tasks,
 * and {@code parallelStream} obscures partition boundaries. Spawning short-lived threads per
 * multi-tens-of-milliseconds scan phase adds only a few hundred microseconds of overhead while
 * avoiding background thread-pool lifecycle leaks in a library module.
 *
 * <h2>Default Parallelism</h2>
 *
 * <p>Defaults to {@link Runtime#availableProcessors()} because graph and histogram sweeps are
 * memory-latency bound and benefit from overlapping cache misses across cores. Override via
 * {@code -Dvlx.engine.parallelism=N} (setting {@code 1} runs everything inline on the caller thread
 * without spawning threads).
 */
public final class EngineParallelism {

    /** System property controlling engine parallelism; set to {@code 1} for serial execution. */
    public static final String PROPERTY = "vlx.engine.parallelism";

    /**
     * Minimum elements per partition (65,536) required before spawning an extra worker thread,
     * keeping thread-startup overhead to low single-digit percentages.
     */
    static final long MIN_ELEMENTS_PER_SLOT = 1 << 16;

    /** Hard upper bound on worker slots beyond which memory bandwidth saturates. */
    static final int MAX_LEVEL = 64;

    /** Work unit operating on a half-open contiguous index range. */
    @FunctionalInterface
    public interface RangeTask {
        /**
         * @param slot 0-based partition index (used to index thread-private accumulators)
         * @param from inclusive start index
         * @param to   exclusive end index
         */
        void run(int slot, long from, long to);
    }

    private EngineParallelism() {
    }

    /** Returns the configured parallelism level, clamped to {@code [1, MAX_LEVEL]}. */
    public static int level() {
        String value = System.getProperty(PROPERTY);
        int level;
        if (value == null || value.isBlank()) {
            level = Runtime.getRuntime().availableProcessors();
        } else {
            try {
                level = Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                level = Runtime.getRuntime().availableProcessors();
            }
        }
        return Math.max(1, Math.min(MAX_LEVEL, level));
    }

    /**
     * Computes the actual number of partitions to use for {@code size} elements at {@code level},
     * allowing callers to preallocate matching thread-private accumulators before calling {@link #split}.
     */
    public static int slotsFor(long size, int level) {
        if (level <= 1 || size <= MIN_ELEMENTS_PER_SLOT) {
            return 1;
        }
        long affordable = size / MIN_ELEMENTS_PER_SLOT;
        return (int) Math.max(1, Math.min(level, affordable));
    }

    /**
     * Partitions {@code [from, to)} evenly across {@code slots} workers and blocks until all finish.
     *
     * <p>When {@code slots <= 1}, executes directly on the calling thread. Otherwise spawns
     * {@code slots - 1} worker threads and runs the final partition on the calling thread. If any
     * partition throws, all threads are joined first before rethrowing the primary exception with
     * any sibling exceptions attached as suppressed.
     */
    public static void split(long from, long to, int slots, RangeTask task) {
        long size = to - from;
        if (slots <= 1 || size <= 0) {
            task.run(0, from, to);
            return;
        }
        long span = (size + slots - 1) / slots;
        Thread[] threads = new Thread[slots - 1];
        Throwable[] failures = new Throwable[slots];
        int started = 0;
        for (int slot = 0; slot < slots - 1; slot++) {
            long lo = from + (long) slot * span;
            long hi = Math.min(to, lo + span);
            if (lo >= hi) {
                continue;
            }
            final int index = slot;
            final long begin = lo;
            final long end = hi;
            Thread t = new Thread(() -> {
                try {
                    task.run(index, begin, end);
                } catch (Throwable e) {
                    failures[index] = e;
                }
            }, "vlx-engine-" + slot);
            threads[started++] = t;
            t.start();
        }
        long lastLo = Math.min(to, from + (long) (slots - 1) * span);
        try {
            if (lastLo < to) {
                task.run(slots - 1, lastLo, to);
            }
        } catch (Throwable e) {
            failures[slots - 1] = e;
        }
        for (int i = 0; i < started; i++) {
            join(threads[i]);
        }
        rethrow(failures);
    }

    private static void join(Thread t) {
        boolean interrupted = false;
        while (true) {
            try {
                t.join();
                break;
            } catch (InterruptedException e) {
                // Must wait until worker threads finish writing to shared work arrays before returning;
                // restore the interrupt flag afterwards.
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void rethrow(Throwable[] failures) {
        Throwable first = null;
        for (Throwable f : failures) {
            if (f == null) {
                continue;
            }
            if (first == null) {
                first = f;
            } else {
                first.addSuppressed(f);
            }
        }
        if (first == null) {
            return;
        }
        if (first instanceof RuntimeException re) {
            throw re;
        }
        if (first instanceof Error err) {
            throw err;
        }
        throw new IllegalStateException("Parallel engine phase failed", first);
    }
}
