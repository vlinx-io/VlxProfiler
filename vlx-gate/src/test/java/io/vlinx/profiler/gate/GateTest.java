package io.vlinx.profiler.gate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests from two snapshot files to a pass/fail {@link GateReport}.
 *
 * <p>Verifies metric extraction and target matching across Hot Spots, Probes, and Telemetries;
 * threshold boundary logic itself is covered in {@link GateJudgeTest}.
 */
class GateTest {

    @TempDir
    Path tempDir;

    private static GateRule method(String name, String metric, Double drift) {
        GateRule rule = new GateRule();
        rule.setMethod(name);
        rule.setMetric(metric);
        rule.setDriftPercent(drift);
        return rule;
    }

    @Test
    void blocksThreefoldMethodSlowdown() throws IOException {
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 60, 10, 100L << 20);

        GateSpec spec = new GateSpec()
                .addRule(method(SnapshotFixture.HOT_METHOD, "self", 50.0));
        GateReport report = Gate.run(baseline, current, spec);

        assertFalse(report.passed());
        assertEquals(1, report.blockingCount());
        Finding f = report.findings().get(0);
        assertEquals(Finding.Verdict.FAIL, f.verdict());
        assertEquals(200 * SnapshotFixture.MS, f.baseline(), "20 samples at 10 ms each");
        assertEquals(600 * SnapshotFixture.MS, f.current(), "60 samples at 10 ms each");
        assertEquals(200.0, f.driftPercent(), 0.001);
        assertFalse(report.instrumentMode(), "Both snapshots were captured in sampling mode");
    }

    @Test
    void passesWhenMetricsDoNotRegress() throws IOException {
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 20, 10, 100L << 20);

        GateReport report = Gate.run(baseline, current, new GateSpec()
                .addRule(method(SnapshotFixture.HOT_METHOD, "self", 50.0)));
        assertTrue(report.passed(), report.toText());
        assertEquals(0.0, report.findings().get(0).driftPercent(), 0.001);
    }

    @Test
    void matchesMethodNamesWithOrWithoutParenthesesAndWildcards() throws IOException {
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 20, 10, 100L << 20);

        GateReport withParens = Gate.run(baseline, current, new GateSpec()
                .addRule(method(SnapshotFixture.HOT_METHOD + "()", "self", 50.0)));
        assertEquals(Finding.Verdict.PASS, withParens.findings().get(0).verdict());

        GateReport wildcard = Gate.run(baseline, current, new GateSpec()
                .addRule(method("com.example.*", "self", 50.0)));
        assertEquals(Finding.Verdict.PASS, wildcard.findings().get(0).verdict());
    }

    @Test
    void returnsUndecidedWhenTargetMethodIsMissing() throws IOException {
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 20, 10, 100L << 20);

        GateReport report = Gate.run(baseline, current, new GateSpec()
                .addRule(method("com.example.PriceEngine.notThere", "self", 50.0)));
        assertEquals(Finding.Verdict.UNDECIDED, report.findings().get(0).verdict());
        assertFalse(report.passed(), "Undecided findings must block the build rather than pass");
    }

    @Test
    void rejectsWildcardWithTotalTime() throws IOException {
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 20, 10, 100L << 20);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Gate.run(baseline, current, new GateSpec()
                        .addRule(method("com.example.*", "total", 50.0))));
        assertTrue(e.getMessage().contains("double counting"), e.getMessage());
    }

    @Test
    void evaluatesProbeCountAndAverageTimeIndependently() throws IOException {
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        // Same SQL executed 3x as often with identical per-call latency (classic N+1 query pattern).
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 20, 30, 100L << 20);

        GateRule count = new GateRule();
        count.setProbe(SnapshotFixture.SQL);
        count.setMetric("count");
        count.setDriftPercent(20.0);

        GateRule avg = new GateRule();
        avg.setProbe(SnapshotFixture.SQL);
        avg.setMetric("avg");
        avg.setDriftPercent(20.0);

        GateReport report = Gate.run(baseline, current,
                new GateSpec().rules(List.of(count, avg)));
        assertEquals(Finding.Verdict.FAIL, report.findings().get(0).verdict(), "Event count tripled");
        assertEquals(10, report.findings().get(0).baseline());
        assertEquals(30, report.findings().get(0).current());
        assertEquals(Finding.Verdict.PASS, report.findings().get(1).verdict(), "Average time per event did not change");
    }

    @Test
    void formatsTelemetryBytesAndRecognizesChannelDisplayName() throws IOException {
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 20, 10, 400L << 20);

        GateRule rule = new GateRule();
        rule.setTelemetry("heap-used");
        rule.setDriftPercent(50.0);
        rule.setNote("Rapid heap growth usually indicates retained objects that were not released");

        GateReport report = Gate.run(baseline, current, new GateSpec().addRule(rule));
        Finding f = report.findings().get(0);
        assertEquals(Finding.Verdict.FAIL, f.verdict());
        assertEquals(Finding.Unit.BYTES, f.unit());
        assertTrue(f.message().contains("100.0 MB"), f.message());
        assertTrue(f.message().contains("400.0 MB"), f.message());
        assertTrue(report.toText().contains("Rapid heap growth"), "Rule note should be included in the text report");

        GateRule displayName = new GateRule();
        displayName.setTelemetry("Heap Used");
        displayName.setDriftPercent(50.0);
        assertEquals(Finding.Verdict.FAIL,
                Gate.run(baseline, current, new GateSpec().addRule(displayName))
                        .findings().get(0).verdict());
    }

    @Test
    void rejectsUnknownTelemetryChannel() throws IOException {
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 20, 10, 100L << 20);

        GateRule rule = new GateRule();
        rule.setTelemetry("heap_used");
        rule.setDriftPercent(50.0);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Gate.run(baseline, current, new GateSpec().addRule(rule)));
        assertTrue(e.getMessage().contains("Unknown telemetry channel"), e.getMessage());
    }

    @Test
    void instrumentSnapshotsReportExactInvocationCounts() throws IOException {
        Path baseline = SnapshotFixture.writeInstrumentSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 1000, 200 * SnapshotFixture.MS);
        Path current = SnapshotFixture.writeInstrumentSnapshot(
                tempDir.resolve("current.vlxsnap"), 1000, 600 * SnapshotFixture.MS);

        GateReport report = Gate.run(baseline, current, new GateSpec()
                .addRule(method(SnapshotFixture.HOT_METHOD, "self", 50.0))
                .addRule(method(SnapshotFixture.HOT_METHOD, "count", 50.0)));

        assertTrue(report.instrumentMode());
        assertEquals("self time", report.findings().get(0).metricName());
        assertEquals(Finding.Verdict.FAIL, report.findings().get(0).verdict());
        assertEquals(200 * SnapshotFixture.MS, report.findings().get(0).baseline());
        assertEquals(600 * SnapshotFixture.MS, report.findings().get(0).current());

        assertEquals("invocation count", report.findings().get(1).metricName(),
                "Instrumented counts are exact and must be distinguished from sample counts");
        assertEquals(Finding.Verdict.PASS, report.findings().get(1).verdict());
        assertEquals(1000, report.findings().get(1).current());
    }

    @Test
    void refusesToCompareMismatchedCaptureModes() throws IOException {
        Path sample = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        Path instrument = SnapshotFixture.writeInstrumentSnapshot(
                tempDir.resolve("current.vlxsnap"), 1000, 200 * SnapshotFixture.MS);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> Gate.run(sample, instrument, new GateSpec()
                        .addRule(method(SnapshotFixture.HOT_METHOD, "self", 50.0))));
        assertTrue(e.getMessage().contains("cannot be compared"), e.getMessage());
    }

    @Test
    void explainsHowToEnableProbesWhenNoProbeEventsWereCaptured() throws IOException {
        // Indistinguishable from "this SQL query did not run" on the judge side, so the
        // extraction layer must provide a specific diagnostic hint about enabling probes.
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 0, 100L << 20);
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 20, 0, 100L << 20);

        GateRule rule = new GateRule();
        rule.setProbe(SnapshotFixture.SQL);
        rule.setDriftPercent(20.0);

        Finding f = Gate.run(baseline, current, new GateSpec().addRule(rule)).findings().get(0);
        assertEquals(Finding.Verdict.UNDECIDED, f.verdict());
        assertTrue(f.message().contains("probes"), f.message());
    }

    @Test
    void explainsMissingTelemetryChannelWhenNotCaptured() throws IOException {
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 20, 10, 100L << 20);

        GateRule rule = new GateRule();
        rule.setTelemetry("threads");
        rule.setDriftPercent(20.0);

        Finding f = Gate.run(baseline, current, new GateSpec().addRule(rule)).findings().get(0);
        assertEquals(Finding.Verdict.UNDECIDED, f.verdict());
        assertTrue(f.message().contains("telemetry"), f.message());
    }

    @Test
    void jsonReportIncludesAllFourComparisonNumbers() throws IOException {
        Path baseline = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("baseline.vlxsnap"), 20, 10, 100L << 20);
        Path current = SnapshotFixture.writeSampleSnapshot(
                tempDir.resolve("current.vlxsnap"), 60, 10, 100L << 20);

        GateReport report = Gate.run(baseline, current, new GateSpec()
                .addRule(method(SnapshotFixture.HOT_METHOD, "self", 50.0)));
        String json = report.toJson();
        assertTrue(json.contains("\"passed\": false"), json);
        assertTrue(json.contains("\"verdict\": \"fail\""), json);
        assertTrue(json.contains("\"baseline\": 200000000"), json);
        assertTrue(json.contains("\"current\": 600000000"), json);
        assertTrue(json.contains("\"driftPercent\": 200.0000"), json);
        assertTrue(json.contains("\"driftLimitPercent\": 50.0000"), json);
        assertTrue(json.contains("\"mode\": \"sample\""), json);
    }
}
