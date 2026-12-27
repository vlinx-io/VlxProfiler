package io.vlinx.profiler.engine.diagnosis;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link Diagnostics} aggregation and {@link DiagnosisOptions} threshold configuration.
 *
 * <p>Determinism is critical: running twice on the same snapshot must preserve group ordering and
 * conclusion indices so bookmarked URLs always resolve to the same item.
 */
class DiagnosticsTest {

    private static final long SECOND = 1_000_000_000L;

    private final DiagnosisFixture fixture = new DiagnosisFixture();

    private DiagnosisContext contextWithLocks() {
        return fixture.lockContext(
                DiagnosisFixture.blockedLocks(
                        DiagnosisFixture.repeatedBlocks(100, 20 * 1_000_000L, 0, 0x99L, 4)),
                fixture.classes("com/demo/Cache"),
                fixture.threads("worker-0", "worker-1", "worker-2", "worker-3"),
                10 * SECOND, DiagnosisOptions.defaults());
    }

    @Test
    void missingHeapDataReportsExplicitUnavailabilityInsteadOfZeroConclusions() {
        Diagnostics diagnostics = new Diagnostics(contextWithLocks())
                .heapUnavailable("No heap data in this snapshot. Re-record with heap=true.");
        DiagnosisReport leaks = diagnostics.report(Diagnostics.LEAK_ID);
        assertNotNull(leaks, "Leak Suspects group must remain present in the report list");
        assertFalse(leaks.available(), "Unavailable group must set available=false");
        assertTrue(leaks.unavailableReason().contains("heap=true"),
                "Reason must tell the user which option enables heap capture: "
                        + leaks.unavailableReason());
        assertEquals(0, leaks.count());
    }

    @Test
    void repeatedRunsProduceIdenticalOrderingAndReferences() {
        Diagnostics first = new Diagnostics(contextWithLocks()).heapUnavailable("no heap");
        Diagnostics second = new Diagnostics(contextWithLocks()).heapUnavailable("no heap");
        List<DiagnosisReport> a = first.runAll();
        List<DiagnosisReport> b = second.runAll();
        assertEquals(a.size(), b.size());
        for (int i = 0; i < a.size(); i++) {
            assertEquals(a.get(i).id(), b.get(i).id(), "Group order changed at index " + i);
            assertEquals(a.get(i).count(), b.get(i).count(),
                    "Conclusion count changed for " + a.get(i).id());
            for (int k = 0; k < a.get(i).count(); k++) {
                assertEquals(a.get(i).conclusions().get(k).ref(),
                        b.get(i).conclusions().get(k).ref(), "Conclusion reference changed");
                assertEquals(a.get(i).conclusions().get(k).title(),
                        b.get(i).conclusions().get(k).title());
            }
        }
    }

    @Test
    void fourTimelineAnalyzersPlusLeakSuspectsYieldFiveGroupsInFixedOrder() {
        Diagnostics diagnostics = new Diagnostics(contextWithLocks()).heapUnavailable("no heap");
        List<DiagnosisReport> reports = diagnostics.runAll();
        assertEquals(5, reports.size(), "Four timeline analyzers plus Leak Suspects");
        assertEquals(List.of(LockContentionDiagnosis.ID, GcPressureDiagnosis.ID,
                        NPlusOneDiagnosis.ID, ThreadPoolStarvationDiagnosis.ID,
                        Diagnostics.LEAK_ID),
                reports.stream().map(DiagnosisReport::id).toList(),
                "Group ordering must remain fixed regardless of data");
    }

    @Test
    void resolvesConclusionReferencesAndExplainsMalformedOnes() {
        Diagnostics diagnostics = new Diagnostics(contextWithLocks()).heapUnavailable("no heap");
        Conclusion c = diagnostics.conclusionOf(LockContentionDiagnosis.ID + "/0");
        assertEquals(0, c.index());
        assertEquals(LockContentionDiagnosis.ID, c.diagnosisId());

        // Error messages must pinpoint which segment of the URL reference is invalid
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> diagnostics.conclusionOf("no-such-group/0"))
                .getMessage().contains("Unknown diagnosis group"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> diagnostics.conclusionOf(LockContentionDiagnosis.ID + "/9"))
                .getMessage().contains("has only"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> diagnostics.conclusionOf("missing-slash"))
                .getMessage().contains("group/index"));
    }

    @Test
    void countsTotalConclusionsAndUnavailableGroupsAccurately() {
        Diagnostics diagnostics = new Diagnostics(contextWithLocks()).heapUnavailable("no heap");
        assertEquals(1, diagnostics.totalConclusions(), "Only lock contention has events");
        assertEquals(4, diagnostics.unavailableCount(),
                "GC, N+1, thread pool starvation, and leak suspects all lack data");
    }

    @Test
    void everyThresholdDocumentsProvenanceAndLabel() {
        for (DiagnosisOptions.Threshold t : DiagnosisOptions.defaults().thresholds()) {
            assertFalse(t.basis().isBlank(), t.key() + " is missing default provenance");
            assertFalse(t.label().isBlank(), t.key() + " is missing threshold description");
            assertTrue(t.key().contains("."), t.key() + " should carry a group prefix");
        }
    }

    @Test
    void unknownThresholdKeyFailsImmediatelyWithAvailableKeys() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> options.with("gc.maxPause", 0.1));
        assertTrue(e.getMessage().contains("gc.maxPauseShare"),
                "Exception message must list valid keys: " + e.getMessage());
    }

    @Test
    void rejectsNaNAndInfiniteThresholdValues() {
        // Double.parseDouble("NaN") succeeds and would otherwise bypass Math.min/Math.max clamping
        DiagnosisOptions options = DiagnosisOptions.defaults();
        for (String value : new String[]{"NaN", "Infinity", "-Infinity"}) {
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> options.withAll("lock.minEvents=" + value))
                    .getMessage().contains("finite number"), value + " must be rejected");
        }
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> options.with("gc.maxPauseShare", Double.NaN))
                .getMessage().contains("finite number"));
    }

    @Test
    void overridesMultipleThresholdsAtOnce() {
        DiagnosisOptions changed = DiagnosisOptions.defaults()
                .withAll("gc.maxPauseShare=0.03, nplusone.minRepeats=8");
        assertEquals(0.03, changed.gcMaxPauseShare(), 1e-9);
        assertEquals(8, changed.nPlusOneMinRepeats());
        // Unmodified thresholds retain their defaults
        assertEquals(DiagnosisOptions.DEFAULT_LOCK_MIN_EVENTS, changed.lockMinEvents());

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> DiagnosisOptions.defaults().withAll("gc.maxPauseShare"))
                .getMessage().contains("key=value"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> DiagnosisOptions.defaults().withAll("gc.maxPauseShare=high"))
                .getMessage().contains("not a number"));
    }
}
