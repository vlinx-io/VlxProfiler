package io.vlinx.profiler.engine.diagnosis;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Boundary tests for {@link GcPressureDiagnosis}.
 *
 * <p>Each of the three criteria is verified on both sides of its threshold in isolation so that
 * triggering one rule (e.g. pause share) does not accidentally fire another (e.g. Full GC count).
 */
class GcPressureDiagnosisTest {

    private static final long SECOND = 1_000_000_000L;
    private static final long DURATION = 100 * SECOND;

    private final DiagnosisFixture fixture = new DiagnosisFixture();
    private final GcPressureDiagnosis diagnosis = new GcPressureDiagnosis();

    /** Generates {@code count} equal-duration young GCs reclaiming most of the heap. */
    private static List<DiagnosisFixture.Gc> youngGcs(int count, long pauseNanos) {
        List<DiagnosisFixture.Gc> events = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            events.add(new DiagnosisFixture.Gc(i * SECOND, pauseNanos, "G1 Young Generation",
                    "G1 Evacuation Pause", 100_000_000L, 20_000_000L, false));
        }
        return events;
    }

    private DiagnosisContext context(List<DiagnosisFixture.Gc> events, DiagnosisOptions options) {
        return fixture.gcContext(fixture.gc(events), DURATION, options);
    }

    private List<Conclusion> run(List<DiagnosisFixture.Gc> events, DiagnosisOptions options) {
        return diagnosis.run(context(events, options));
    }

    private static Conclusion find(List<Conclusion> all, String titlePart) {
        return all.stream().filter(c -> c.title().contains(titlePart)).findFirst().orElse(null);
    }

    @Test
    void pauseShareReportsJustAtOrAboveThresholdAndNotBelow() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        // 7.7% of 100 s is 7.7 s; split across 200 collections (~38.5 ms each) so individual pauses stay below 200 ms
        int count = 200;
        long over = (long) (DURATION * options.gcMaxPauseShare()) / count + 1;
        List<Conclusion> hit = run(youngGcs(count, over), options);
        assertEquals(1, hit.size(), "Total pause exceeding 7.7% should report pause-share conclusion only");
        assertTrue(hit.get(0).title().contains("GC pauses accounted for"), hit.get(0).title());

        long under = (long) (DURATION * options.gcMaxPauseShare()) / count - 1;
        assertTrue(run(youngGcs(count, under), options).isEmpty(),
                "Pause share just below 7.7% should report nothing");
    }

    @Test
    void singlePauseOverTwoHundredMillisReportsIndependently() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        // Keep total pause tiny (1 collection) so only the single-pause rule triggers
        List<DiagnosisFixture.Gc> one = List.of(new DiagnosisFixture.Gc(
                SECOND, options.gcMaxSinglePauseNanos(), "G1 Young Generation",
                "G1 Evacuation Pause", 100_000_000L, 20_000_000L, false));
        List<Conclusion> out = run(one, options);
        assertEquals(1, out.size(), "Should report only the single-pause conclusion");
        assertTrue(out.get(0).title().contains("Longest single GC pause was"), out.get(0).title());
        assertEquals(Confidence.HIGH, out.get(0).confidence(),
                "Max pause is read directly from exact events and should have HIGH confidence");

        List<DiagnosisFixture.Gc> justUnder = List.of(new DiagnosisFixture.Gc(
                SECOND, options.gcMaxSinglePauseNanos() - 1, "G1 Young Generation",
                "G1 Evacuation Pause", 100_000_000L, 20_000_000L, false));
        assertTrue(run(justUnder, options).isEmpty(), "1 ns below threshold must not trigger");
    }

    @Test
    void fullGcCountReportsAtThresholdAndNotOneBelow() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        assertTrue(run(fullGcs(options.gcMinFullCount() - 1, 50_000_000L, 0.9), options).isEmpty(),
                "2 Full GCs is below the default threshold of 3");

        List<Conclusion> out = run(fullGcs(options.gcMinFullCount(), 50_000_000L, 0.9), options);
        assertEquals(1, out.size(), "Reaching 3 Full GCs must report");
        assertTrue(out.get(0).title().contains("Full GC occurred 3 times"), out.get(0).title());
    }

    @Test
    void lowReclaimFullGcsHighlightNearExhaustedHeap() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        // Each Full GC reclaims only 2%, well below the 10% threshold
        Conclusion stuck = find(run(fullGcs(5, 10_000_000L, 0.02), options), "Full GC");
        assertTrue(stuck.title().contains("heap appears nearly exhausted"),
                "Low-reclaim Full GCs must warn about heap exhaustion: " + stuck.title());

        // Reclaiming 90% is effective reclamation
        Conclusion healthy = find(run(fullGcs(5, 10_000_000L, 0.9), options), "Full GC");
        assertFalse(healthy.title().contains("heap appears nearly exhausted"),
                "High-reclaim Full GCs must not claim heap exhaustion: " + healthy.title());
    }

    /** Generates {@code count} Full GCs reclaiming {@code reclaimShare} of pre-GC heap bytes. */
    private static List<DiagnosisFixture.Gc> fullGcs(int count, long pauseNanos,
                                                     double reclaimShare) {
        List<DiagnosisFixture.Gc> events = new ArrayList<>(count);
        long before = 1_000_000_000L;
        for (int i = 0; i < count; i++) {
            long after = (long) (before * (1 - reclaimShare));
            events.add(new DiagnosisFixture.Gc(i * SECOND, pauseNanos, "G1 Old Generation",
                    "System.gc()", before, after, true));
        }
        return events;
    }

    @Test
    void sparseGcEventsLowerConfidenceToLow() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        // 3 collections of 5 s each -> 15% pause share, well above threshold, but only 3 events
        Conclusion c = find(run(youngGcs(3, 5 * SECOND), options), "GC pauses accounted for");
        assertEquals(Confidence.LOW, c.confidence(), "Pause share from only 3 GCs should have LOW confidence");
        assertTrue(c.confidenceReason().contains("variance"), c.confidenceReason());

        Conclusion many = find(run(youngGcs(options.gcMinEvents(), 3 * SECOND), options),
                "GC pauses accounted for");
        assertEquals(Confidence.MEDIUM, many.confidence(), "Reaching 5 events raises confidence to MEDIUM");
    }

    @Test
    void basisCitesThresholdProvenanceAndOptionKey() {
        Conclusion c = find(run(youngGcs(20, SECOND), DiagnosisOptions.defaults()),
                "GC pauses accounted for");
        assertTrue(c.basis().contains("GCTimeRatio"),
                "Basis must cite HotSpot GCTimeRatio: " + c.basis());
        assertTrue(c.basis().contains("gc.maxPauseShare"),
                "Basis must include configuration key: " + c.basis());
    }

    @Test
    void zeroGcEventsNeverSuggestNonexistentAgentFlag() {
        // Regression guard: native agent has no gc=true option (options.cpp rejects unknown keys
        // and aborts startup), and JVMTI GC callbacks are always enabled unconditionally in vlx_agent.cpp.
        DiagnosisContext context = context(List.of(), DiagnosisOptions.defaults());
        String reason = diagnosis.unavailableReason(context);
        assertFalse(reason.contains("gc=true"),
                "Agent has no gc option; passing gc=true prevents JVM startup: " + reason);
        assertTrue(reason.contains("always enabled"),
                "Reason must explain that GC callbacks are always enabled: " + reason);
    }

    @Test
    void thresholdCanBeOverridden() {
        List<DiagnosisFixture.Gc> events = youngGcs(20, 100_000_000L);   // 2 s total -> 2%
        assertTrue(run(events, DiagnosisOptions.defaults()).isEmpty(), "2% is below default 7.7%");
        DiagnosisOptions strict = DiagnosisOptions.defaults().with("gc.maxPauseShare", 0.01);
        assertEquals(1, run(events, strict).size(), "Lowering threshold to 1% must report");
    }
}
