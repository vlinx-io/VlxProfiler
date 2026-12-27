import java.util.ArrayList;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Feasibility target for cross-thread context propagation: each "request"
 * dispatches work to other threads using ten different submission patterns.
 *
 * <h2>What it measures</h2>
 *
 * <p>Probe splitting context ("which endpoint is currently executing") is stored
 * per thread. When work crosses a thread boundary, that context is lost and
 * downstream calls appear in the UI as unattributed ("not belonging to any
 * request"), even though they were triggered by a specific request.
 *
 * <p>There are three strategies for propagating context across threads (see
 * {@code AsyncMode}), each with blind spots. This demo quantifies those blind
 * spots into three exact counts: <b>propagated, missed, and misattributed</b>.
 *
 * <p><b>Misattribution is the most critical metric.</b> Missed calls clearly show
 * up as unattributed, whereas misattributed calls silently charge one request's
 * work to another request—producing plausible-looking but wrong numbers. Each task
 * therefore embeds its <b>true</b> owning request in its description string so
 * verifiers can compare it against the recorded splitting context and detect any
 * cross-talk immediately.
 *
 * <h2>Ten dispatch patterns</h2>
 *
 * <p>Patterns 0–7 cover common submission APIs; pattern 8 is an inherent blind
 * spot; pattern 9 tests the field-attachment strategy for unwrappable abstract
 * task types.
 *
 * <ol start="0">
 *   <li>{@code pool.submit(Runnable)} with a named class</li>
 *   <li>{@code pool.submit(lambda)}</li>
 *   <li>{@code pool.execute(lambda)}</li>
 *   <li>{@code pool.submit(Callable)}</li>
 *   <li>{@code CompletableFuture.supplyAsync(supplier, pool)}</li>
 *   <li>Second stage of a {@code CompletableFuture} chain ({@code thenRunAsync})</li>
 *   <li>{@code new Thread(lambda).start()}</li>
 *   <li>Virtual thread {@code Thread.ofVirtual().start(lambda)}</li>
 *   <li><b>BlockingQueue handoff:</b> enqueues a task consumed by a long-lived
 *       worker thread. <b>There is no submission method to intercept</b>, so
 *       call-site rewriting cannot cover it.</li>
 *   <li><b>{@code java.util.Timer}:</b> has a submission method, but accepts the
 *       abstract class {@code TimerTask}, which cannot be wrapped without breaking
 *       {@code cancel()} on the caller's original instance. Instead, context is
 *       attached to the task at submission without replacing it, and restored in
 *       the {@code TimerTask} subclass's {@code run()} method.</li>
 * </ol>
 *
 * <h2>Sequential requests</h2>
 *
 * <p>Each request waits for all ten of its tasks to finish before returning. This
 * prevents overlap so any misattribution is unambiguously a bug. It also cleanly
 * exposes worker-thread reuse: pool threads are created during the first request
 * and reused by the remaining seven, so thread-inheritance propagation strategies
 * stick the first request's context onto those threads permanently.
 */
public class AsyncTraceDemo {

    /** Total number of requests (read via reflection by test verifiers). */
    public static final int REQUESTS = 8;
    /** Number of dispatch patterns per request. */
    public static final int SHAPES = 10;
    /** Total number of dispatched tasks. */
    public static final int TOTAL_TASKS = REQUESTS * SHAPES;

    /** Busy-work duration per task in milliseconds so durations stand out above noise. */
    private static final int WORK_MILLIS = 2;

    public static void main(String[] args) throws Exception {
        AsyncSteps.setBusyMillis(WORK_MILLIS);
        ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "vlx-async-worker");
            t.setDaemon(true);
            return t;
        });
        BlockingQueue<Runnable> handoff = new ArrayBlockingQueue<>(64);
        Thread consumer = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    handoff.take().run();
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "vlx-async-handoff");
        consumer.setDaemon(true);
        consumer.start();
        Timer timer = new Timer("vlx-async-timer", true);

        AsyncRequests requests = new AsyncRequests(pool, handoff, timer);
        for (int i = 0; i < REQUESTS; i++) {
            requests.handle("req-" + i);
        }

        // Clean up and wait briefly for trailing events to flush across JNI.
        timer.cancel();
        consumer.interrupt();
        pool.shutdown();
        pool.awaitTermination(10, TimeUnit.SECONDS);
        Thread.sleep(300);
        System.out.println("Done: " + REQUESTS + " requests x " + SHAPES + " patterns = "
                + TOTAL_TASKS + " tasks, executed=" + AsyncSteps.executed());
    }
}

/**
 * Request entry point. Instrumented with a splitting probe so events recorded
 * during its execution are attributed to the request tag.
 */
class AsyncRequests {

    private final ExecutorService pool;
    private final java.util.concurrent.BlockingQueue<Runnable> handoff;
    private final Timer timer;

    AsyncRequests(ExecutorService pool, java.util.concurrent.BlockingQueue<Runnable> handoff,
                  Timer timer) {
        this.pool = pool;
        this.handoff = handoff;
        this.timer = timer;
    }

    /**
     * Handles a single request by dispatching work via all ten patterns and
     * awaiting completion of every task.
     *
     * @param tag request name (e.g., {@code req-3}), also used as the splitting context name
     */
    void handle(String tag) throws Exception {
        CountDownLatch done = new CountDownLatch(AsyncTraceDemo.SHAPES);

        // 0 -- submit a named Runnable class
        pool.submit(new NamedStep(step(0, tag), done));

        // 1 -- submit a lambda Runnable
        pool.submit(() -> run(step(1, tag), done));

        // 2 -- execute a lambda Runnable
        pool.execute(() -> run(step(2, tag), done));

        // 3 -- submit a Callable
        Callable<String> callable = () -> {
            run(step(3, tag), done);
            return tag;
        };
        pool.submit(callable);

        // 4 -- CompletableFuture initial stage
        CompletableFuture.supplyAsync(() -> {
            run(step(4, tag), done);
            return tag;
        }, pool);

        // 5 -- CompletableFuture chained second stage
        CompletableFuture.runAsync(() -> {
            // No event recorded here; serves only to make the next stage a second hop.
        }, pool).thenRunAsync(() -> run(step(5, tag), done), pool);

        // 6 -- start a platform thread
        new Thread(() -> run(step(6, tag), done), "vlx-async-plain").start();

        // 7 -- start a virtual thread
        Thread.ofVirtual().name("vlx-async-virtual").start(() -> run(step(7, tag), done));

        // 8 -- enqueue to a BlockingQueue consumed by a dedicated worker (no submit method to hook)
        handoff.put(new NamedStep(step(8, tag), done));

        // 9 -- java.util.Timer (abstract TimerTask cannot be wrapped; context is attached
        //      at schedule time and restored inside TimerTask.run())
        final String nine = step(9, tag);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                AsyncRequests.run(nine, done);
            }
        }, 1);

        // Wait for all tasks dispatched by this request; failure indicates a target bug.
        if (!done.await(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException(tag + " had unfinished tasks: " + done.getCount()
                    + " remaining; target app failed, results are invalid");
        }
    }

    /** Task description encoding its true owning request so verifiers can detect misattribution. */
    private static String step(int shape, String tag) {
        return "s" + shape + "@" + tag;
    }

    static void run(String stepTag, CountDownLatch done) {
        try {
            AsyncSteps.INSTANCE.work(stepTag);
        } finally {
            done.countDown();
        }
    }

    /** Named Runnable class used by patterns 0 and 8. */
    static final class NamedStep implements Runnable {
        private final String stepTag;
        private final CountDownLatch done;

        NamedStep(String stepTag, CountDownLatch done) {
            this.stepTag = stepTag;
            this.done = done;
        }

        @Override
        public void run() {
            AsyncRequests.run(stepTag, done);
        }
    }
}

/**
 * Leaf execution target. Instrumented with a payload probe recording one event per call.
 *
 * <p>The event description is the task's own tag (e.g., {@code s5@req-3}), while
 * its attributed splitting context comes from the executing thread's active
 * context—comparing the two immediately reveals correct propagation vs. misattribution.
 */
class AsyncSteps {

    static final AsyncSteps INSTANCE = new AsyncSteps();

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
     * @param stepTag task label, also recorded as the probe description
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
            System.out.println(stepTag);   // Unreachable; prevents dead-code elimination
        }
    }
}
