import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Scale target designed to generate a very wide Call Tree.
 *
 * <p>Unlike other targets that exercise a specific profiling feature, this target stresses data
 * scale. Measuring main-thread blocking before offloading Call Tree construction and aggregation
 * to a Web Worker requires tens of thousands of nodes, since trees with only a few thousand nodes
 * build in a millisecond or two. {@code vlx-web/src/mock/generators.ts} targets a design scale of
 * 50K Call Tree nodes and 100K Flame Graph rectangles; this app produces real snapshots at that
 * scale.
 *
 * <p>At each level, execution selects one of {@link #BRANCH} classes implementing the same method
 * name and descends {@link #DEPTH} levels. Because frames include the class name, each level adds
 * {@code BRANCH} distinct nodes, producing {@code BRANCH^DEPTH} leaf paths. With the defaults
 * ({@code 6^6 = 46,656} leaf paths), the full tree including internal nodes reaches roughly
 * {@value #TOTAL_PATHS_HINT} nodes.
 *
 * <p>Paths are chosen deterministically rather than randomly by decomposing a monotonically
 * increasing counter into {@link #DEPTH} base-{@link #BRANCH} digits. Every path is visited
 * equally often, distributing samples evenly across the tree so repeated runs on the same machine
 * produce consistent node counts suitable for performance benchmarking.
 *
 * <p>Usage: {@code java WideCallTreeApp [seconds] [threads]}
 */
public class WideCallTreeApp {

    /** Number of branch choices at each level; together with DEPTH this controls tree size. */
    public static final int BRANCH = 6;
    /** Call depth. BRANCH^DEPTH equals the number of distinct leaf paths. */
    public static final int DEPTH = 6;
    /** Spin iterations at the leaf to concentrate samples on deep paths. */
    public static final int LEAF_SPINS = 160;
    /** Default run duration in seconds so all paths are traversed and node counts stabilize. */
    public static final int DEFAULT_SECONDS = 90;
    /** Default number of worker threads. */
    public static final int DEFAULT_THREADS = 4;

    /** Number of leaf paths: BRANCH^DEPTH = 46,656. */
    public static final int LEAF_PATHS = 46656;
    /** Upper bound on total Call Tree nodes including intermediate levels, for verification. */
    public static final int TOTAL_PATHS_HINT = 55986;

    private static volatile boolean running = true;
    private static final AtomicLong routesWalked = new AtomicLong();
    private static final AtomicLong sink = new AtomicLong();

    /** Single-level hop: six classes sharing the same method name form six distinct Call Tree nodes. */
    interface Step {
        long walk(int depth, long route);
    }

    static final class Alpha implements Step {
        public long walk(int depth, long route) { return descend(depth, route); }
    }

    static final class Bravo implements Step {
        public long walk(int depth, long route) { return descend(depth, route); }
    }

    static final class Charlie implements Step {
        public long walk(int depth, long route) { return descend(depth, route); }
    }

    static final class Delta implements Step {
        public long walk(int depth, long route) { return descend(depth, route); }
    }

    static final class Echo implements Step {
        public long walk(int depth, long route) { return descend(depth, route); }
    }

    static final class Foxtrot implements Step {
        public long walk(int depth, long route) { return descend(depth, route); }
    }

    private static final Step[] STEPS = {
        new Alpha(), new Bravo(), new Charlie(), new Delta(), new Echo(), new Foxtrot(),
    };

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_SECONDS;
        int threads = args.length > 1 ? Integer.parseInt(args[1]) : DEFAULT_THREADS;

        System.out.println("WideCallTreeApp starting: " + seconds + "s, " + threads + " threads");
        System.out.println("Branch=" + BRANCH + ", depth=" + DEPTH
                + ", leafPaths=" + LEAF_PATHS + ", maxNodesHint=" + TOTAL_PATHS_HINT);
        System.out.println("PID = " + ProcessHandle.current().pid());

        // Start each thread at an evenly spaced offset in the route space so workers do not
        // cluster on the same path and skew shallow vs. deep sampling distribution.
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final long start = (long) i * (LEAF_PATHS / Math.max(1, threads));
            Thread t = new Thread(() -> loop(start), "walker-" + i);
            t.setDaemon(true);
            workers.add(t);
        }
        workers.forEach(Thread::start);

        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            Thread.sleep(500);
        }
        running = false;
        for (Thread t : workers) {
            t.join(5000);
        }
        System.out.printf("Done. Walked %d routes (avg %.1f visits per leaf path)%n",
                routesWalked.get(), routesWalked.get() / (double) LEAF_PATHS);
        System.out.println("Checksum = " + sink.get());
    }

    private static void loop(long start) {
        long route = start;
        long local = 0;
        while (running) {
            local += descend(DEPTH, route);
            routesWalked.incrementAndGet();
            route++;
            if (route >= LEAF_PATHS) {
                route = 0;
            }
        }
        sink.addAndGet(local);
    }

    /**
     * Descends one level. {@code route} is decomposed in base {@code BRANCH}; the lowest digit
     * selects the branch at this level and the quotient selects deeper levels.
     */
    private static long descend(int depth, long route) {
        if (depth <= 0) {
            return leaf(route);
        }
        int pick = (int) (route % BRANCH);
        return STEPS[pick].walk(depth - 1, route / BRANCH);
    }

    /** Brief spin loop at the leaf so most samples land on deep paths. */
    private static long leaf(long route) {
        long acc = route;
        for (int i = 0; i < LEAF_SPINS; i++) {
            acc = acc * 6364136223846793005L + 1442695040888963407L;
            acc ^= acc >>> 29;
        }
        return acc;
    }
}
