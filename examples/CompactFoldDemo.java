/**
 * Target application for {@code compact} (folded) method filters in instrumentation mode.
 *
 * <p>Verifies that folded code loses zero nanoseconds of elapsed time—it simply
 * collapses into the compact boundary entry node instead of creating individual
 * child rows. If folded code calls back into expanded application code, that
 * callback subtree expands normally again.
 *
 * <p>Four explicitly filtered roles (none relying on default rules):
 *
 * <ul>
 *   <li>{@link App} (expanded) -- outer application code.</li>
 *   <li>{@link Framework} (compact) -- framework facade. Every call from
 *       {@code App} enters the compact region and produces one Call Tree node.</li>
 *   <li>{@link Internal} (compact) -- framework internals called only from within
 *       the compact region; must never appear in the Call Tree, with all time
 *       charged to the boundary entry node.</li>
 *   <li>{@link Callback} (expanded) -- application callback invoked from inside
 *       the compact region; must expand again in the Call Tree.</li>
 * </ul>
 *
 * <p>Timing assertions rely on deterministic floors rather than machine speed:
 * {@link Internal#deeper} busy-spins for {@link #INTERNAL_SPIN_MICROS} us and
 * {@link App#handle} sleeps for {@link #OUTER_SLEEP_MICROS} us, so lower-bound
 * assertions always hold regardless of host load.
 *
 * <p>Usage: {@code java CompactFoldDemo}
 */
public final class CompactFoldDemo {

    // ---- Expected counts and timing floors (read via reflection by verifiers) ----

    /** Number of outer application calls. */
    public static final int OUTER_CALLS = 200;

    /** Number of framework facade calls per outer call. */
    public static final int DISPATCH_PER_OUTER = 2;

    /** Number of framework internal calls per dispatch. */
    public static final int INTERNAL_PER_DISPATCH = 3;

    /** Total framework dispatch calls (each is a compact boundary entry node). */
    public static final int DISPATCH_CALLS = OUTER_CALLS * DISPATCH_PER_OUTER;

    /** Total application callback invocations (one per dispatch). */
    public static final int CALLBACK_CALLS = DISPATCH_CALLS;

    /** Total calls to the second framework facade method (one per callback). */
    public static final int HELPER_CALLS = CALLBACK_CALLS;

    /**
     * Total calls to framework internal {@link Internal#step}.
     *
     * <p>{@link #INTERNAL_PER_DISPATCH} per dispatch plus one per helper; none
     * should appear in the Call Tree because all occur inside compact regions.
     */
    public static final int INTERNAL_CALLS =
            DISPATCH_CALLS * INTERNAL_PER_DISPATCH + HELPER_CALLS;

    /** Total folded calls across both Internal.step and Internal.deeper. */
    public static final int FOLDED_CALLS = INTERNAL_CALLS * 2;

    /** Busy-spin duration in microseconds inside Internal.deeper. */
    public static final int INTERNAL_SPIN_MICROS = 200;

    /** Sleep duration in microseconds inside App.handle. */
    public static final int OUTER_SLEEP_MICROS = 300;

    /**
     * Minimum elapsed nanoseconds per {@link Framework#dispatch} call.
     *
     * <p>{@code dispatch} itself does no work; all time comes from folded
     * {@link Internal} calls. Asserting this floor verifies that folded time is
     * rolled into the entry node rather than dropped.
     */
    public static final long DISPATCH_FLOOR_NANOS =
            (long) INTERNAL_PER_DISPATCH * INTERNAL_SPIN_MICROS * 1000L;

    /**
     * Minimum elapsed nanoseconds per {@link App#handle} call.
     *
     * <p>Covers both {@code dispatch} calls plus the outer sleep, verifying folded
     * time propagates into outer total time.
     */
    public static final long OUTER_FLOOR_NANOS =
            (long) DISPATCH_PER_OUTER * DISPATCH_FLOOR_NANOS + OUTER_SLEEP_MICROS * 1000L;

    private static long sink;

    private CompactFoldDemo() {
    }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < OUTER_CALLS; i++) {
            App.handle(i);
        }
        System.out.println("Done: outer=" + OUTER_CALLS + ", dispatch=" + DISPATCH_CALLS
                + ", callback=" + CALLBACK_CALLS + ", internal=" + INTERNAL_CALLS
                + " (folded)");
        System.out.println("Accumulator=" + sink);
    }

    /** Expanded tier: outer application code. */
    public static final class App {

        private App() {
        }

        /** Outer entry point: invokes framework dispatch calls, then sleeps for a deterministic floor. */
        public static void handle(int round) throws InterruptedException {
            for (int i = 0; i < DISPATCH_PER_OUTER; i++) {
                Framework.dispatch(round + i);
            }
            Thread.sleep(0, OUTER_SLEEP_MICROS * 1000);
        }
    }

    /**
     * Compact tier: framework facade.
     *
     * <p>Invoked from expanded code, so every call enters a compact region and
     * appears as a distinct Call Tree node.
     */
    public static final class Framework {

        private Framework() {
        }

        /** First facade method: calls framework internals, then invokes an application callback. */
        public static void dispatch(int seed) {
            for (int i = 0; i < INTERNAL_PER_DISPATCH; i++) {
                Internal.step(seed + i);
            }
            Callback.onEvent(seed);
        }

        /**
         * Second facade method, called only from the expanded application callback.
         *
         * <p>Verifies that re-entering a compact region after expanding creates a
         * fresh boundary node rather than collapsing into {@code dispatch}.
         */
        public static void helper(int seed) {
            Internal.step(seed);
        }
    }

    /**
     * Compact tier: framework internals.
     *
     * <p>Called only from within compact code, so it must never appear in the
     * Call Tree; its elapsed time must roll up into the compact entry node.
     */
    public static final class Internal {

        private Internal() {
        }

        /** First internal layer. */
        public static void step(int seed) {
            deeper(seed);
        }

        /** Second internal layer: busy-spins to establish a deterministic duration floor. */
        public static void deeper(int seed) {
            long until = System.nanoTime() + INTERNAL_SPIN_MICROS * 1000L;
            long acc = seed;
            while (System.nanoTime() < until) {
                acc = acc * 31 + 7;
            }
            sink += acc;
        }
    }

    /**
     * Expanded tier: application callback invoked from inside the compact region.
     *
     * <p>Must re-expand in the Call Tree so application code remains visible to users.
     */
    public static final class Callback {

        private Callback() {
        }

        public static void onEvent(int seed) {
            Framework.helper(seed);
        }
    }
}
