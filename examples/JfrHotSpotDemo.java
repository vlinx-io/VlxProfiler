/**
 * JFR import cross-check target: one dominant hot spot outweighs all other methods.
 *
 * <p>Answers a single question: does a snapshot imported from a JFR recording rank the same
 * top Hot Spot method as a snapshot captured directly by the vlx agent? Running the same
 * target twice—once with {@code -XX:StartFlightRecording} and once with the vlx agent—must
 * produce the same #1 method. {@link #burnHot} executes {@link #HOT_CHUNKS_PER_ROUND} units
 * of work for every {@link #COLD_CHUNKS_PER_ROUND} unit in {@link #burnCold}, keeping the
 * ranking unambiguous even under sampling variance.
 *
 * <p>In addition to CPU samples, this workload generates real data for other JFR event types:
 * {@link #ARRAYS_PER_ROUND} array allocations drive allocation samples and young-GC events,
 * while an initial lock-contention phase generates monitor events and thread-state transitions.
 * The contender thread exits after {@link #LOCK_ROUNDS} rounds instead of staying alive so it
 * does not flood either snapshot with parked samples.
 *
 * <p>Usage: {@code java JfrHotSpotDemo [seconds]}
 */
public final class JfrHotSpotDemo {

    // ---- Expected values read reflectively by verification checks ----

    /** Expected display signature of the top hot spot method. */
    public static final String HOT_METHOD = "JfrHotSpotDemo.burnHot()";

    /** Work chunks executed by the hot method per round. */
    public static final int HOT_CHUNKS_PER_ROUND = 24;
    /** Work chunks executed by the cold companion method per round. */
    public static final int COLD_CHUNKS_PER_ROUND = 1;

    /** Multiply-add/math operations per chunk, sized to run hundreds of microseconds. */
    public static final int CHUNK_OPS = 300_000;

    /** Default run duration in seconds (matched by the JFR recording duration). */
    public static final int RUN_SECONDS = 30;

    /** Arrays allocated per round while budget remains. */
    public static final int ARRAYS_PER_ROUND = 256;
    /** Size in bytes of each allocated array. */
    public static final int ARRAY_BYTES = 32 * 1024;
    /**
     * Total number of arrays allocated across the entire run.
     *
     * <p>Using a fixed quota rather than allocating continuously yields an exact expected byte
     * total ({@link #ALLOC_TOTAL_BYTES}). The quota finishes within the first 7-8 seconds so
     * minor differences in recording window length do not truncate the allocation total.
     */
    public static final int ALLOC_TOTAL_ARRAYS = 16_000;

    /** Exact expected total allocated bytes compared against imported allocation totals. */
    public static final long ALLOC_TOTAL_BYTES = (long) ALLOC_TOTAL_ARRAYS * ARRAY_BYTES;

    /** Number of lock-contention rounds run at startup. */
    public static final int LOCK_ROUNDS = 400;

    /** Minimum self-time share expected for the top hot spot in both snapshots. */
    public static final double HOT_MIN_SHARE = 0.50;

    private static final Object LOCK = new Object();

    /** Volatile sinks preventing dead-code elimination. */
    private static volatile double sink;
    private static volatile int lockCounter;
    private static volatile byte[] keepAlive;

    private JfrHotSpotDemo() {
    }

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : RUN_SECONDS;
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;

        Thread contender = new Thread(JfrHotSpotDemo::contend, "lock-contender");
        contender.setDaemon(true);
        contender.start();
        contend();
        contender.join();

        long rounds = 0;
        int allocated = 0;
        double acc = 0;
        while (System.nanoTime() < deadline) {
            for (int i = 0; i < HOT_CHUNKS_PER_ROUND; i++) {
                acc += burnHot(rounds + i);
            }
            for (int i = 0; i < COLD_CHUNKS_PER_ROUND; i++) {
                acc += burnCold(rounds + i);
            }
            allocated += allocate(ALLOC_TOTAL_ARRAYS - allocated);
            rounds++;
        }
        sink = acc;

        System.out.println("Completed " + rounds + " rounds: hot="
                + (rounds * HOT_CHUNKS_PER_ROUND) + ", cold="
                + (rounds * COLD_CHUNKS_PER_ROUND));
        System.out.println("Allocated " + allocated + " arrays ("
                + ((long) allocated * ARRAY_BYTES) + " bytes total)");
        System.out.println("sink=" + sink + ", lockCounter=" + lockCounter);
    }

    /**
     * Dominant CPU hot spot where most process CPU time is spent.
     *
     * <p>Combines multiplication, addition, and square-root operations to prevent JIT
     * constant folding from eliminating the loop.
     */
    public static double burnHot(long seed) {
        double acc = seed * 0.5;
        for (int i = 1; i <= CHUNK_OPS; i++) {
            acc += Math.sqrt(acc * 1.0000001 + i) - i * 0.000001;
        }
        return acc;
    }

    /** Secondary method performing similar work at a much smaller share to populate the list. */
    public static double burnCold(long seed) {
        double acc = seed * 0.25;
        for (int i = 1; i <= CHUNK_OPS; i++) {
            acc += Math.cbrt(acc * 1.0000001 + i) - i * 0.000001;
        }
        return acc;
    }

    /**
     * Allocates a batch of byte arrays to trigger JFR allocation samples and young-generation GC.
     *
     * @param budget remaining array allocation quota
     * @return number of arrays allocated in this batch
     */
    private static int allocate(int budget) {
        int count = Math.min(ARRAYS_PER_ROUND, budget);
        byte[] last = null;
        for (int i = 0; i < count; i++) {
            last = new byte[ARRAY_BYTES];
            last[0] = (byte) i;
        }
        if (last != null) {
            keepAlive = last;
        }
        return count;
    }

    /**
     * Runs two threads contending on the same monitor with occasional {@code wait}/{@code notifyAll}
     * calls to produce monitor and thread-state events, then exits after {@link #LOCK_ROUNDS} rounds.
     */
    private static void contend() {
        for (int r = 0; r < LOCK_ROUNDS; r++) {
            synchronized (LOCK) {
                lockCounter++;
                // Perform real work inside the critical section so the peer thread actually blocks.
                double acc = 0;
                for (int i = 1; i <= 20_000; i++) {
                    acc += Math.sqrt(i);
                }
                sink = acc;
                if (r % 40 == 0) {
                    try {
                        LOCK.wait(1);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    LOCK.notifyAll();
                }
            }
        }
    }
}
