package io.vlinx.profiler.gate;

import java.util.Locale;

/**
 * Evaluation outcome of a single gate rule.
 *
 * <p>Records all four numbers together — baseline value, current value, percentage drift, and
 * configured threshold — so developers investigating a red CI build have full context without
 * having to open the raw snapshots manually.
 *
 * @param baseline      value in the baseline snapshot, in {@code unit}
 * @param current       value in the current snapshot, in {@code unit}
 * @param driftPercent  percentage change relative to baseline, or {@link Double#NaN} when undefined
 * @param driftLimit    allowed drift in percentage points, or {@code null} if drift was not checked
 * @param absoluteLimit configured absolute upper limit, or {@code null} if unset
 */
public record Finding(String target, String metricName, Verdict verdict,
                      long baseline, long current,
                      double driftPercent, Double driftLimit, Long absoluteLimit,
                      Unit unit, String message, String note) {

    /** Rule verdict. Undecided outcomes are kept distinct from {@link #PASS}. */
    public enum Verdict {
        /** Within configured threshold(s). */
        PASS,
        /** Exceeded configured threshold(s). */
        FAIL,
        /**
         * Could not be evaluated.
         *
         * <p>Blocks the build just like {@link #FAIL}, matching the first check in
         * {@code check_thresholds} from {@code vlx-bench/driver/run_bench.py}: passing when data
         * is missing or untrustworthy would leave the gate wide open while reporting green.
         */
        UNDECIDED
    }

    /** Measurement unit controlling how values are formatted in reports. */
    public enum Unit {
        NANOS, BYTES, COUNT;

        public String format(long value) {
            return switch (this) {
                case NANOS -> Amounts.humanNanos(value);
                case BYTES -> Amounts.humanBytes(value);
                case COUNT -> String.format(Locale.ROOT, "%,d", value);
            };
        }
    }

    /** Whether this finding blocks the build. */
    public boolean blocking() {
        return verdict != Verdict.PASS;
    }
}
