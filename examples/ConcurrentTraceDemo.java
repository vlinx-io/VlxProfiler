import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Concurrent cross-thread workload target: multiple requests run simultaneously sharing one thread pool.
 *
 * <h2>How it complements {@code AsyncTraceDemo}</h2>
 *
 * <p>{@code AsyncTraceDemo} runs requests <b>sequentially</b> so that any misattribution is
 * unambiguous: if a task is attributed to a different request, it is a clear bug. However,
 * sequential execution cannot prove correctness under concurrency, which is the real-world scenario
 * for async context propagation.
 *
 * <p>This demo fills that gap: {@link #REQUESTS} requests are issued <b>concurrently</b> by driver
 * threads, and all their dispatched tasks compete for the same 4-thread worker pool. Worker threads
 * continuously switch between tasks from different requests, so <b>any failure to restore context
 * after a task finishes immediately causes cross-request misattribution</b>.
 *
 * <p>Therefore, the primary acceptance criterion is strict: <b>zero misattributed tasks</b>.
 *
 * <h2>Why only six dispatch shapes are included</h2>
 *
 * <p>The ten shapes in {@code AsyncTraceDemo} include two intentional blind spots (blocking queue
 * handoff and {@code java.util.Timer}) that cannot be linked. This demo specifically verifies that
 * linked tasks are never misattributed, so it keeps only the six guaranteed-linkable shapes where
 * the linked count must equal the total task count.
 */
public class ConcurrentTraceDemo {

    /** Number of concurrent requests. Read via reflection by verifiers to avoid duplication. */
    public static final int REQUESTS = 24;
    /** Number of dispatch shapes per request. */
    public static final int SHAPES = 6;
    /** Total number of dispatched tasks. */
    public static final int TOTAL_TASKS = REQUESTS * SHAPES;

    /** Worker pool size, intentionally much smaller than REQUESTS to force heavy thread reuse. */
    private static final int POOL_SIZE = 4;
    /** Number of driver threads issuing requests concurrently. */
    private static final int DRIVERS = 8;
    /** Busy work duration per task in milliseconds. */
    private static final int WORK_MILLIS = 2;

    public static void main(String[] args) throws Exception {
        ConcurrentSteps.setBusyMillis(WORK_MILLIS);
        ExecutorService pool = Executors.newFixedThreadPool(POOL_SIZE, r -> {
            Thread t = new Thread(r, "vlx-conc-worker");
            t.setDaemon(true);
            return t;
        });
        ExecutorService drivers = Executors.newFixedThreadPool(DRIVERS, r -> {
            Thread t = new Thread(r, "vlx-conc-driver");
            t.setDaemon(true);
            return t;
        });

        ConcurrentRequests requests = new ConcurrentRequests(pool);
        List<Future<?>> pending = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            final String tag = "req-" + i;
            pending.add(drivers.submit(() -> {
                requests.handle(tag);
                return null;
            }));
        }
        for (Future<?> f : pending) {
            f.get();
        }

        drivers.shutdown();
        pool.shutdown();
        pool.awaitTermination(30, TimeUnit.SECONDS);
        // Pause briefly so the final events flush through JNI.
        Thread.sleep(300);
        System.out.println("Concurrent demo completed: " + REQUESTS + " concurrent requests x "
                + SHAPES + " shapes = " + TOTAL_TASKS + " tasks, executed "
                + ConcurrentSteps.executed());
    }
}

/** Represents a request boundary; a splitting probe is attached to this class. */
class ConcurrentRequests {

    private final ExecutorService pool;

    ConcurrentRequests(ExecutorService pool) {
        this.pool = pool;
    }

    /**
     * Handles a single request by dispatching one task per shape and waiting for all of them.
     *
     * <p>Invoked <b>concurrently</b> by multiple driver threads, each with its own tag.
     */
    void handle(String tag) {
        CountDownLatch done = new CountDownLatch(ConcurrentTraceDemo.SHAPES);

        pool.submit(() -> run("s0@" + tag, done));
        pool.execute(() -> run("s1@" + tag, done));
        pool.submit((Callable<String>) () -> {
            run("s2@" + tag, done);
            return tag;
        });
        CompletableFuture.supplyAsync(() -> {
            run("s3@" + tag, done);
            return tag;
        }, pool);
        CompletableFuture.runAsync(() -> {
            // Intentionally unrecorded hop so the chained stage becomes the second hop.
        }, pool).thenRunAsync(() -> run("s4@" + tag, done), pool);
        new Thread(() -> run("s5@" + tag, done), "vlx-conc-plain").start();

        try {
            if (!done.await(120, TimeUnit.SECONDS)) {
                throw new IllegalStateException(tag + " did not complete all tasks; remaining: "
                        + done.getCount() + ". Workload failed; metrics from this run are invalid.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void run(String stepTag, CountDownLatch done) {
        try {
            ConcurrentSteps.INSTANCE.work(stepTag);
        } finally {
            done.countDown();
        }
    }
}

/** Leaf task executor; a payload-recording probe is attached to this class. */
class ConcurrentSteps {

    static final ConcurrentSteps INSTANCE = new ConcurrentSteps();

    private static volatile int busyMillis = 2;
    private static final java.util.concurrent.atomic.AtomicInteger EXECUTED =
            new java.util.concurrent.atomic.AtomicInteger();

    static void setBusyMillis(int millis) {
        busyMillis = millis;
    }

    static int executed() {
        return EXECUTED.get();
    }

    /**
     * Performs a short burst of CPU and allocation work.
     *
     * @param stepTag task label encoding which request it <b>originally</b> belongs to
     */
    void work(String stepTag) {
        EXECUTED.incrementAndGet();
        long until = System.nanoTime() + busyMillis * 1_000_000L;
        long sink = 0;
        List<Integer> scratch = new ArrayList<>();
        while (System.nanoTime() < until) {
            for (int i = 0; i < 1000; i++) {
                sink += i * 31L;
            }
            scratch.add((int) (sink & 0xFF));
            if (scratch.size() > 64) {
                scratch.clear();
            }
        }
        if (sink == Long.MIN_VALUE) {
            System.out.println(stepTag);   // Unreachable; prevents dead-code elimination.
        }
    }
}
