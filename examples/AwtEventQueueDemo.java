import java.awt.EventQueue;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.swing.SwingUtilities;

/**
 * Target application for AWT/Swing Event Dispatch Thread (EDT) context propagation:
 * each "request" submits work to the EDT using four dispatch APIs.
 *
 * <h2>What it measures</h2>
 *
 * <p>Desktop applications routinely dispatch work onto the Event Dispatch Thread
 * ({@code AWT-EventQueue-0}). Because probe splitting context is thread-local,
 * handing work to the EDT loses the caller's request context and leaves downstream
 * events unattributed in the UI.
 *
 * <p>This demo quantifies propagation into three counts: <b>propagated, missed,
 * and misattributed</b>. Misattribution is the most critical check: each task
 * embeds its <b>true</b> owning request in its description string so verifiers can
 * compare it against the recorded splitting context and detect cross-talk immediately.
 *
 * <h2>Four dispatch patterns</h2>
 *
 * <ol start="0">
 *   <li>{@code EventQueue.invokeLater(Runnable)} -- fire and return</li>
 *   <li>{@code EventQueue.invokeAndWait(Runnable)} -- submit and wait for completion</li>
 *   <li>{@code SwingUtilities.invokeLater(Runnable)}</li>
 *   <li>{@code SwingUtilities.invokeAndWait(Runnable)}</li>
 * </ol>
 *
 * <p>Although {@code SwingUtilities} delegates to {@code EventQueue}, that
 * delegation resides inside JDK classes which call-site instrumentation does not
 * rewrite; only the application call to {@code SwingUtilities.invokeLater(...)} is
 * instrumented. Both API pairs must therefore be verified separately.
 *
 * <h2>Headless execution</h2>
 *
 * <p>This demo always runs in headless mode ({@code -Djava.awt.headless=true}).
 * The EDT still starts and processes {@code invokeLater} events in headless mode,
 * avoiding opening GUI windows or stealing keyboard focus during automated runs.
 */
public class AwtEventQueueDemo {

    /** Total number of requests (read via reflection by test verifiers). */
    public static final int REQUESTS = 8;
    /** Number of dispatch patterns per request. */
    public static final int SHAPES = 4;
    /** Total number of dispatched tasks. */
    public static final int TOTAL_TASKS = REQUESTS * SHAPES;

    /** Busy-work duration per task in milliseconds so durations stand out above noise. */
    private static final int WORK_MILLIS = 2;

    public static void main(String[] args) throws Exception {
        if (!java.awt.GraphicsEnvironment.isHeadless()) {
            // In headed mode macOS adds a Dock icon and may steal keyboard focus during
            // repeated automated runs, so fail fast unless headless mode is enabled.
            System.out.println("This demo must run in headless mode; pass -Djava.awt.headless=true");
            System.exit(2);
        }
        AwtSteps.setBusyMillis(WORK_MILLIS);

        AwtRequests requests = new AwtRequests();
        for (int i = 0; i < REQUESTS; i++) {
            requests.handle("req-" + i);
        }

        // Wait briefly for trailing events to flush across JNI.
        Thread.sleep(300);
        System.out.println("AWT demo done: " + REQUESTS + " requests x " + SHAPES + " patterns = "
                + TOTAL_TASKS + " tasks, executed=" + AwtSteps.executed());
    }
}

/**
 * Request entry point. Instrumented with a splitting probe so events recorded
 * during its execution are attributed to the request tag.
 */
class AwtRequests {

    /**
     * Handles a single request by dispatching work to the EDT via all four APIs
     * and awaiting completion of every task.
     *
     * @param tag request name (e.g., {@code req-3}), also used as the splitting context name
     */
    void handle(String tag) throws Exception {
        CountDownLatch done = new CountDownLatch(AwtEventQueueDemo.SHAPES);

        // 0 -- dispatch asynchronously to AWT EventQueue
        final String zero = step(0, tag);
        EventQueue.invokeLater(() -> run(zero, done));

        // 1 -- dispatch synchronously to AWT EventQueue
        final String one = step(1, tag);
        EventQueue.invokeAndWait(() -> run(one, done));

        // 2 -- dispatch asynchronously via SwingUtilities (its delegation to EventQueue lives
        //      in JDK classes, so instrumentation must intercept this application call site)
        final String two = step(2, tag);
        SwingUtilities.invokeLater(() -> run(two, done));

        // 3 -- dispatch synchronously via SwingUtilities
        final String three = step(3, tag);
        SwingUtilities.invokeAndWait(() -> run(three, done));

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
            AwtSteps.INSTANCE.work(stepTag);
        } finally {
            done.countDown();
        }
    }
}

/**
 * Leaf execution target. Instrumented with a payload probe recording one event per call.
 *
 * <p>The event description is the task's own tag (e.g., {@code s2@req-3}), while
 * its attributed splitting context comes from the executing thread's active
 * context—comparing the two immediately reveals correct propagation vs. misattribution.
 */
class AwtSteps {

    static final AwtSteps INSTANCE = new AwtSteps();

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
