import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;

/**
 * Measures how many bytes a single instrumentation hook allocates, quantifying the
 * zero-allocation guarantee on the hot path.
 *
 * <p>Bytecode scanning ({@code HotPathAllocationTest}) inspects instructions directly
 * and cannot see inside JDK methods. This target verifies from the runtime side: it executes
 * the instrumented method in a loop, reads total thread allocations via
 * {@code ThreadMXBean.getThreadAllocatedBytes}, and divides by the call count. In steady state,
 * the result should be 0.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:libvlxagent.dylib=mode=instrument,instrfilter=profiled:HotPathAllocApp$Worker,...
 *        HotPathAllocApp
 * </pre>
 * Prints {@code OK} / {@code FAIL} / {@code INFO} lines to stdout for automated verification.
 *
 * <p>Only {@code Worker} is instrumented so that the measurement loop itself is excluded;
 * otherwise loop overhead and hook overhead could not be separated.
 */
public final class HotPathAllocApp {

    /** Warmup iterations so internal call-tree arrays finish doubling and reach steady state. */
    private static final int WARMUP = 500_000;

    /** Measured iterations. */
    private static final int ROUNDS = 2_000_000;

    /**
     * Maximum allowed bytes allocated per instrumented call.
     *
     * <p>In steady state this should be exactly 0. The 1-byte margin absorbs measurement
     * noise: {@code getThreadAllocatedBytes} reports a cumulative thread counter, and
     * occasional JVM activity (such as JIT deoptimization or exception table loading)
     * between readings can add a few dozen bytes, which amortizes to well under 1 byte
     * across two million calls. Any real object allocation on the hot path adds at least
     * 16 bytes per call (object header size alone), exceeding this threshold by an order
     * of magnitude.
     */
    private static final double MAX_BYTES_PER_CALL = 1.0;

    private static long sink;

    private HotPathAllocApp() {
    }

    public static void main(String[] args) throws Exception {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemorySupported()) {
            System.out.println("FAIL This JVM does not support per-thread allocation measurement");
            return;
        }
        bean.setThreadAllocatedMemoryEnabled(true);

        Worker worker = new Worker();
        for (int i = 0; i < WARMUP; i++) {
            sink += worker.step(i);
        }

        // Confirm instrumentation is actually active before measuring. Otherwise 0 bytes
        // would mean nothing ran rather than zero-allocation hooks, which is a false pass.
        long before = invocationCount();
        if (before < 0) {
            System.out.println("FAIL InstrumentRuntime not found on classpath; "
                    + "-javaagent is likely missing so nothing was measured");
            return;
        }
        long bytesBefore = bean.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < ROUNDS; i++) {
            sink += worker.step(i);
        }
        long bytes = bean.getCurrentThreadAllocatedBytes() - bytesBefore;
        long calls = invocationCount() - before;

        if (calls < ROUNDS) {
            System.out.printf("FAIL Instrumentation inactive: measured %d calls, runtime recorded %d. "
                    + "Zero allocated bytes proves nothing without active hooks%n", ROUNDS, calls);
            return;
        }
        System.out.printf("OK Instrumentation active: runtime recorded %d calls for %d iterations%n",
                calls, ROUNDS);

        double perCall = bytes / (double) ROUNDS;
        System.out.printf("INFO %d instrumented calls allocated %d bytes total (%.4f bytes/call)%n",
                ROUNDS, bytes, perCall);
        if (perCall <= MAX_BYTES_PER_CALL) {
            System.out.printf("OK Allocated %.4f bytes/call, within limit %.1f%n",
                    perCall, MAX_BYTES_PER_CALL);
        } else {
            System.out.printf("FAIL Allocated %.4f bytes/call, exceeding limit %.1f. "
                    + "Check InstrumentRuntime.onEnter/onExit for hot-path allocations%n",
                    perCall, MAX_BYTES_PER_CALL);
        }

        // Prevent JIT from eliminating the loop as dead code.
        if (sink == Long.MIN_VALUE) {
            System.out.println(sink);
        }
    }

    /**
     * Queries the instrumentation runtime for its total recorded invocation count, or -1 if unavailable.
     *
     * <p>Uses reflection so this example does not depend on the agent JAR at compile time.
     */
    private static long invocationCount() {
        try {
            Class<?> runtime =
                    Class.forName("io.vlinx.profiler.agent.instrument.InstrumentRuntime");
            Method m = runtime.getDeclaredMethod("invocationCount");
            m.setAccessible(true);
            return (Long) m.invoke(null);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** Instrumented target class. Performs pure arithmetic with zero object allocations. */
    public static final class Worker {
        private long acc;

        public long step(int seed) {
            acc = acc * 31 + seed;
            return acc ^ (acc >>> 17);
        }
    }
}
