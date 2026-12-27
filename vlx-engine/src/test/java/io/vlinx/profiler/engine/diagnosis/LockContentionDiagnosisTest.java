package io.vlinx.profiler.engine.diagnosis;

import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.ThreadTable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Boundary tests for {@link LockContentionDiagnosis}.
 *
 * <p>Each test constructs synthetic inputs immediately above and below the active thresholds to
 * verify exact boundary behavior; live-agent coverage runs in integration tests.
 */
class LockContentionDiagnosisTest {

    private static final long SECOND = 1_000_000_000L;
    /** 10-second recording window -> 5% blocked-share threshold equals 500 ms. */
    private static final long DURATION = 10 * SECOND;

    private final DiagnosisFixture fixture = new DiagnosisFixture();
    private final LockContentionDiagnosis diagnosis = new LockContentionDiagnosis();

    private DiagnosisContext context(List<DiagnosisFixture.LockEvent> events,
                                     DiagnosisOptions options) {
        return context(DiagnosisFixture.blockedLocks(events), options);
    }

    private DiagnosisContext context(DiagnosisContext.Locks locks, DiagnosisOptions options) {
        ClassTable classes = fixture.classes("com/demo/Cache", "com/demo/Registry");
        ThreadTable threads = fixture.threads("worker-0", "worker-1", "worker-2", "worker-3");
        return fixture.lockContext(locks, classes, threads, DURATION, options);
    }

    @Test
    void blockedTimeReportsJustAboveThresholdAndNotBelow() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        long threshold = (long) (DURATION * options.lockMinBlockedShare());   // 500 ms

        // 30 events summing to just over 500 ms
        long each = threshold / 30 + 1;
        List<DiagnosisFixture.LockEvent> over =
                DiagnosisFixture.repeatedBlocks(30, each, 0, 0x1111L, 4);
        assertEquals(1, diagnosis.run(context(over, options)).size(),
                "Cumulative blocked time exceeding 5% must report one conclusion");

        // 30 events summing to just under 500 ms
        long under = threshold / 30 - 1;
        List<DiagnosisFixture.LockEvent> below =
                DiagnosisFixture.repeatedBlocks(30, under, 0, 0x1111L, 4);
        assertTrue(diagnosis.run(context(below, options)).isEmpty(),
                "Blocked time just below 5% must not report");
    }

    @Test
    void suppressesConclusionWhenEventCountIsBelowFloor() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        // 19 events of 1 s each (19 s total, far above 5%), but 1 event short of the 20-event minimum
        List<DiagnosisFixture.LockEvent> few =
                DiagnosisFixture.repeatedBlocks(options.lockMinEvents() - 1, SECOND, 0, 0x22L, 4);
        assertTrue(diagnosis.run(context(few, options)).isEmpty(),
                "19 events is below the 20-event minimum floor");

        List<DiagnosisFixture.LockEvent> enough =
                DiagnosisFixture.repeatedBlocks(options.lockMinEvents(), SECOND, 0, 0x22L, 4);
        assertEquals(1, diagnosis.run(context(enough, options)).size(), "20 events must report");
    }

    @Test
    void voluntaryWaitEventsDoNotCountAsContention() {
        // Voluntary Object.wait() parks (e.g. idle queue consumers) are not lock contention.
        List<DiagnosisFixture.LockEvent> events =
                DiagnosisFixture.repeatedBlocks(200, SECOND, 0, 0x33L, 4);
        assertEquals(1, diagnosis.run(context(DiagnosisFixture.blockedLocks(events),
                DiagnosisOptions.defaults())).size(), "Blocked events must report");

        DiagnosisContext waited = context(DiagnosisFixture.waitedLocks(events),
                DiagnosisOptions.defaults());
        assertTrue(diagnosis.run(waited).isEmpty(),
                "Object.wait() events must never be reported as contention");
    }

    @Test
    void distinctMonitorsReportSeparatelyOrderedByImpact() {
        List<DiagnosisFixture.LockEvent> events = new ArrayList<>();
        events.addAll(DiagnosisFixture.repeatedBlocks(50, 40_000_000L, 0, 0xAAAAL, 4));
        events.addAll(DiagnosisFixture.repeatedBlocks(50, 30_000_000L, 1, 0xBBBBL, 4));
        List<Conclusion> out = diagnosis.run(context(events, DiagnosisOptions.defaults()));
        assertEquals(2, out.size(), "Two distinct monitor identities must report separately");
        assertTrue(out.get(0).impact() > out.get(1).impact(), "Higher blocked time must sort first");
        assertTrue(out.get(0).title().contains("com.demo.Cache"), "First item must be Cache");
    }

    @Test
    void mixedEventsWithAndWithoutIdentityNeverMergeAcrossClasses() {
        // A single snapshot can contain both events with monitor identity and events with identity == 0
        // from different classes. Events without identity must fall back to per-class grouping rather
        // than merging under key 0.
        List<DiagnosisFixture.LockEvent> events = new ArrayList<>();
        events.addAll(DiagnosisFixture.repeatedBlocks(40, 20_000_000L, 0, 0xC0FFEEL, 4));
        events.addAll(DiagnosisFixture.repeatedBlocks(40, 20_000_000L, 0, 0, 4));
        events.addAll(DiagnosisFixture.repeatedBlocks(40, 20_000_000L, 1, 0, 4));

        List<Conclusion> out = diagnosis.run(context(events, DiagnosisOptions.defaults()));
        assertEquals(3, out.size(), "Three groups: identified monitor plus per-class aggregates for two classes");
        long registry = out.stream().filter(c -> c.title().contains("com.demo.Registry")).count();
        assertEquals(1, registry, "Second class must form its own group rather than merging into Cache");
        assertTrue(out.stream().anyMatch(c -> c.title().contains("@c0ffee")),
                "Identified monitor must display its hex identity: " + out.stream().map(Conclusion::title).toList());
        assertTrue(out.stream().anyMatch(c -> c.detail().contains("Monitor identity was not recorded")),
                "Class-level aggregate groups must state that instances were aggregated");
    }

    @Test
    void missingDurationsMarkDiagnosisUnavailable() {
        List<DiagnosisFixture.LockEvent> events =
                DiagnosisFixture.repeatedBlocks(500, 0, 0, 0x44L, 4);
        DiagnosisContext context = context(events, DiagnosisOptions.defaults());
        String reason = diagnosis.unavailableReason(context);
        assertFalse(reason.isEmpty(), "Zero-duration events must mark diagnosis unavailable");
        assertTrue(reason.contains("duration"), "Reason must mention missing duration: " + reason);
    }

    @Test
    void zeroMonitorEventsExplainLocksOption() {
        DiagnosisContext context = context(DiagnosisFixture.emptyLocks(),
                DiagnosisOptions.defaults());
        String reason = diagnosis.unavailableReason(context);
        assertTrue(reason.contains("locks=true"),
                "Reason must specify locks=true recording option: " + reason);
    }

    @Test
    void thresholdCanBeOverridden() {
        List<DiagnosisFixture.LockEvent> events =
                DiagnosisFixture.repeatedBlocks(50, 2_000_000L, 0, 0x55L, 4);   // 100 ms total -> 1%
        assertTrue(diagnosis.run(context(events, DiagnosisOptions.defaults())).isEmpty(),
                "1% is below default 5%");
        DiagnosisOptions loose = DiagnosisOptions.defaults().with("lock.minBlockedShare", 0.005);
        assertEquals(1, diagnosis.run(context(events, loose)).size(),
                "Lowering threshold to 0.5% must report");
    }

    @Test
    void conclusionCarriesVerifiableEvidence() {
        List<DiagnosisFixture.LockEvent> events =
                DiagnosisFixture.repeatedBlocks(100, 20_000_000L, 0, 0x66L, 4);
        Conclusion c = diagnosis.run(context(events, DiagnosisOptions.defaults())).get(0);
        assertTrue(hasEvidence(c, "Monitor"), "Must identify monitor");
        assertTrue(hasEvidence(c, "Blocked Events"), "Must report blocked event count");
        assertTrue(hasEvidence(c, "Total Blocked Time"), "Must report total blocked time");
        assertTrue(hasEvidence(c, "Blocked Threads"), "Must list blocked threads");
        assertTrue(c.basis().contains("lock.minBlockedShare"),
                "Basis must cite threshold key: " + c.basis());
        assertEquals(Conclusion.ImpactUnit.NANOS, c.impactUnit(), "Lock impact unit is NANOS");
    }

    @Test
    void confidenceIncreasesWithSampleCount() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        Conclusion few = diagnosis.run(context(
                DiagnosisFixture.repeatedBlocks(25, 40_000_000L, 0, 0x77L, 4), options)).get(0);
        assertEquals(Confidence.LOW, few.confidence(), "Sample count barely above floor should be LOW");

        Conclusion many = diagnosis.run(context(
                DiagnosisFixture.repeatedBlocks(options.highConfidenceSamples(),
                        10_000_000L, 0, 0x77L, 4), options)).get(0);
        assertEquals(Confidence.HIGH, many.confidence(), "200+ samples should be HIGH confidence");
        assertFalse(many.confidenceReason().isEmpty(), "Confidence level must include an explanation");
    }

    private static boolean hasEvidence(Conclusion c, String label) {
        return c.evidence().stream().anyMatch(e -> e.label().equals(label));
    }
}
