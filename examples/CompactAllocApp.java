import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;

/**
 * Measures bytes allocated per call on the compact (folded) instrumentation hot path.
 *
 * <p>While {@code HotPathAllocApp} measures {@code onEnter} for expanded methods,
 * compact methods go through {@code onEnterCompact}, which runs even hotter
 * because framework/library call density is typically 1–2 orders of magnitude
 * higher than application code, and every folded call still executes the
 * entry-check fast path.
 *
 * <p>Exercises both compact branches on every iteration: {@link Entry} is the
 * compact boundary entry (records one node), and {@link Deep} runs inside the
 * compact region (folded, records nothing).
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:libvlxagent.dylib=mode=instrument,\
 *        instrfilter=compact:CompactAllocApp$Entry;compact:CompactAllocApp$Deep;ignored:CompactAllocApp,...
 *        CompactAllocApp
 * </pre>
 * The third filter rule {@code ignored:CompactAllocApp} is required: because the
 * first two rules start with {@code compact}, the default mode flips to expanded,
 * which would otherwise instrument the measurement loop itself.
 *
 * <p>Prints {@code OK} / {@code FAIL} / {@code INFO} lines to stdout for automated verification.
 */
public final class CompactAllocApp {

    /** Warmup iterations so internal Call Tree arrays reach steady-state capacity. */
    private static final int WARMUP = 500_000;

    /** Measured iterations (two instrumented calls per iteration: one entry, one folded). */
    private static final int ROUNDS = 2_000_000;

    /**
     * Maximum permitted allocated bytes per instrumented call.
     *
     * <p>Matches {@code HotPathAllocApp}: steady-state allocation should be 0,
     * leaving 1 byte of measurement margin (any accidental object allocation adds
     * at least 16 bytes per call).
     */
    private static final double MAX_BYTES_PER_CALL = 1.0;

    private static long sink;

    private CompactAllocApp() {
    }

    public static void main(String[] args) {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemorySupported()) {
            System.out.println("FAIL This JVM does not support per-thread allocation measurement");
            return;
        }
        bean.setThreadAllocatedMemoryEnabled(true);

        for (int i = 0; i < WARMUP; i++) {
            sink += Entry.enter(i);
        }

        // Verify instrumentation is actually active before measuring so 0 bytes cannot
        // falsely pass when no agent was attached.
        long entriesBefore = invocationCount();
        long foldedBefore = compactFoldedCount();
        if (entriesBefore < 0 || foldedBefore < 0) {
            System.out.println("FAIL InstrumentRuntime not found on classpath (missing -javaagent?); "
                    + "measurement invalid");
            return;
        }

        long bytesBefore = bean.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < ROUNDS; i++) {
            sink += Entry.enter(i);
        }
        long bytes = bean.getCurrentThreadAllocatedBytes() - bytesBefore;
        long entries = invocationCount() - entriesBefore;
        long folded = compactFoldedCount() - foldedBefore;

        // Ensure both compact branches were exercised (entry and folded interior).
        if (entries < ROUNDS) {
            System.out.printf("FAIL Compact entry was not instrumented: %d rounds, only %d entries recorded; "
                    + "0 allocated bytes proves nothing%n", ROUNDS, entries);
            return;
        }
        if (folded < ROUNDS) {
            System.out.printf("FAIL Compact interior path was not exercised: %d rounds, only %d folded calls%n",
                    ROUNDS, folded);
            return;
        }
        System.out.printf("OK Both compact paths exercised: %d rounds -> %d entries, %d folded%n",
                ROUNDS, entries, folded);

        long totalCalls = entries + folded;
        double perCall = bytes / (double) totalCalls;
        System.out.printf("INFO %d compact instrumented calls allocated %d bytes (%.4f bytes/call)%n",
                totalCalls, bytes, perCall);
        if (perCall <= MAX_BYTES_PER_CALL) {
            System.out.printf("OK Compact hot path allocated %.4f bytes/call (limit %.1f)%n",
                    perCall, MAX_BYTES_PER_CALL);
        } else {
            System.out.printf("FAIL Compact hot path allocated %.4f bytes/call, exceeding limit %.1f; "
                    + "inspect InstrumentRuntime.onEnterCompact for allocations%n",
                    perCall, MAX_BYTES_PER_CALL);
        }

        // Prevent JIT dead-code elimination of the timed loop.
        if (sink == Long.MIN_VALUE) {
            System.out.println(sink);
        }
    }

    /** Queries InstrumentRuntime for recorded invocations, or -1 if unavailable. */
    private static long invocationCount() {
        return askRuntime("invocationCount");
    }

    /** Queries InstrumentRuntime for folded compact invocations, or -1 if unavailable. */
    private static long compactFoldedCount() {
        return askRuntime("compactFoldedCount");
    }

    /**
     * Queries InstrumentRuntime via reflection so this demo has no compile-time
     * dependency on the agent JAR.
     */
    private static long askRuntime(String method) {
        try {
            Class<?> runtime =
                    Class.forName("io.vlinx.profiler.agent.instrument.InstrumentRuntime");
            Method m = runtime.getDeclaredMethod(method);
            m.setAccessible(true);
            return (Long) m.invoke(null);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** Compact boundary entry: invoked from uninstrumented main, so each call records a node. */
    public static final class Entry {

        private Entry() {
        }

        public static long enter(int seed) {
            return Deep.step(seed);
        }
    }

    /** Compact interior: every call is folded into Entry without recording a node. */
    public static final class Deep {

        private Deep() {
        }

        public static long step(int seed) {
            return seed * 31L + 7L;
        }
    }
}
