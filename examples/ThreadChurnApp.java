/**
 * Signal-sampling regression workload: burns CPU on the main thread while continuously spawning
 * and joining short-lived worker threads.
 *
 * <p>Each newly started JVM thread calls {@code malloc} (e.g., via {@code pthread_getattr_np}).
 * If a sampling signal arrives during that allocation and the signal handler invokes
 * {@code GetEnv} or allocates, the thread deadlocks on the allocator lock and stalls the JVM (see
 * {@code docs/zero-allocation-audit.md}, section 4.7). At 1 ms sampling with thousands of threads
 * per second, this reliably reproduced the deadlock within seconds before the fix.
 *
 * <p>Usage: {@code java ThreadChurnApp <seconds>}. Prints {@code CHURN threads=<count>} on exit.
 */
public class ThreadChurnApp {
    static volatile long sink;

    static long spin(long rounds) {
        long x = 0;
        for (long i = 0; i < rounds; i++) {
            x += i * 31 ^ (x >>> 3);
        }
        return x;
    }

    public static void main(String[] args) throws Exception {
        int seconds = Integer.parseInt(args[0]);
        long[] created = {0};
        Thread churn = new Thread(() -> {
            while (true) {
                Thread worker = new Thread(() -> sink += spin(20_000));
                worker.start();
                created[0]++;
                try {
                    worker.join();
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "churn");
        churn.setDaemon(true);
        churn.start();
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        while (System.nanoTime() < end) {
            sink += spin(5_000_000);
        }
        churn.interrupt();
        churn.join(10_000);
        System.out.println("CHURN threads=" + created[0]);
    }
}
