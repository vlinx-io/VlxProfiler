import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Virtual thread mount-tracking target: two groups of virtual threads, one burning CPU and one
 * sleeping exclusively.
 *
 * <p>Why two groups and what each validates:
 *
 * <ul>
 *   <li><b>CPU-burning group</b> validates attribution. Its count ({@value #BUSY_THREADS}) far
 *       exceeds the machine's CPU core count, so the carrier thread pool stays much smaller. If
 *       CPU sampling attributed samples to carrier threads instead of virtual threads, only as
 *       many threads as carriers would carry samples; with proper attribution, dozens of distinct
 *       virtual threads receive samples — an order-of-magnitude difference that stands out above
 *       noise.</li>
 *   <li><b>Sleep-only group</b> validates unmounted/parked duration. Each thread sleeps for a fixed
 *       {@value #SLEEPER_ROUNDS} rounds of {@value #SLEEPER_SLEEP_MILLIS} ms, which must match the
 *       recorded unmounted duration in the snapshot. It also serves as a negative control for CPU
 *       attribution: a sleeping virtual thread should not accumulate CPU samples.</li>
 * </ul>
 *
 * <p>CPU-burning virtual threads also sleep briefly between rounds to trigger mount/unmount
 * transitions; a virtual thread that never yields its carrier would always report a mount count of 1.
 *
 * <p>Thread counts and per-thread workloads are exposed as constants so verification harnesses can
 * read them via reflection without duplicating configuration.
 *
 * <p>Usage: {@code java VirtualThreadCpuApp}
 */
public final class VirtualThreadCpuApp {

    /** Number of CPU-burning virtual threads (must clearly exceed CPU core count). */
    public static final int BUSY_THREADS = 64;

    /** Number of rounds per CPU-burning virtual thread. */
    public static final int BUSY_ROUNDS = 6;

    /** Loop iterations per CPU-burning round. */
    public static final long BURN_ITERATIONS = 60_000_000L;

    /** Yield sleep duration between busy rounds (ms) to force mount/unmount transitions. */
    public static final long BUSY_YIELD_MILLIS = 5;

    /** Number of sleep-only virtual threads. */
    public static final int SLEEPER_THREADS = 8;

    /** Number of sleep rounds per sleep-only virtual thread. */
    public static final int SLEEPER_ROUNDS = 30;

    /** Sleep duration per round (ms). */
    public static final long SLEEPER_SLEEP_MILLIS = 50;

    /** Nominal total sleep duration per sleep-only virtual thread (ms). */
    public static final long SLEEPER_TOTAL_SLEEP_MILLIS = SLEEPER_ROUNDS * SLEEPER_SLEEP_MILLIS;

    /** Name prefix for CPU-burning virtual threads. */
    public static final String BUSY_PREFIX = "vthread-busy-";

    /** Name prefix for sleep-only virtual threads. */
    public static final String SLEEPER_PREFIX = "vthread-sleep-";

    /** Method name that burns CPU, matched in sampled call stacks. */
    public static final String BURN_METHOD = "burnCpu";

    // Prevents the JIT compiler from optimizing away the CPU burn loop.
    private static final AtomicLong SINK = new AtomicLong();

    public static void main(String[] args) throws Exception {
        long begin = System.nanoTime();
        List<Thread> all = new ArrayList<>(BUSY_THREADS + SLEEPER_THREADS);
        AtomicLong sleptSum = new AtomicLong();
        AtomicLong sleptMax = new AtomicLong();

        for (int i = 0; i < SLEEPER_THREADS; i++) {
            all.add(Thread.ofVirtual().name(SLEEPER_PREFIX + i)
                    .start(() -> sleepOnly(sleptSum, sleptMax)));
        }
        for (int i = 0; i < BUSY_THREADS; i++) {
            all.add(Thread.ofVirtual().name(BUSY_PREFIX + i).start(VirtualThreadCpuApp::busyLoop));
        }
        for (Thread t : all) {
            t.join();
        }

        // Report the measured sleep window as an exact upper bound for unmounted duration.
        //
        // Unmounted duration is bracketed without arbitrary tolerances: the lower bound is the
        // nominal total sleep time (Thread.sleep sleeps at least that long while unmounted), and
        // the upper bound is the wall-clock span measured by the sleeping thread itself (covering
        // all sleep intervals plus brief mounted intervals in between). Using a fixed constant as
        // an upper bound fails under host load when wakeups queue; using the in-run measurement
        // ensures both sides observe the same scheduling conditions.
        long average = sleptSum.get() / SLEEPER_THREADS;
        System.out.println("Sleep measured: avg " + average + " ns, max " + sleptMax.get()
                + " ns, nominal " + (SLEEPER_TOTAL_SLEEP_MILLIS * 1_000_000L) + " ns");
        System.out.println("SLEEPER_MEASURED_MAX_NANOS=" + sleptMax.get());
        System.out.println("Done: busy=" + BUSY_THREADS + ", sleepers="
                + SLEEPER_THREADS + ", sink=" + SINK.get());
        // Self-measured wall time used for overhead checks, excluding JVM startup and agent teardown.
        System.out.println("WALL_MILLIS=" + (System.nanoTime() - begin) / 1_000_000L);
    }

    private static void busyLoop() {
        for (int r = 0; r < BUSY_ROUNDS; r++) {
            SINK.addAndGet(burnCpu(BURN_ITERATIONS));
            try {
                Thread.sleep(BUSY_YIELD_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static long burnCpu(long iterations) {
        long acc = 0;
        for (long i = 0; i < iterations; i++) {
            acc += (i * 31) ^ (i >>> 3);
        }
        return acc;
    }

    private static void sleepOnly(AtomicLong sleptSum, AtomicLong sleptMax) {
        long begin = System.nanoTime();
        for (int r = 0; r < SLEEPER_ROUNDS; r++) {
            try {
                Thread.sleep(SLEEPER_SLEEP_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        long span = System.nanoTime() - begin;
        sleptSum.addAndGet(span);
        sleptMax.accumulateAndGet(span, Math::max);
    }
}
