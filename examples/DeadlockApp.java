import java.util.concurrent.CountDownLatch;

/**
 * Deterministic deadlock workload for validating deadlock detection in the Monitors view.
 *
 * <p>Three threads acquire three monitors in a cycle: thread 1 locks A then B, thread 2 locks B
 * then C, and thread 3 locks C then A. A {@link CountDownLatch} barrier ensures all three threads
 * hold their first monitor before attempting the second, guaranteeing a deadlock cycle. Once
 * deadlocked, the three threads remain blocked indefinitely.
 *
 * <p>Before triggering the deadlock, a warmup phase generates resolvable lock contention so the
 * monitor event table contains normal contention records as well.
 *
 * <p>Usage: {@code java DeadlockApp [warmupSeconds]}
 */
public class DeadlockApp {

    private static final Object A = new Object();
    private static final Object B = new Object();
    private static final Object C = new Object();

    private static long sink;

    public static void main(String[] args) throws Exception {
        int warmupSeconds = args.length > 0 ? Integer.parseInt(args[0]) : 4;
        System.out.println("PID = " + ProcessHandle.current().pid());

        contendForAWhile(warmupSeconds);
        System.out.println("Warmup complete; triggering deadlock");

        CountDownLatch held = new CountDownLatch(3);
        start("deadlock-thread-1", A, B, held);
        start("deadlock-thread-2", B, C, held);
        start("deadlock-thread-3", C, A, held);
        held.await();
        System.out.println("All three threads hold their first monitor; deadlock cycle formed");

        // Keep the main thread alive so profiling continues.
        Thread.sleep(Long.MAX_VALUE);
    }

    /** Four threads contend on the same three monitors in consistent order to produce normal lock events. */
    private static void contendForAWhile(int seconds) throws InterruptedException {
        long until = System.currentTimeMillis() + seconds * 1000L;
        Thread[] threads = new Thread[4];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                while (System.currentTimeMillis() < until) {
                    synchronized (A) {
                        burn(2);
                    }
                    synchronized (B) {
                        burn(2);
                    }
                    synchronized (C) {
                        burn(2);
                    }
                }
            }, "contender-" + i);
            threads[i].start();
        }
        for (Thread t : threads) {
            t.join();
        }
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

    private static void burn(int millis) {
        long end = System.nanoTime() + millis * 1_000_000L;
        long x = 1;
        while (System.nanoTime() < end) {
            x = x * 6364136223846793005L + 1442695040888963407L;
        }
        sink += x;
    }
}
