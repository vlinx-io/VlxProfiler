import java.util.concurrent.ThreadLocalRandom;

/**
 * Heavy lock-contention workload guaranteed never to deadlock, used to check for false-positive
 * deadlock reports.
 *
 * <p>The ground truth for this program is known in advance: <b>it must never report a deadlock
 * cycle</b>. Every thread acquires multiple locks in a strict global order (lower index first).
 * Consistent lock ordering guarantees an acyclic wait-for graph by construction rather than by
 * chance.
 *
 * <p>Therefore, any cycle reported on this target is a false positive. False cycles occur when
 * lock events span an interval while lock ownership is only sampled at an instant; treating an
 * instantaneous owner reading as valid across the entire interval can synthesize nonexistent
 * cycles. Higher contention and faster lock handoffs make such mismatches more likely, so this
 * target drives contention aggressively.
 *
 * <p>Usage: {@code java LockStormApp [seconds] [threads] [locks]}
 */
public class LockStormApp {

    private static long sink;

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        int threadCount = args.length > 1 ? Integer.parseInt(args[1]) : 12;
        int lockCount = args.length > 2 ? Integer.parseInt(args[2]) : 6;

        Object[] locks = new Object[lockCount];
        for (int i = 0; i < lockCount; i++) {
            locks[i] = new Object();
        }
        System.out.println("PID = " + ProcessHandle.current().pid());
        System.out.println("This workload acquires locks in a fixed global order; expected deadlock cycles: 0");

        long until = System.currentTimeMillis() + seconds * 1000L;
        Thread[] threads = new Thread[threadCount];
        for (int i = 0; i < threadCount; i++) {
            threads[i] = new Thread(() -> {
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                while (System.currentTimeMillis() < until) {
                    int a = rnd.nextInt(lockCount);
                    int b = rnd.nextInt(lockCount);
                    if (a == b) {
                        b = (b + 1) % lockCount;
                    }
                    // Always acquire the lower-indexed lock first so the wait-for graph stays acyclic.
                    int first = Math.min(a, b);
                    int second = Math.max(a, b);
                    synchronized (locks[first]) {
                        burnMicros(rnd.nextInt(20, 120));
                        synchronized (locks[second]) {
                            burnMicros(rnd.nextInt(20, 120));
                        }
                    }
                }
            }, "lock-contender-" + i);
            threads[i].start();
        }
        for (Thread t : threads) {
            t.join();
        }
        System.out.println("Done");
    }

    private static void burnMicros(int micros) {
        long end = System.nanoTime() + micros * 1000L;
        long x = 1;
        while (System.nanoTime() < end) {
            x = x * 6364136223846793005L + 1442695040888963407L;
        }
        sink += x;
    }
}
