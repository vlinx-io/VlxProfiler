package io.vlinx.profiler.gate;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Boundary tests for all three layers of {@link GateJudge}.
 *
 * <p>Covers edge cases such as zero baselines, metrics present in only one snapshot, and exact
 * threshold ties without the overhead of writing synthetic snapshot files.
 */
class GateJudgeTest {

    private static final long MS = 1_000_000L;

    private static GateRule rule(Double drift, String max) {
        GateRule rule = new GateRule();
        rule.setMethod("com.example.PriceEngine.revalue");
        rule.setDriftPercent(drift);
        rule.setMax(max);
        return rule;
    }

    private static GateJudge.Measurement measured(long baseline, long current) {
        return new GateJudge.Measurement("com.example.PriceEngine.revalue", "total time",
                Finding.Unit.NANOS, true, true, baseline, current);
    }

    @Test
    void passesWhenDriftIsWithinAllowedLimit() {
        Finding f = GateJudge.judge(rule(50.0, null), measured(200 * MS, 220 * MS), null);
        assertEquals(Finding.Verdict.PASS, f.verdict());
        assertEquals(10.0, f.driftPercent(), 0.001);
        assertTrue(f.message().contains("baseline 200.0 ms"), f.message());
        assertTrue(f.message().contains("current 220.0 ms"), f.message());
        assertTrue(f.message().contains("+10.0%"), f.message());
        assertTrue(f.message().contains("50.0%"), "Threshold must be included in message: " + f.message());
    }

    @Test
    void failsWhenDriftExceedsLimitAndReportsAllFourNumbers() {
        Finding f = GateJudge.judge(rule(50.0, null), measured(200 * MS, 600 * MS), null);
        assertEquals(Finding.Verdict.FAIL, f.verdict());
        assertEquals(200.0, f.driftPercent(), 0.001);
        assertTrue(f.message().contains("baseline 200.0 ms"), f.message());
        assertTrue(f.message().contains("current 600.0 ms"), f.message());
        assertTrue(f.message().contains("+200.0%"), f.message());
        assertTrue(f.message().contains("exceeds allowed 50.0%"), f.message());
    }

    @Test
    void fasterExecutionIsNeverRegression() {
        Finding f = GateJudge.judge(rule(10.0, null), measured(200 * MS, 100 * MS), null);
        assertEquals(Finding.Verdict.PASS, f.verdict());
        assertEquals(-50.0, f.driftPercent(), 0.001);
    }

    @Test
    void exactThresholdBoundaryPasses() {
        // Checks strict exceedance (>), not (>=), so limits set equal to an observed value do not
        // fail spuriously when the measurement lands right on the boundary.
        Finding f = GateJudge.judge(rule(50.0, null), measured(200 * MS, 300 * MS), null);
        assertEquals(Finding.Verdict.PASS, f.verdict());
        assertEquals(50.0, f.driftPercent(), 0.001);
    }

    @Test
    void ruleDriftOverridesGlobalDefault() {
        Finding tight = GateJudge.judge(rule(5.0, null), measured(100 * MS, 110 * MS), 500.0);
        assertEquals(Finding.Verdict.FAIL, tight.verdict());

        Finding loose = GateJudge.judge(rule(null, null), measured(100 * MS, 110 * MS), 500.0);
        assertEquals(Finding.Verdict.PASS, loose.verdict());
        assertEquals(500.0, loose.driftLimit());
    }

    @Test
    void evaluatesAbsoluteLimitBeforeBaselineComparison() {
        Finding f = GateJudge.judge(rule(1000.0, "500ms"), measured(400 * MS, 600 * MS), null);
        assertEquals(Finding.Verdict.FAIL, f.verdict());
        assertTrue(f.message().contains("exceeding max limit 500.0 ms"), f.message());
    }

    @Test
    void maxOnlyRuleSkipsBaselineCheck() {
        Finding f = GateJudge.judge(rule(null, "500ms"),
                new GateJudge.Measurement("com.example.PriceEngine.revalue", "total time",
                        Finding.Unit.NANOS, false, true, 0, 100 * MS),
                null);
        assertEquals(Finding.Verdict.PASS, f.verdict());
        assertTrue(f.message().contains("baseline not compared"), f.message());
    }

    @Test
    void missingTargetInCurrentSnapshotIsUndecidedAndBlocking() {
        Finding f = GateJudge.judge(rule(50.0, null),
                new GateJudge.Measurement("com.example.PriceEngine.revalue", "total time",
                        Finding.Unit.NANOS, true, false, 200 * MS, 0),
                null);
        assertEquals(Finding.Verdict.UNDECIDED, f.verdict());
        assertTrue(f.blocking(), "Undecided findings must block the build");
        assertTrue(f.message().contains("not found in the current snapshot"), f.message());
    }

    @Test
    void missingTargetInBaselineSnapshotIsUndecided() {
        Finding f = GateJudge.judge(rule(50.0, null),
                new GateJudge.Measurement("com.example.PriceEngine.revalue", "total time",
                        Finding.Unit.NANOS, false, true, 0, 200 * MS),
                null);
        assertEquals(Finding.Verdict.UNDECIDED, f.verdict());
        assertTrue(f.message().contains("not found in the baseline snapshot"), f.message());
    }

    @Test
    void zeroBaselineCannotComputePercentageDrift() {
        Finding f = GateJudge.judge(rule(50.0, null), measured(0, 200 * MS), null);
        assertEquals(Finding.Verdict.UNDECIDED, f.verdict());
        assertTrue(f.message().contains("division by zero"), f.message());

        Finding both = GateJudge.judge(rule(50.0, null), measured(0, 0), null);
        assertEquals(Finding.Verdict.PASS, both.verdict(), "Zero in both baseline and current means no change");
    }

    @Test
    void rejectsRuleWithNeitherDriftNorMax() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> GateJudge.judge(rule(null, null), measured(100, 100), null));
        assertTrue(e.getMessage().contains("driftPercent"), e.getMessage());
        assertTrue(e.getMessage().contains("several builds"),
                "Should explain how to calibrate the threshold: " + e.getMessage());
    }

    @Test
    void formatsCountsAsIntegersRatherThanDuration() {
        GateRule rule = rule(10.0, null);
        rule.setMetric("count");
        Finding f = GateJudge.judge(rule,
                new GateJudge.Measurement("com.example.PriceEngine.revalue", "invocation count",
                        Finding.Unit.COUNT, true, true, 1000, 3000),
                null);
        assertEquals(Finding.Verdict.FAIL, f.verdict());
        assertTrue(f.message().contains("1,000"), f.message());
        assertTrue(f.message().contains("3,000"), f.message());
    }
}
