import java.util.ArrayList;
import java.util.List;

/**
 * GC workload target: continuously allocates short-lived objects while retaining a modest live set
 * to trigger a steady stream of garbage collections.
 *
 * <p>Verifies end-to-end GC detail correlation: pause durations come from native JVMTI callbacks,
 * while collector name, GC cause, and before/after heap sizes are parsed from Java GC notifications
 * and matched by timestamp during snapshot serialization. Both agents must be attached; attaching
 * only {@code -agentpath} produces GC pause durations without collector names or causes.
 *
 * <p>Young-generation collections occur naturally from allocation pressure. A final explicit
 * {@code System.gc()} guarantees at least one full GC during a short run so full-GC tagging and
 * cause strings ({@code System.gc()} vs. {@code G1 Evacuation Pause}) can be verified.
 *
 * <p>Usage:
 * <pre>
 *   java -Xmx64m -agentpath:dist/libvlxagent.dylib=... -javaagent:dist/vlx-agent.jar \
 *        -cp classes GcChurnApp [rounds]
 * </pre>
 */
public class GcChurnApp {

    /** Number of allocation rounds. */
    public static final int ROUNDS = 3000;
    /** Number of short-lived arrays allocated per round. */
    public static final int PER_ROUND = 200;
    /** Size of each short-lived array in bytes. */
    public static final int CHUNK_BYTES = 4096;
    /** Retained object count so young collections promote live data into the old generation. */
    public static final int RETAINED = 20000;

    public static void main(String[] args) {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : ROUNDS;

        List<byte[]> retained = new ArrayList<>(RETAINED);
        long sink = 0;
        long t0 = System.nanoTime();

        for (int r = 0; r < rounds; r++) {
            for (int i = 0; i < PER_ROUND; i++) {
                byte[] chunk = new byte[CHUNK_BYTES];
                chunk[0] = (byte) i;
                chunk[CHUNK_BYTES - 1] = (byte) r;
                sink += chunk[0] + chunk[CHUNK_BYTES - 1];
            }
            if (retained.size() < RETAINED) {
                retained.add(new byte[64]);
            } else {
                // Once full, rotate entries so old-generation objects also become garbage.
                retained.set(r % RETAINED, new byte[64]);
            }
        }

        long elapsed = System.nanoTime() - t0;

        // Force one full GC after timing completes so it does not skew the allocation loop timing.
        System.gc();
        System.out.printf("Completed: %d rounds x %d arrays of %d bytes (%.0f MB total), "
                        + "retained=%d, sink=%d, elapsed=%.1f ms%n",
                rounds, PER_ROUND, CHUNK_BYTES,
                (double) rounds * PER_ROUND * CHUNK_BYTES / (1024 * 1024),
                retained.size(), sink, elapsed / 1e6);
    }
}
