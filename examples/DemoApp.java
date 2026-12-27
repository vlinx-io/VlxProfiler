import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Sample workload target for the profiler.
 *
 * <p>Intentionally exercises several classic performance patterns: a CPU-intensive hot spot,
 * continuous object allocation, monitor lock contention, and an ever-growing collection that
 * simulates a memory leak. Snapshots captured from this app populate every major profiler view
 * for end-to-end verification.
 */
public class DemoApp {

    // Append-only list simulating a memory leak; appears as the largest retainer in heap snapshots.
    private static final List<byte[]> LEAKED = new ArrayList<>();

    private static final Object LOCK = new Object();
    private static long sharedCounter = 0;

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 10;
        System.out.println("DemoApp starting for " + seconds + "s");

        Thread cpuBurner = new Thread(DemoApp::burnCpu, "cpu-burner");
        Thread allocator = new Thread(DemoApp::allocate, "allocator");
        Thread contender1 = new Thread(DemoApp::contend, "contender-1");
        Thread contender2 = new Thread(DemoApp::contend, "contender-2");
        Thread sleeper = new Thread(DemoApp::sleepALot, "sleeper");

        cpuBurner.setDaemon(true);
        allocator.setDaemon(true);
        contender1.setDaemon(true);
        contender2.setDaemon(true);
        sleeper.setDaemon(true);

        cpuBurner.start();
        allocator.start();
        contender1.start();
        contender2.start();
        sleeper.start();

        Thread.sleep(seconds * 1000L);
        System.out.println("DemoApp finished. Leaked arrays: " + LEAKED.size()
                + ", counter: " + sharedCounter);
    }

    /** Pure computation creating a clear CPU hot spot and deep recursive Call Tree frames. */
    private static void burnCpu() {
        long total = 0;
        while (true) {
            total += fibonacci(24);
            total += hashLoop(5000);
            if (total == Long.MIN_VALUE) {
                System.out.println("Unreachable; prevents JIT dead-code elimination");
            }
        }
    }

    private static long fibonacci(int n) {
        if (n <= 1) return n;
        return fibonacci(n - 1) + fibonacci(n - 2);
    }

    private static long hashLoop(int rounds) {
        long acc = 0;
        for (int i = 0; i < rounds; i++) {
            acc += Integer.hashCode(i) * 31L;
        }
        return acc;
    }

    /** Continuous allocation: short-lived garbage plus retained byte arrays for allocation and heap views. */
    private static void allocate() {
        Map<String, byte[]> shortLived = new HashMap<>();
        while (true) {
            for (int i = 0; i < 200; i++) {
                byte[] chunk = new byte[ThreadLocalRandom.current().nextInt(1024, 8192)];
                shortLived.put("key-" + i, chunk);
            }
            shortLived.clear();

            synchronized (LEAKED) {
                if (LEAKED.size() < 20000) {
                    LEAKED.add(new byte[4096]);
                }
            }
            sleepQuietly(5);
        }
    }

    /** Two threads contend on the same monitor to generate lock contention events. */
    private static void contend() {
        while (true) {
            synchronized (LOCK) {
                sharedCounter += hashLoop(2000);
                sleepQuietly(2);
            }
            sleepQuietly(1);
        }
    }

    /** Sleeps continuously to verify that WAITING threads are not charged CPU time. */
    private static void sleepALot() {
        while (true) {
            sleepQuietly(50);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
    }
}
