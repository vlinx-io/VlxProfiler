import java.util.concurrent.ThreadLocalRandom;

/**
 * Exception workload target: throws exceptions repeatedly from fixed sites with deterministic
 * counts to verify throw-site aggregation accuracy and measure exception-profiling overhead.
 *
 * <p>Covers four distinct exception patterns:
 *
 * <p>1. <b>Exceptions as control flow</b>: {@code Integer.parseInt} failing with
 * {@code NumberFormatException}, a common pattern in real systems and a major source of event
 * amplification. Because the throw site is inside the JDK, this verifies attribution for throw
 * sites outside application code.
 *
 * <p>2. <b>Application throw, immediate catch</b>: a fixed method throws
 * {@code IllegalStateException} and its direct caller catches it. Verifies that thousands of
 * throws from the same site aggregate into a single entry.
 *
 * <p>3. <b>Caught several frames up</b>: thrown in an inner method and caught three frames above.
 * JVMTI walks the stack to report the catch method, so this category is still classified as caught.
 *
 * <p>4. <b>Truly uncaught</b>: thrown on a dedicated thread with no catch block up to the thread
 * entry point. JVMTI reports a null catch method. This category represents genuine failures and
 * must be distinguished from caught control-flow exceptions.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=...,exceptions=true -cp classes ExceptionStormApp [scale]
 * </pre>
 */
public class ExceptionStormApp {

    /** Throw counts per category. */
    public static final int PARSE_THROWS = 20000;
    public static final int CAUGHT_THROWS = 15000;
    public static final int DEEP_THROWS = 5000;
    /** Uncaught throw count; kept small because each throw spawns a thread. */
    public static final int UNCAUGHT_THROWS = 50;

    /** Non-throwing baseline workload of comparable scale. */
    public static final int BASELINE_ROUNDS = 40000;

    public static void main(String[] args) {
        int scale = args.length > 0 ? Integer.parseInt(args[0]) : 1;

        long sink = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < BASELINE_ROUNDS * scale; i++) {
            sink += work(i);
        }
        long baselineNanos = System.nanoTime() - t0;

        t0 = System.nanoTime();
        for (int i = 0; i < PARSE_THROWS * scale; i++) {
            sink += parseOrZero("x" + i);
        }
        long parseNanos = System.nanoTime() - t0;

        t0 = System.nanoTime();
        for (int i = 0; i < CAUGHT_THROWS * scale; i++) {
            try {
                refuse(i);
            } catch (IllegalStateException expected) {
                sink += expected.getMessage().length();
            }
        }
        long caughtNanos = System.nanoTime() - t0;

        t0 = System.nanoTime();
        for (int i = 0; i < DEEP_THROWS * scale; i++) {
            try {
                outer(i);
            } catch (RuntimeException expected) {
                sink += 1;
            }
        }
        long deepNanos = System.nanoTime() - t0;

        t0 = System.nanoTime();
        for (int i = 0; i < UNCAUGHT_THROWS; i++) {
            Thread thread = new Thread(ExceptionStormApp::abandon, "vlx-uncaught-" + i);
            // Install a no-op handler to avoid flooding stderr with stack traces. This does not
            // affect JVMTI, which fires the exception event at throw time long before the handler.
            thread.setUncaughtExceptionHandler((t, e) -> { });
            thread.start();
            try {
                thread.join();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        long uncaughtNanos = System.nanoTime() - t0;

        int total = (PARSE_THROWS + CAUGHT_THROWS + DEEP_THROWS) * scale + UNCAUGHT_THROWS;
        System.out.printf("Completed: %d throws total (parse=%d, caught=%d, deep=%d, "
                        + "uncaught=%d), sink=%d%n",
                total, PARSE_THROWS * scale, CAUGHT_THROWS * scale, DEEP_THROWS * scale,
                UNCAUGHT_THROWS, sink);
        System.out.printf("Timings: baseline=%.1f ms, parse=%.1f ms, caught=%.1f ms, "
                        + "deep=%.1f ms, uncaught=%.1f ms, "
                        + "avg caught throw=%.2f us%n",
                baselineNanos / 1e6, parseNanos / 1e6, caughtNanos / 1e6, deepNanos / 1e6,
                uncaughtNanos / 1e6,
                (parseNanos + caughtNanos + deepNanos) / 1000.0
                        / ((PARSE_THROWS + CAUGHT_THROWS + DEEP_THROWS) * scale));
    }

    /** Plain computation of comparable cost to serve as a baseline. */
    private static long work(int i) {
        return ThreadLocalRandom.current().nextInt(2) == 0 ? i * 31L % 997 : i * 17L % 991;
    }

    /** Throw site inside the JDK: integer parse failure. */
    private static long parseOrZero(String text) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Throw site in application code, caught immediately by the direct caller. */
    private static void refuse(int i) {
        throw new IllegalStateException("refused " + (i % 10));
    }

    private static void outer(int i) {
        middle(i);
    }

    private static void middle(int i) {
        inner(i);
    }

    /** Nearest catch block is three frames up; JVMTI resolves it so this counts as caught. */
    private static void inner(int i) {
        throw new IllegalArgumentException("deep " + (i % 10));
    }

    /** Thrown on a dedicated thread with no catch block up to the thread entry point. */
    private static void abandon() {
        throw new UnsupportedOperationException("nobody catches this");
    }
}
