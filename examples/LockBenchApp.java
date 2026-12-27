import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Benchmark for measuring lock-monitoring overhead: multiple threads contend on a single
 * monitor for a fixed duration and report total critical-section entries.
 *
 * <p>In a mixed workload like {@code DemoApp}, CPU sampling, allocation sampling, and monitor
 * profiling overheads are blended together. This benchmark isolates lock contention so the
 * throughput delta with monitor profiling toggled on/off measures lock-monitoring cost directly.
 *
 * <p>The critical section performs a small computation rather than staying empty so JIT cannot
 * eliminate the synchronized block and so threads genuinely block on entry—JVMTI monitor
 * contention events fire only on the contended parking path, not when adaptive spinning succeeds.
 *
 * <p>The critical-section spin count is configurable because it determines which path is
 * benchmarked. With a very short critical section (tens of nanoseconds), acquisition succeeds
 * during spinning and almost never parks (e.g., 7M+ entries/sec across 8 threads with only ~2,000
 * contention events), which measures uncontended overhead. Larger spin counts (~2000) make real
 * parking contention the steady state and measure monitor-event callback overhead.
 *
 * <p>Usage: {@code java LockBenchApp [threads] [seconds] [criticalSpinRounds]}, defaulting to
 * 8 threads, 5 seconds, and 8 spin rounds.
 */
public class LockBenchApp {

    private static final Object LOCK = new Object();
    private static final AtomicLong OPS = new AtomicLong();
    private static long shared;

    public static void main(String[] args) throws Exception {
        int threads = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        int spin = args.length > 2 ? Integer.parseInt(args[2]) : 8;

        CountDownLatch start = new CountDownLatch(1);
        long until = 0;
        Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            workers[i] = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                long deadline = System.nanoTime() + seconds * 1_000_000_000L;
                long count = 0;
                while (System.nanoTime() < deadline) {
                    for (int k = 0; k < 100; k++) {
                        synchronized (LOCK) {
                            shared += mix(shared + k, spin);
                        }
                        count++;
                    }
                }
                OPS.addAndGet(count);
            }, "lock-contender-" + i);
            workers[i].start();
        }

        long begin = System.nanoTime();
        start.countDown();
        for (Thread t : workers) {
            t.join();
        }
        long elapsed = System.nanoTime() - begin;

        long ops = OPS.get();
        System.out.printf("threads=%d, spin=%d, elapsed=%.3f s, entries=%d, throughput=%.0f ops/s%n",
                threads, spin, elapsed / 1e9, ops, ops / (elapsed / 1e9));
        if (shared == Long.MIN_VALUE) {
            System.out.println("Unreachable guard to prevent dead-code elimination");
        }
    }

    private static long mix(long x, int rounds) {
        for (int i = 0; i < rounds; i++) {
            x = x * 6364136223846793005L + 1442695040888963407L;
        }
        return x;
    }
}
