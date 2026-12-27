import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Heap Inspections target: populates the heap with an exact, predetermined count of
 * each category of memory waste.
 *
 * <p>Inspections rarely crash when broken; instead they silently under-report or over-report
 * findings. Running against an ad-hoc program only proves the feature did not throw, not that
 * its counts are accurate. Every waste category here uses fixed constants so verification can
 * assert exact reported counts against these constants.
 *
 * <p>Covers five inspection categories:
 *
 * <ul>
 *   <li>Large arrays: {@link #LARGE_ARRAY_COUNT} {@code byte[]} instances of
 *       {@link #LARGE_ARRAY_BYTES} bytes each;
 *   <li>Sparse arrays: {@link #SPARSE_ARRAY_COUNT} {@code Object[]} instances of length
 *       {@link #SPARSE_ARRAY_LENGTH}, each with only {@link #SPARSE_ARRAY_FILLED} non-null slots;
 *   <li>ThreadLocal-retained objects: {@link #THREAD_COUNT} live threads, each retaining a
 *       {@link #THREAD_LOCAL_BYTES}-byte {@code byte[]};
 *   <li>Duplicate strings: {@link #DUPLICATE_GROUPS} groups with {@link #DUPLICATE_PER_GROUP}
 *       identical string instances per group;
 *   <li>Empty collections: {@link #EMPTY_LIST_COUNT} empty {@code ArrayList} instances plus
 *       {@link #EMPTY_MAP_COUNT} empty {@code HashMap} instances.
 * </ul>
 *
 * <p>All objects are anchored in static fields so GC cannot reclaim them before the heap dump.
 *
 * <p>Usage: {@code java InspectionDemo [aliveSeconds]}
 */
public class InspectionDemo {

    /** Large arrays: 4 x 2 MB byte[], well above the 1 MB default threshold. */
    public static final int LARGE_ARRAY_COUNT = 4;
    public static final int LARGE_ARRAY_BYTES = 2 * 1024 * 1024;

    /** Sparse arrays: 200 Object[1000] arrays with only 50 filled slots each (5% fill ratio). */
    public static final int SPARSE_ARRAY_COUNT = 200;
    public static final int SPARSE_ARRAY_LENGTH = 1000;
    public static final int SPARSE_ARRAY_FILLED = 50;

    /** ThreadLocal retention: 3 threads, each retaining 1 MB. */
    public static final int THREAD_COUNT = 3;
    public static final int THREAD_LOCAL_BYTES = 1024 * 1024;

    /** Duplicate strings: 5 groups with 10,000 identical copies per group. */
    public static final int DUPLICATE_GROUPS = 5;
    public static final int DUPLICATE_PER_GROUP = 10_000;

    /** Empty collections. */
    public static final int EMPTY_LIST_COUNT = 30_000;
    public static final int EMPTY_MAP_COUNT = 20_000;

    /** Shared element pool referenced by non-null slots of sparse arrays without extra references. */
    static final class Leaf {
        final int id;

        Leaf(int id) {
            this.id = id;
        }
    }

    static byte[][] largeArrays;
    static Object[][] sparseArrays;
    static Leaf[] pool;
    static String[] duplicates;
    static List<?>[] emptyLists;
    static Map<?, ?>[] emptyMaps;
    static Thread[] workers;

    /** Per-thread payload retained for the lifetime of each thread (typical thread-pool leak pattern). */
    static final ThreadLocal<byte[]> PER_THREAD = new ThreadLocal<>();

    public static void main(String[] args) throws Exception {
        int aliveSeconds = args.length > 0 ? Integer.parseInt(args[0]) : 30;
        long begin = System.currentTimeMillis();
        System.out.println("pid=" + ProcessHandle.current().pid());

        largeArrays = new byte[LARGE_ARRAY_COUNT][];
        for (int i = 0; i < LARGE_ARRAY_COUNT; i++) {
            largeArrays[i] = new byte[LARGE_ARRAY_BYTES];
        }

        pool = new Leaf[SPARSE_ARRAY_FILLED];
        for (int i = 0; i < pool.length; i++) {
            pool[i] = new Leaf(i);
        }
        sparseArrays = new Object[SPARSE_ARRAY_COUNT][];
        for (int i = 0; i < SPARSE_ARRAY_COUNT; i++) {
            Object[] row = new Object[SPARSE_ARRAY_LENGTH];
            for (int j = 0; j < SPARSE_ARRAY_FILLED; j++) {
                row[j] = pool[j];
            }
            sparseArrays[i] = row;
        }

        // Dynamically constructed strings are not interned, ensuring 50,000 distinct String objects.
        duplicates = new String[DUPLICATE_GROUPS * DUPLICATE_PER_GROUP];
        int at = 0;
        for (int g = 0; g < DUPLICATE_GROUPS; g++) {
            for (int i = 0; i < DUPLICATE_PER_GROUP; i++) {
                duplicates[at++] = new StringBuilder("vlx-duplicate-payload-").append(g).toString();
            }
        }

        emptyLists = new List<?>[EMPTY_LIST_COUNT];
        for (int i = 0; i < EMPTY_LIST_COUNT; i++) {
            emptyLists[i] = new ArrayList<>();
        }
        emptyMaps = new Map<?, ?>[EMPTY_MAP_COUNT];
        for (int i = 0; i < EMPTY_MAP_COUNT; i++) {
            emptyMaps[i] = new HashMap<>();
        }

        CountDownLatch ready = new CountDownLatch(THREAD_COUNT);
        workers = new Thread[THREAD_COUNT];
        for (int i = 0; i < THREAD_COUNT; i++) {
            Thread t = new Thread(() -> {
                PER_THREAD.set(new byte[THREAD_LOCAL_BYTES]);
                ready.countDown();
                try {
                    Thread.sleep(Long.MAX_VALUE);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "vlx-holder-" + i);
            t.setDaemon(true);
            workers[i] = t;
            t.start();
        }
        ready.await();

        System.gc();
        System.out.printf("Heap prepared in %d ms%n", System.currentTimeMillis() - begin);
        System.out.println("READY " + System.currentTimeMillis());
        System.out.flush();

        Thread.sleep(aliveSeconds * 1000L);
        // Touch every static field so JIT cannot treat them as unused.
        System.out.println("Done: " + largeArrays.length + " " + sparseArrays.length + " "
                + duplicates.length + " " + emptyLists.length + " " + emptyMaps.length
                + " " + workers.length);
    }
}
