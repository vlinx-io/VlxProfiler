import java.util.concurrent.CountDownLatch;

/**
 * Verification target for the three monitor-event fields: owner thread, lock identity,
 * and blocked duration.
 *
 * <p>Unlike {@code DeadlockApp}, which focuses purely on forming a deadlock cycle, this
 * target prints exact ground-truth values before and during execution so the captured
 * snapshot can be cross-checked directly against stdout.
 *
 * <p>Prints three ground-truth facts:
 * <ul>
 *   <li>Identity hash codes of all three lock objects (matching snapshot monitor IDs);
 *   <li>Which thread holds which lock and for how long (matching owner and wait duration);
 *   <li>Which thread is blocked on which lock once the 3-way deadlock cycle forms.
 * </ul>
 *
 * <p>Deterministic wait duration is created by having the holder sleep for 600 ms inside the
 * synchronized block while the waiter blocks at entry, giving a predictable ~600 ms wait time
 * subject only to OS scheduling jitter.
 *
 * <p>Usage: {@code java LockLabApp}
 */
public class LockLabApp {

    private static final Object LOCK_A = new Object();
    private static final Object LOCK_B = new Object();
    private static final Object LOCK_C = new Object();

    /** Duration the holder sleeps inside the critical section, setting expected wait time. */
    private static final long HOLD_MILLIS = 600;

    public static void main(String[] args) throws Exception {
        System.out.println("PID = " + ProcessHandle.current().pid());
        System.out.println("LOCK_A identityHashCode = " + System.identityHashCode(LOCK_A));
        System.out.println("LOCK_B identityHashCode = " + System.identityHashCode(LOCK_B));
        System.out.println("LOCK_C identityHashCode = " + System.identityHashCode(LOCK_C));

        measuredContention();
        deadlock();

        System.out.println("Deadlock cycle established; main thread sleeping indefinitely");
        Thread.sleep(Long.MAX_VALUE);
    }

    /**
     * Produces one contention event of predictable duration: {@code holder} keeps {@code LOCK_A}
     * for 600 ms while {@code waiter} blocks waiting to acquire it.
     */
    private static void measuredContention() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (LOCK_A) {
                held.countDown();
                sleep(HOLD_MILLIS);
            }
        }, "holder");
        Thread waiter = new Thread(() -> {
            try {
                held.await();
            } catch (InterruptedException e) {
                return;
            }
            long begin = System.nanoTime();
            synchronized (LOCK_A) {
                long blocked = (System.nanoTime() - begin) / 1_000_000;
                System.out.println("waiter blocked on LOCK_A for " + blocked + " ms (owner: holder)");
            }
        }, "waiter");

        holder.start();
        waiter.start();
        holder.join();
        waiter.join();
    }

    /** Creates a 3-thread, 3-lock deadlock cycle that can never unwind. */
    private static void deadlock() throws Exception {
        CountDownLatch held = new CountDownLatch(3);
        start("cycle-ab", LOCK_A, LOCK_B, held);
        start("cycle-bc", LOCK_B, LOCK_C, held);
        start("cycle-ca", LOCK_C, LOCK_A, held);
        held.await();
        System.out.println("cycle-ab holds LOCK_A and wants LOCK_B; "
                + "cycle-bc holds LOCK_B and wants LOCK_C; "
                + "cycle-ca holds LOCK_C and wants LOCK_A");
    }

    private static void start(String name, Object first, Object second, CountDownLatch held) {
        Thread t = new Thread(() -> {
            synchronized (first) {
                held.countDown();
                try {
                    held.await();
                } catch (InterruptedException e) {
                    return;
                }
                synchronized (second) {
                    System.out.println("Unreachable");
                }
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
