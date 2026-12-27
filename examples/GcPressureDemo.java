import java.util.ArrayList;
import java.util.List;

/**
 * GC pressure workload with known ground truth encoded in the constants below.
 *
 * <p>Supports two modes:
 *
 * <ul>
 *   <li>{@code churn}: pins a large live set near the heap limit, continuously allocates
 *       short-lived garbage, and triggers {@link #FULL_GCS} explicit full GCs. Expected outcome:
 *       GC pause overhead significantly exceeds the JVM pause target, so the analyzer reports a
 *       high GC pause-ratio finding.
 *   <li>{@code calm}: allocates modest short-lived garbage with no pinned live set and no full GCs.
 *       Young collections still occur, but remain fast and cheap. Expected outcome:
 *       {@link #EXPECTED_CALM_CONCLUSIONS} findings (none reported).
 * </ul>
 *
 * <p><b>Note on full-GC counts:</b> although {@link #FULL_GCS} explicit {@code System.gc()} calls
 * are executed, whether every single one is tagged as a full GC in the snapshot depends on
 * timestamp correlation between native JVMTI pause callbacks and Java GC notifications. Under
 * dense GC activity, some notifications may fail to pair and appear as untagged pauses. Therefore,
 * assertions should check the GC pause ratio rather than an exact full-GC count.
 *
 * <p>Run with {@code -Xmx128m}, which is paired with {@link #LIVE_SET_MB}: a 48 MB live set on a
 * 128 MB heap runs reliably with agent overhead, whereas pinning half the heap (48/96 or 64/128)
 * triggers {@code OutOfMemoryError}, and a much larger heap triggers too few collections.
 *
 * <p>Usage: {@code java -Xmx128m GcPressureDemo [seconds] [churn|calm]}
 */
public class GcPressureDemo {

    /** Number of explicit full GCs triggered in churn mode. */
    public static final int FULL_GCS = 6;

    /** Pinned live set size in MB, sized close enough to -Xmx128m to create sustained GC pressure. */
    public static final int LIVE_SET_MB = 48;

    /** Short-lived allocation volume per round in MB. */
    public static final int CHURN_MB_PER_ROUND = 8;

    /**
     * Short-lived allocation rate per second in calm mode (MB/s).
     *
     * <p>Intentionally non-zero: zero allocation would produce no GC events at all, which only
     * tests missing-data handling rather than verifying that normal young GCs produce no false
     * positives.
     */
    public static final int CALM_MB_PER_SECOND = 24;

    /** Expected number of findings in calm mode (none). */
    public static final int EXPECTED_CALM_CONCLUSIONS = 0;

    private static final int ONE_MB = 1024 * 1024;

    /** Pinned live data held in a static field so GC cannot reclaim it. */
    static List<byte[]> liveSet;

    private static long sink;

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 12;
        boolean churn = args.length < 2 || "churn".equals(args[1]);

        System.out.println("pid=" + ProcessHandle.current().pid());
        System.out.println("mode=" + (churn ? "churn" : "calm")
                + ", maxHeap=" + (Runtime.getRuntime().maxMemory() / ONE_MB) + " MB");

        if (!churn) {
            runCalm(seconds);
            return;
        }

        liveSet = new ArrayList<>(LIVE_SET_MB);
        for (int i = 0; i < LIVE_SET_MB; i++) {
            liveSet.add(new byte[ONE_MB]);
        }
        System.out.println("Pinned live set ready: " + LIVE_SET_MB + " MB");

        long until = System.currentTimeMillis() + seconds * 1000L;
        int round = 0;
        int fullGcsDone = 0;
        while (System.currentTimeMillis() < until) {
            for (int i = 0; i < CHURN_MB_PER_ROUND; i++) {
                byte[] garbage = new byte[ONE_MB];
                garbage[0] = (byte) round;
                sink += garbage[0];
            }
            round++;
            // Spread explicit full GCs across the capture window so pause pressure is sustained
            // rather than clustered in one burst.
            if (fullGcsDone < FULL_GCS && round % 4 == 0) {
                System.gc();
                fullGcsDone++;
            }
        }
        // Top up any remaining full GCs so the workload always fulfills its FULL_GCS contract even
        // when invoked with a short duration.
        while (fullGcsDone < FULL_GCS) {
            System.gc();
            fullGcsDone++;
        }
        System.out.println("Completed: churn rounds=" + round + ", explicitFullGcs=" + fullGcsDone
                + ", sink=" + sink);
    }

    /**
     * Baseline healthy workload: allocates short-lived objects without retaining a live set.
     *
     * <p>Young collections happen periodically but stay inexpensive because almost nothing survives.
     * Verifiers should report zero GC pressure issues for this mode.
     */
    private static void runCalm(int seconds) throws Exception {
        long until = System.currentTimeMillis() + seconds * 1000L;
        int chunksPerSecond = CALM_MB_PER_SECOND * 16;      // 64 KB per chunk
        while (System.currentTimeMillis() < until) {
            for (int i = 0; i < chunksPerSecond / 20; i++) {
                byte[] garbage = new byte[64 * 1024];
                garbage[0] = 1;
                sink += garbage[0];
            }
            Thread.sleep(50);
        }
        System.out.println("Completed (calm): allocated ~"
                + (long) CALM_MB_PER_SECOND * seconds + " MB of short-lived objects, "
                + "expected findings=" + EXPECTED_CALM_CONCLUSIONS);
    }
}
