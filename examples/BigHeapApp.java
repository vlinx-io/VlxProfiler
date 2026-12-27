import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;

/**
 * Stress-test target for heap traversal.
 *
 * <p>Designed to tune heap size and reference-edge count independently. The heap
 * holds two categories of objects: {@code byte[]} ballast chunks that occupy
 * memory without adding reference edges, and {@code Object[]} arrays whose
 * elements point into a shared pool of small objects (one element per reference
 * edge). Increasing ballast scales heap size; increasing {@code Object[]} count
 * and length scales reference edges.
 *
 * <p>Total object count is kept relatively low (hundreds of thousands) so that
 * per-object resident metadata (class, size, flags) remains small and memory
 * measurements isolate reference-edge overhead.
 *
 * <p>Usage: {@code java BigHeapApp [ballastMb] [arrayCount] [arrayLen] [poolSize] [aliveSeconds] [keepWarm=1]}
 */
public class BigHeapApp {

    /** Small pooled object with no outgoing references; acts purely as an edge target. */
    static final class Leaf {
        final int id;

        Leaf(int id) {
            this.id = id;
        }
    }

    // Held in static fields so GC never reclaims them and heap snapshots see the full graph.
    static Leaf[] pool;
    static Object[][] holders;
    static byte[][] ballast;

    public static void main(String[] args) throws Exception {
        int ballastMb = args.length > 0 ? Integer.parseInt(args[0]) : 3000;
        int arrayCount = args.length > 1 ? Integer.parseInt(args[1]) : 80_000;
        int arrayLen = args.length > 2 ? Integer.parseInt(args[2]) : 1_000;
        int poolSize = args.length > 3 ? Integer.parseInt(args[3]) : 200_000;
        int aliveSeconds = args.length > 4 ? Integer.parseInt(args[4]) : 180;
        // Disable keep-warm when heap exceeds physical RAM to avoid thrashing swap.
        boolean keepWarm = args.length <= 5 || !"0".equals(args[5]);

        long begin = System.currentTimeMillis();
        System.out.println("pid=" + ProcessHandle.current().pid());

        pool = new Leaf[poolSize];
        for (int i = 0; i < poolSize; i++) {
            pool[i] = new Leaf(i);
        }

        // Deterministic modulo indexing ensures identical heap topology across runs
        // for fair baseline vs. optimized comparisons.
        holders = new Object[arrayCount][];
        long edges = 0;
        for (int i = 0; i < arrayCount; i++) {
            Object[] row = new Object[arrayLen];
            for (int j = 0; j < arrayLen; j++) {
                row[j] = pool[(i * 31 + j * 7) % poolSize];
            }
            holders[i] = row;
            edges += arrayLen;
        }

        int chunkKb = 64;
        int chunkCount = ballastMb * 1024 / chunkKb;
        ballast = new byte[chunkCount][];
        for (int i = 0; i < chunkCount; i++) {
            ballast[i] = new byte[chunkKb * 1024];
        }

        System.gc();
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        long usedMb = memory.getHeapMemoryUsage().getUsed() / (1024 * 1024);
        System.out.printf("Heap ready: used=%d MB, edges~=%d, objects~=%d, elapsed=%d ms%n",
                usedMb, edges, poolSize + arrayCount + chunkCount,
                System.currentTimeMillis() - begin);
        System.out.println("READY " + System.currentTimeMillis());
        System.out.flush();

        startPauseWatch();
        if (keepWarm) {
            startKeepWarm();
        }
        Thread.sleep(aliveSeconds * 1000L);
        System.out.println("Exiting");
    }

    /**
     * Keeps heap pages resident and hot.
     *
     * <p>Continuously touches one byte per 4 KB across the ballast arrays. Without
     * this, an idle process on a memory-constrained host may have its heap
     * compressed by the OS, making RSS readings reflect OS compression rather than
     * true footprint. Real workloads actively read and write their heap.
     */
    private static void startKeepWarm() {
        Thread warmer = new Thread(() -> {
            int sink = 0;
            while (true) {
                for (byte[] chunk : ballast) {
                    for (int i = 0; i < chunk.length; i += 4096) {
                        sink += chunk[i];
                    }
                }
                for (Object[] row : holders) {
                    sink += row.length;
                }
                if (sink == Integer.MIN_VALUE) System.out.print("");
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "keep-warm");
        warmer.setDaemon(true);
        warmer.start();
    }

    /**
     * Measures stop-the-world pauses from inside the application.
     *
     * <p>Wakes every 10 ms and measures actual elapsed sleep time. During a heap
     * snapshot safepoint, this thread stalls along with the rest of the JVM, so
     * the overshoot directly reflects pause duration from outside the agent.
     */
    private static void startPauseWatch() {
        Thread watcher = new Thread(() -> {
            long slice = 10L;
            while (true) {
                long begin = System.nanoTime();
                try {
                    Thread.sleep(slice);
                } catch (InterruptedException e) {
                    return;
                }
                long overshootMs = (System.nanoTime() - begin) / 1_000_000L - slice;
                if (overshootMs >= 200) {
                    System.out.printf("PAUSE %d ms (at %d)%n", overshootMs,
                            System.currentTimeMillis());
                    System.out.flush();
                }
            }
        }, "pause-watch");
        watcher.setDaemon(true);
        watcher.start();
    }
}
