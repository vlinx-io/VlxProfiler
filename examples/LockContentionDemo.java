import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;

/**
 * Lock-contention hot-spot target with known ground truth encoded in public constants.
 *
 * <p>Both modes perform nearly identical work: the same number of threads acquire the same
 * {@link SharedLock} at the same frequency (cycle length is governed primarily by
 * {@link #PRIVATE_CRITICAL_MICROS}). <b>The only difference is the critical-section duration
 * under {@code SharedLock}</b>:
 *
 * <ul>
 *   <li>{@code hot}: critical section lasts {@link #HOT_CRITICAL_MICROS} microseconds. Eight
 *       threads queue up and accumulate blocking time several times the wall-clock duration.
 *       Expected result: report {@link #EXPECTED_HOT_LOCKS} contended lock.
 *   <li>{@code calm}: critical section lasts {@link #CALM_CRITICAL_MICROS} microseconds. The
 *       same eight threads acquire the same lock, but enter and exit so quickly that they
 *       almost never collide. Expected result: report {@link #EXPECTED_CALM_LOCKS} locks.
 * </ul>
 *
 * <p>This pair guards against a classic diagnostic mistake: <b>frequent acquisition is not the
 * same as significant blocking delay</b>. Both modes acquire {@code SharedLock} at the same
 * order of magnitude, so a count-only heuristic would falsely flag {@code calm} even though it
 * blocks for only ~0.1% of wall time (versus ~203% in {@code hot}).
 *
 * <p>Each thread also acquires its own uncontended {@link PrivateLock} to verify that mere
 * synchronization without contention is never flagged. In {@code hot} mode threads burn CPU
 * inside {@code PrivateLock}, whereas in {@code calm} mode they park (see {@link #parkMicros}).
 * Before starting the main workload, both modes run a short contention handshake confirming a
 * real {@code BLOCKED} transition so {@code calm} cannot silently pass when monitor profiling
 * is disabled.
 *
 * <p>CPU spinning (rather than {@code Thread.sleep}) is used inside the shared critical section
 * so the holder stays runnable while blocking other threads.
 *
 * <p>Usage: {@code java LockContentionDemo [seconds] [hot|calm]}
 */
public class LockContentionDemo {

    /** Number of contending worker threads. */
    public static final int THREADS = 8;

    /**
     * Critical-section duration under {@code SharedLock} in {@code hot} mode, in microseconds.
     *
     * <p>Must keep aggregate demand above 100% of wall time: with 8 threads each holding the lock
     * for {@code HOT_CRITICAL_MICROS} per cycle of {@code HOT_CRITICAL_MICROS + PRIVATE_CRITICAL_MICROS},
     * demand is {@code 8 * 4000 / 24000 = 133%}, making queueing unavoidable regardless of phase
     * alignment.
     *
     * <p>An earlier 2000 us value yielded only 73% demand, which on some multi-core schedulers
     * (e.g., 12-core macOS) could self-align into a collision-free round-robin schedule with
     * minimal blocking. Keeping demand strictly above 100% eliminates that scheduling artifact
     * (observed ~203% cumulative blocking ratio).
     */
    public static final int HOT_CRITICAL_MICROS = 4000;

    /** Critical-section duration under {@code SharedLock} in {@code calm} mode, in microseconds. */
    public static final int CALM_CRITICAL_MICROS = 2;

    /**
     * Duration each thread spends inside its own {@link PrivateLock}, in microseconds.
     *
     * <p>Also governs the acquisition frequency on {@code SharedLock}. Keeping this an order of
     * magnitude longer than {@code CALM_CRITICAL_MICROS} ensures {@code calm} threads rarely
     * collide—parking and waking a thread itself costs hundreds of microseconds, so overly tight
     * loops would still accumulate measurable blocking even with a 2 us critical section.
     */
    public static final int PRIVATE_CRITICAL_MICROS = 20000;

    /** Expected number of actionable contended locks reported in {@code hot} mode. */
    public static final int EXPECTED_HOT_LOCKS = 1;

    /** Expected number of actionable contended locks reported in {@code calm} mode. */
    public static final int EXPECTED_CALM_LOCKS = 0;

    /** Shared monitor contended across all worker threads, named for easy identification. */
    public static final class SharedLock {
    }

    /** Per-thread uncontended monitor. */
    public static final class PrivateLock {
    }

    private static long sink;

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        boolean hot = args.length < 2 || "hot".equals(args[1]);
        int criticalMicros = hot ? HOT_CRITICAL_MICROS : CALM_CRITICAL_MICROS;

        System.out.println("pid=" + ProcessHandle.current().pid());
        System.out.println("mode=" + (hot ? "hot" : "calm")
                + ", sharedLockCriticalMicros=" + criticalMicros
                + ", expectedHotLocks=" + (hot ? EXPECTED_HOT_LOCKS : EXPECTED_CALM_LOCKS));

        Object sharedLock = new SharedLock();
        ensureContention(sharedLock);
        long until = System.currentTimeMillis() + seconds * 1000L;
        CountDownLatch done = new CountDownLatch(THREADS);
        Thread[] threads = new Thread[THREADS];
        for (int i = 0; i < THREADS; i++) {
            threads[i] = new Thread(() -> {
                Object privateLock = new PrivateLock();
                try {
                    while (System.currentTimeMillis() < until) {
                        synchronized (sharedLock) {
                            burnMicros(criticalMicros);
                        }
                        synchronized (privateLock) {
                            if (hot) {
                                burnMicros(PRIVATE_CRITICAL_MICROS);
                            } else {
                                parkMicros(PRIVATE_CRITICAL_MICROS);
                            }
                        }
                    }
                } finally {
                    done.countDown();
                }
            }, "contender-" + i);
            threads[i].start();
        }
        done.await();
        for (Thread t : threads) {
            t.join();
        }
        System.out.println("Done, sink=" + sink);
    }

    /** Forces one deterministic BLOCKED transition before the main workload in both modes. */
    private static void ensureContention(Object sharedLock) throws InterruptedException {
        Thread contender = new Thread(() -> {
            synchronized (sharedLock) {
                // Exits immediately once the main thread releases the lock.
            }
        }, "contention-handshake");
        contender.setDaemon(true);
        boolean blocked;
        synchronized (sharedLock) {
            contender.start();
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (contender.getState() != Thread.State.BLOCKED
                    && System.nanoTime() < deadline) {
                LockSupport.parkNanos(100_000L);
            }
            blocked = contender.getState() == Thread.State.BLOCKED;
            if (blocked) {
                burnMicros(1000);
            }
        }
        contender.join(1000);
        if (!blocked || contender.isAlive()) {
            throw new IllegalStateException(
                    "Lock contention handshake did not enter BLOCKED state or finish within timeout.");
        }
        System.out.println("CHECK lock-handshake blocked=true completed=true");
    }

    /**
     * Parks during the private-lock phase in {@code calm} mode without consuming CPU cores.
     *
     * <p>{@code calm} mode models frequent acquisitions with near-zero hold time. If all 8
     * threads spun continuously in their private locks, an overloaded host could preempt the
     * thread currently holding {@code SharedLock} for 2 us, causing the other 7 threads to
     * legitimately pile up behind it (observed 1.2s-1.5s of blocking under heavy CI CPU load,
     * and 4.8% under full local CPU saturation versus 0.0% when parking). Parking preserves
     * the exact {@link #PRIVATE_CRITICAL_MICROS} cadence without CPU starvation.
     */
    private static void parkMicros(long micros) {
        long until = System.nanoTime() + micros * 1000L;
        long left;
        while ((left = until - System.nanoTime()) > 0) {
            LockSupport.parkNanos(left);
        }
    }

    /** Spins on CPU for the requested duration so the lock holder remains RUNNABLE. */
    private static void burnMicros(long micros) {
        long until = System.nanoTime() + micros * 1000L;
        long acc = 0;
        while (System.nanoTime() < until) {
            for (int i = 0; i < 64; i++) {
                acc += i * 31L;
            }
        }
        sink += acc;
    }
}
