package io.vlinx.profiler.gate;

import java.util.Locale;

/**
 * Evaluates a single {@link GateRule} against two measured values without reading snapshots.
 *
 * <p>Keeping evaluation separate from snapshot extraction lets unit tests cover all boundary
 * conditions (zero baseline, target present on only one side, exact threshold boundary) without
 * writing synthetic snapshots for every case.
 *
 * <p>Evaluation follows the same three-layer order as {@code check_thresholds} in
 * {@code vlx-bench/driver/run_bench.py}:
 *
 * <ol>
 *   <li><b>Data validity.</b> If the target is missing from either the current or baseline
 *       snapshot, the verdict is {@link Finding.Verdict#UNDECIDED}, which blocks the build.</li>
 *   <li><b>Absolute limit ({@code max}).</b> Guards against unacceptable absolute cost; skipped
 *       when unset.</li>
 *   <li><b>Drift relative to baseline ({@code driftPercent}).</b> Guards against gradual
 *       regressions; fails when percentage growth exceeds the allowed margin.</li>
 * </ol>
 *
 * <p>Only increases fail; faster runs or lower usage never count as regressions.
 *
 * <p>Unlike the benchmark suite — which runs multiple iterations per cell and checks the lower
 * bound of a 95% bootstrap confidence interval — a build plugin evaluates a single snapshot from
 * one test run using point estimates. Configure {@code driftPercent} with sufficient noise
 * headroom by running several unchanged builds and choosing a margin well above the observed drift.
 */
public final class GateJudge {

    private GateJudge() {
    }

    /**
     * Pair of baseline and current measurements extracted for one rule.
     *
     * @param inBaseline  whether the metric was present in the baseline snapshot; cannot be
     *                    inferred from {@code baseline == 0} because zero-duration methods exist
     * @param missingHint optional capture-side diagnostic hint when the metric is missing (e.g.
     *                    distinguishing "probes were not enabled" from "this SQL did not run"),
     *                    or {@code null}
     */
    public record Measurement(String target, String metricName, Finding.Unit unit,
                              boolean inBaseline, boolean inCurrent,
                              long baseline, long current, String missingHint) {

        public Measurement(String target, String metricName, Finding.Unit unit,
                           boolean inBaseline, boolean inCurrent, long baseline, long current) {
            this(target, metricName, unit, inBaseline, inCurrent, baseline, current, null);
        }
    }

    /**
     * Evaluates one rule against its measurement.
     *
     * @param defaultDrift fallback drift percentage when the rule itself omits {@code driftPercent},
     *                     or {@code null}
     */
    public static Finding judge(GateRule rule, Measurement m, Double defaultDrift) {
        Long max = rule.absoluteLimit();
        Double drift = rule.driftPercent() != null ? rule.driftPercent() : defaultDrift;
        if (max == null && drift == null) {
            throw new IllegalArgumentException("Rule for " + rule.target()
                    + " specifies neither driftPercent nor max, so nothing can be evaluated. "
                    + "To choose driftPercent, run several builds without code changes, observe the maximum natural drift, and pick a larger margin.");
        }

        // Layer 1: presence in the current snapshot
        if (!m.inCurrent()) {
            return new Finding(m.target(), m.metricName(), Finding.Verdict.UNDECIDED,
                    m.baseline(), 0, Double.NaN, drift, max, m.unit(),
                    m.target() + " was not found in the current snapshot; verdict is undecided (treated as failure). "
                            + (m.missingHint() != null ? m.missingHint()
                                    : "The target may have been renamed, or this code path was not executed during the run."),
                    rule.note());
        }

        // Layer 2: absolute upper limit
        if (max != null && m.current() > max) {
            return new Finding(m.target(), m.metricName(), Finding.Verdict.FAIL,
                    m.baseline(), m.current(), driftOf(m), drift, max, m.unit(),
                    String.format(Locale.ROOT, "%s [%s] is %s, exceeding max limit %s",
                            m.target(), m.metricName(), m.unit().format(m.current()),
                            m.unit().format(max)),
                    rule.note());
        }

        // Rules with only an absolute limit stop here without touching the baseline
        if (drift == null) {
            return new Finding(m.target(), m.metricName(), Finding.Verdict.PASS,
                    m.baseline(), m.current(), driftOf(m), null, max, m.unit(),
                    String.format(Locale.ROOT,
                            "%s [%s] is %s, within max limit %s (no driftPercent configured; baseline not compared)",
                            m.target(), m.metricName(), m.unit().format(m.current()),
                            m.unit().format(max)),
                    rule.note());
        }

        // Layer 3: relative drift against baseline
        if (!m.inBaseline()) {
            return new Finding(m.target(), m.metricName(), Finding.Verdict.UNDECIDED,
                    0, m.current(), Double.NaN, drift, max, m.unit(),
                    m.target() + " was not found in the baseline snapshot; drift cannot be computed (treated as failure). "
                            + "Record a baseline snapshot from a clean build that covers this target first.",
                    rule.note());
        }
        if (m.baseline() == 0) {
            if (m.current() == 0) {
                return new Finding(m.target(), m.metricName(), Finding.Verdict.PASS,
                        0, 0, 0, drift, max, m.unit(),
                        m.target() + " [" + m.metricName() + "] is 0 in both baseline and current (no change)",
                        rule.note());
            }
            return new Finding(m.target(), m.metricName(), Finding.Verdict.UNDECIDED,
                    0, m.current(), Double.NaN, drift, max, m.unit(),
                    String.format(Locale.ROOT,
                            "%s [%s] is 0 in baseline and %s in current; drift cannot be computed (division by zero, treated as failure). "
                                    + "Configure an absolute limit (max) or record a non-zero baseline.",
                            m.target(), m.metricName(), m.unit().format(m.current())),
                    rule.note());
        }

        double percent = driftOf(m);
        if (percent > drift) {
            return new Finding(m.target(), m.metricName(), Finding.Verdict.FAIL,
                    m.baseline(), m.current(), percent, drift, max, m.unit(),
                    String.format(Locale.ROOT,
                            "%s [%s]: baseline %s, current %s, drift %s exceeds allowed %.1f%%",
                            m.target(), m.metricName(), m.unit().format(m.baseline()),
                            m.unit().format(m.current()), Amounts.signedPercent(percent), drift),
                    rule.note());
        }
        return new Finding(m.target(), m.metricName(), Finding.Verdict.PASS,
                m.baseline(), m.current(), percent, drift, max, m.unit(),
                String.format(Locale.ROOT,
                        "%s [%s]: baseline %s, current %s, drift %s is within allowed %.1f%%",
                        m.target(), m.metricName(), m.unit().format(m.baseline()),
                        m.unit().format(m.current()), Amounts.signedPercent(percent), drift),
                rule.note());
    }

    private static double driftOf(Measurement m) {
        if (!m.inBaseline() || m.baseline() == 0) {
            return Double.NaN;
        }
        return (m.current() - m.baseline()) * 100.0 / m.baseline();
    }
}
