import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Thread-pool starvation demo workload with known ground truth declared in public constants.
 *
 * <p>Supports two modes:
 *
 * <ul>
 *   <li>{@code starve}: a fixed pool of {@link #POOL_SIZE} workers is completely occupied by
 *       {@link #POOL_SIZE} tasks blocked indefinitely on a latch, while {@link #QUEUED_TASKS}
 *       additional tasks pile up in the queue. Expected result: {@link #EXPECTED_STARVED_POOLS}
 *       starved pool reported.
 *   <li>{@code calm}: the same pool size executes short tasks that finish quickly so workers spend
 *       most of their time idle waiting to take work from the queue. Expected result:
 *       {@link #EXPECTED_CALM_POOLS} (zero starved pools reported). Tasks burn CPU rather than
 *       sleeping; see {@link #CALM_TASK_MILLIS}.
 * </ul>
 *
 * <p>Both modes are needed as a positive/negative pair; testing {@code starve} alone would not
 * catch a detector that flags every thread pool unconditionally.
 *
 * <p><b>Why workers block in a waiting state rather than spinning on CPU:</b> the analyzer
 * distinguishes saturation (all workers actively computing and making progress) from starvation
 * (all workers occupied yet unable to make progress). Blocking on {@code CountDownLatch.await()}
 * reproduces the waiting shape typical of self-deadlocked or starved pools.
 *
 * <p>Configure a periodic thread-dump trigger when running so the snapshot contains at least two
 * thread dumps (matching {@code pool.minDumps}).
 *
 * <p>Usage: {@code java PoolStarvationDemo [seconds] [starve|calm]}
 */
public class PoolStarvationDemo {

    /** Number of worker threads in the fixed thread pool. */
    public static final int POOL_SIZE = 4;

    /** Number of backlog tasks queued in starve mode. */
    public static final int QUEUED_TASKS = 20;

    /** Expected number of starved pools reported in starve mode. */
    public static final int EXPECTED_STARVED_POOLS = 1;

    /** Expected number of starved pools reported in calm mode (must be zero). */
    public static final int EXPECTED_CALM_POOLS = 0;

    /**
     * Duration of each calm-mode task in milliseconds; short enough that thread dumps usually
     * observe workers idle on the work queue.
     *
     * <p>Calm tasks burn CPU rather than calling {@code Thread.sleep}. The detector treats an
     * occupied worker in a non-RUNNABLE state as stalled, and {@code Thread.sleep} puts threads
     * into {@code TIMED_WAITING}. Because all four tasks are submitted together, they would sleep
     * in lockstep; any thread dump landing inside that 5 ms window would observe a full pool with
     * every worker waiting, indistinguishable from starvation. CPU-burning tasks remain
     * {@code RUNNABLE} and are never misclassified as stalled.
     */
    public static final int CALM_TASK_MILLIS = 5;

    private static long sink;

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 12;
        boolean starve = args.length < 2 || "starve".equals(args[1]);

        System.out.println("pid=" + ProcessHandle.current().pid());
        System.out.println("mode=" + (starve ? "starve" : "calm")
                + ", expected starved pools: " + (starve ? EXPECTED_STARVED_POOLS : EXPECTED_CALM_POOLS));

        ExecutorService pool = Executors.newFixedThreadPool(POOL_SIZE);
        try {
            if (starve) {
                runStarving(pool, seconds);
            } else {
                runCalm(pool, seconds);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
        System.out.println("Done, sink=" + sink);
    }

    /**
     * Induces starvation by blocking all workers on a gate latch while queueing additional tasks,
     * mirroring classic pool self-starvation where running tasks wait for queued sub-tasks.
     */
    private static void runStarving(ExecutorService pool, int seconds) throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch allBlocked = new CountDownLatch(POOL_SIZE);
        for (int i = 0; i < POOL_SIZE; i++) {
            pool.submit(() -> {
                allBlocked.countDown();
                gate.await();       // Hold all workers blocked until collection is nearly complete.
                return null;
            });
        }
        // Wait until every worker is blocked before submitting backlog tasks.
        allBlocked.await();
        for (int i = 0; i < QUEUED_TASKS; i++) {
            final int n = i;
            pool.submit(() -> {
                sink += n;          // Never gets a turn to run while the gate is closed.
                return null;
            });
        }
        System.out.println("Pool saturated: " + POOL_SIZE + " workers blocked, "
                + QUEUED_TASKS + " tasks queued");
        // Keep the pool starved long enough for thread-dump triggers to fire, then release cleanly.
        Thread.sleep(Math.max(1, seconds - 1) * 1000L);
        gate.countDown();
    }

    /** Submits short tasks to the same pool so workers spend most of the time idle on the queue. */
    private static void runCalm(ExecutorService pool, int seconds) throws Exception {
        long until = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < until) {
            for (int i = 0; i < POOL_SIZE; i++) {
                final int n = i;
                pool.submit(() -> {
                    burnMillis(CALM_TASK_MILLIS);
                    return n;
                });
            }
            // Idle gap is much longer than task duration; this sleep runs on the main thread outside the pool.
            Thread.sleep(CALM_TASK_MILLIS * 20L);
        }
    }

    /** Burns CPU for the given duration; avoids sleep for the reason noted in {@link #CALM_TASK_MILLIS}. */
    private static void burnMillis(long millis) {
        long until = System.nanoTime() + millis * 1_000_000L;
        long acc = 0;
        while (System.nanoTime() < until) {
            for (int i = 0; i < 64; i++) {
                acc += i * 31L;
            }
        }
        sink += acc;
    }
}
