package io.vlinx.profiler.engine.store;

import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Standalone benchmark measuring page-cache budget fairness when multiple sessions analyze large
 * snapshots concurrently.
 *
 * <p>Not run as part of {@code mvn test} because a full run takes 1-2 minutes. Run manually via:
 *
 * <pre>
 * java -Xmx2g -XX:MaxDirectMemorySize=1g \
 *      -Dvlx.engine.pageCacheBudgetBytes=268435456 \
 *      -Dvlx.engine.spillDir=$HOME/Temp/vlx-cache-bench \
 *      -cp vlx-engine/target/classes:vlx-engine/target/test-classes \
 *      io.vlinx.profiler.engine.store.MultiSessionCacheBench 4 skew
 * </pre>
 *
 * <h2>Workload Design</h2>
 *
 * <p>Each simulated session owns its own {@link WorkArrays} and worker thread, mimicking dominator
 * tree iterations over a {@code doms} array. Sessions start on a staggered schedule to expose
 * first-come-first-served starvation when earlier sessions grab disproportionate budget shares.
 * Every session executes the exact same random seed and access count, so runtime spread directly
 * measures budget fairness.
 *
 * <h2>Access Patterns</h2>
 *
 * <p><b>skew</b> (default): cubes a uniform random number on {@code [0, 1)} so half of all accesses
 * hit the first 12% of elements, matching real heaps where a few dominant classes account for most
 * objects. Once cache size drops below the hot working set, miss rates spike sharply.
 *
 * <p><b>uniform</b>: uniform random indices across the entire array with no hot working set. Equal
 * partitioning slightly increases aggregate misses compared to giving the entire cache to one
 * session (an inherent property of LRU under uniform random traffic), trading peak single-session
 * hit rate for bounded worst-case tail latency.
 */
public final class MultiSessionCacheBench {

    /** Elements per session hot array (default 50M ints = ~190 MB; override with -Dbench.elements). */
    private static final int ELEMENTS = Integer.getInteger("bench.elements", 50_000_000);

    /** Number of random read-modify-write accesses per session. */
    private static final int ACCESSES = Integer.getInteger("bench.accesses", 2_000_000);

    /** Stagger delay in milliseconds between session launches. */
    private static final long STAGGER_MILLIS = 300;

    /**
     * Post-computation behavior:
     * <ul>
     *   <li>{@code none}: close immediately and return quota to the pool (default).</li>
     *   <li>{@code hold}: keep {@link WorkArrays} open to simulate an idle session browsing results.</li>
     *   <li>{@code hold-park}: keep open but call {@code parkPageCache()} upon completion to yield quota.</li>
     * </ul>
     */
    private static String AFTER = "none";

    /** Latch holding early-finishing sessions open until full-workload sessions complete. */
    private static CountDownLatch HOLD = new CountDownLatch(0);

    public static void main(String[] args) throws Exception {
        int sessions = args.length > 0 ? Integer.parseInt(args[0]) : 4;
        String pattern = args.length > 1 ? args[1] : "skew";
        // none / hold / hold-park; see runSession
        String after = args.length > 2 ? args[2] : "none";
        HOLD = new CountDownLatch("none".equals(after) ? 0 : Math.max(0, sessions - 2));
        AFTER = after;
        System.out.printf(Locale.ROOT,
                "Sessions=%d, pattern=%s, after=%s, "
                        + "hot array=%,d ints (%,d MB) per session, accesses=%,d%n",
                sessions, pattern, after, ELEMENTS, (long) ELEMENTS * 4 >> 20, ACCESSES);
        System.out.printf(Locale.ROOT, "Process page-cache budget: %,d MB%n%n",
                WorkArrays.pageCacheBudgetBytes() >> 20);

        Result[] results = new Result[sessions];
        CountDownLatch done = new CountDownLatch(sessions);
        long t0 = System.nanoTime();
        for (int i = 0; i < sessions; i++) {
            final int id = i;
            Thread thread = new Thread(() -> {
                try {
                    results[id] = runSession(id, pattern, sessions);
                } catch (Throwable t) {
                    t.printStackTrace();
                } finally {
                    done.countDown();
                }
            }, "session-" + id);
            thread.start();
            Thread.sleep(STAGGER_MILLIS);
        }
        done.await(30, TimeUnit.MINUTES);
        long totalMillis = (System.nanoTime() - t0) / 1_000_000;

        System.out.println();
        System.out.println("| Session | Cache (Start -> End) | Time (s) | Misses | Write-backs | Hit Rate |");
        System.out.println("|---|---|---|---|---|---|");
        double slowest = 0;
        double fastest = Double.MAX_VALUE;
        long totalMisses = 0;
        for (Result r : results) {
            if (r == null) {
                continue;
            }
            System.out.printf(Locale.ROOT, "| %d | %,d -> %,d MB | %.2f | %,d | %,d | %.1f%% |%n",
                    r.id, r.cacheBytesStart >> 20, r.cacheBytesEnd >> 20, r.millis / 1000.0,
                    r.misses, r.writeBacks, r.hitRate * 100);
            slowest = Math.max(slowest, r.millis);
            fastest = Math.min(fastest, r.millis);
            totalMisses += r.misses;
        }
        System.out.println();
        System.out.printf(Locale.ROOT,
                "Slowest %.2f s, fastest %.2f s, slowdown ratio %.2fx; "
                        + "total misses %,d; wall-clock %.2f s%n",
                slowest / 1000.0, fastest / 1000.0, slowest / Math.max(1.0, fastest),
                totalMisses, totalMillis / 1000.0);
    }

    private static Result runSession(int id, String pattern, int sessions) {
        // When AFTER != "none", all sessions except the last two run 1/20 of the workload so they
        // finish early and enter idle/parked state while the last two continue computing.
        boolean early = !"none".equals(AFTER) && id < sessions - 2;
        int accesses = early ? ACCESSES / 20 : ACCESSES;
        try (WorkArrays arrays = WorkArrays.open(0, StorageMode.DISK)) {
            long cacheStart = arrays.pageCacheCapacityBytes();
            IntVector doms = arrays.ints("doms", ELEMENTS, AccessHint.RANDOM);
            // Pre-fill sequentially to mimic dominator initialization (excluded from timed window).
            doms.fill(-1);
            long missBefore = arrays.pageMissCount();
            long writeBefore = arrays.pageWriteBackCount();
            long start = System.nanoTime();

            Random random = new Random(20260826L);
            boolean skew = !"uniform".equals(pattern);
            long acc = 0;
            for (int i = 0; i < accesses; i++) {
                int idx;
                if (skew) {
                    double u = random.nextDouble();
                    idx = (int) (ELEMENTS * u * u * u);
                    if (idx >= ELEMENTS) {
                        idx = ELEMENTS - 1;
                    }
                } else {
                    idx = random.nextInt(ELEMENTS);
                }
                int v = doms.get(idx);
                acc += v;
                doms.set(idx, v == -1 ? idx : v);
            }
            if (acc == Long.MIN_VALUE) {
                System.out.println("Blackhole: " + acc);
            }
            long millis = (System.nanoTime() - start) / 1_000_000;
            if (early) {
                if ("hold-park".equals(AFTER)) {
                    arrays.parkPageCache();
                }
                HOLD.countDown();
            } else if (!"none".equals(AFTER)) {
                try {
                    HOLD.await(30, TimeUnit.MINUTES);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new Result(id, cacheStart, arrays.pageCacheCapacityBytes(), millis,
                    arrays.pageMissCount() - missBefore,
                    arrays.pageWriteBackCount() - writeBefore,
                    arrays.pageHitRate());
        }
    }

    private record Result(int id, long cacheBytesStart, long cacheBytesEnd, long millis,
                          long misses, long writeBacks, double hitRate) {
    }
}
