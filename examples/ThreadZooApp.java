import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;

/**
 * Thread Dumps view acceptance workload producing threads with exact, deterministic counts
 * declared in public constants.
 *
 * <p>Verifies four measurable behaviors:
 * <ol>
 *   <li><b>Identical stack grouping:</b> three groups of threads park along three distinct call
 *       paths, with every thread in a group parked at the exact same method and BCI. Grouping
 *       must yield three groups of {@link #THREADS_PER_GROUP} threads each.</li>
 *   <li><b>Thread dump diffing:</b> one cohort lives only during phase 1 and another starts in
 *       phase 2, so comparing the two dumps yields exact departed and arrived thread counts.</li>
 *   <li><b>Lock ownership and contention:</b> one thread holds a monitor while
 *       {@link #BLOCKED_THREADS} threads block on it; owner, waiters, and lock identity must all
 *       match in the dump.</li>
 *   <li><b>Virtual thread accounting:</b> {@link #VIRTUAL_THREADS} parked virtual threads are kept
 *       alive. JVMTI {@code GetAllStackTraces} omits parked virtual threads, so the live virtual
 *       thread count must still be reported accurately.</li>
 * </ol>
 *
 * <p>Timeline (paired with a {@code delay=2s;interval=4s} thread-dump trigger for two dumps):
 * <pre>
 *   0s ----------- 4s ----------- 8s
 *       Phase 1        Phase 2
 *          ^ dump 1 at 2s  ^ dump 2 at 6s
 * </pre>
 * Both dumps land in the middle of their respective phases with a two-second margin on either side.
 *
 * <p>Usage: {@code java ThreadZooApp}
 */
public class ThreadZooApp {

    /** Number of distinct call-path groups. */
    public static final int IDENTICAL_GROUPS = 3;
    /** Number of threads per group sharing an identical stack trace. */
    public static final int THREADS_PER_GROUP = 12;
    /** Threads active only in phase 1 (absent from the second dump). */
    public static final int PHASE1_ONLY = 5;
    /** Threads started in phase 2 (new in the second dump). */
    public static final int PHASE2_ONLY = 7;
    /** Threads blocked on the shared monitor. */
    public static final int BLOCKED_THREADS = 4;
    /** Parked virtual threads omitted from JVMTI stack dumps but reflected in live counts. */
    public static final int VIRTUAL_THREADS = 25;
    /** Duration of each phase in milliseconds. */
    public static final int PHASE_MILLIS = 4000;

    /** Thread name prefixes used by verification checks to count each cohort. */
    public static final String PHASE1_PREFIX = "phase1-only-";
    public static final String PHASE2_PREFIX = "phase2-only-";
    public static final String GROUP_PREFIX = "same-stack-";
    public static final String HOLDER_NAME = "lock-holder";
    public static final String BLOCKED_PREFIX = "lock-waiter-";

    /** Shared monitor held continuously by HOLDER_NAME while BLOCKED_THREADS wait on it. */
    private static final Object THE_LOCK = new Object();

    private static long sink;

    public static void main(String[] args) throws Exception {
        System.out.println("PID = " + ProcessHandle.current().pid());

        CountDownLatch forever = new CountDownLatch(1);
        CountDownLatch halfway = new CountDownLatch(1);

        // Three thread groups following distinct call paths before parking on the same latch.
        for (int i = 0; i < THREADS_PER_GROUP; i++) {
            startDaemon(GROUP_PREFIX + "A-" + i, () -> pathA(forever));
            startDaemon(GROUP_PREFIX + "B-" + i, () -> pathB(forever));
            startDaemon(GROUP_PREFIX + "C-" + i, () -> pathC(forever));
        }

        // Phase-1-only cohort: exits as soon as the halfway latch opens.
        for (int i = 0; i < PHASE1_ONLY; i++) {
            startDaemon(PHASE1_PREFIX + i, () -> await(halfway));
        }

        // Monitor contention cohort: one holder and BLOCKED_THREADS waiters.
        startDaemon(HOLDER_NAME, () -> {
            synchronized (THE_LOCK) {
                await(forever);
            }
        });
        // Give the holder time to acquire THE_LOCK before starting the waiters.
        Thread.sleep(300);
        for (int i = 0; i < BLOCKED_THREADS; i++) {
            startDaemon(BLOCKED_PREFIX + i, () -> {
                synchronized (THE_LOCK) {
                    burn(1);
                }
            });
        }

        // Parked virtual threads kept live to verify live virtual thread count reporting.
        List<Thread> virtuals = new ArrayList<>();
        for (int i = 0; i < VIRTUAL_THREADS; i++) {
            virtuals.add(Thread.ofVirtual().name("parked-vthread-" + i)
                    .start(() -> await(forever)));
        }

        System.out.println("Phase 1 ready, waiting for first thread dump");
        Thread.sleep(PHASE_MILLIS);

        // Transition to phase 2: release phase-1 threads and start phase-2 threads.
        halfway.countDown();
        for (int i = 0; i < PHASE2_ONLY; i++) {
            startDaemon(PHASE2_PREFIX + i, () -> await(forever));
        }
        System.out.println("Phase 2 ready, waiting for second thread dump");
        Thread.sleep(PHASE_MILLIS);

        System.out.println("Done");
        // Exit immediately; daemon threads terminate with the JVM.
    }

    // Three distinct call chains so each group differs across multiple frames, not just the outer lambda.
    private static void pathA(CountDownLatch gate) {
        stepA1(gate);
    }

    private static void stepA1(CountDownLatch gate) {
        await(gate);
    }

    private static void pathB(CountDownLatch gate) {
        stepB1(gate);
    }

    private static void stepB1(CountDownLatch gate) {
        stepB2(gate);
    }

    private static void stepB2(CountDownLatch gate) {
        await(gate);
    }

    private static void pathC(CountDownLatch gate) {
        stepC1(gate);
    }

    private static void stepC1(CountDownLatch gate) {
        stepC2(gate);
    }

    private static void stepC2(CountDownLatch gate) {
        stepC3(gate);
    }

    private static void stepC3(CountDownLatch gate) {
        await(gate);
    }

    private static void await(CountDownLatch gate) {
        try {
            gate.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void startDaemon(String name, Runnable body) {
        Thread t = new Thread(body, name);
        t.setDaemon(true);
        t.start();
    }

    private static void burn(int millis) {
        long end = System.nanoTime() + millis * 1_000_000L;
        long x = 1;
        while (System.nanoTime() < end) {
            x = x * 6364136223846793005L + 1442695040888963407L;
        }
        sink += x;
        LockSupport.parkNanos(1);
    }
}
