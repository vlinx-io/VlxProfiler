package io.vlinx.profiler.server.api;

import io.vlinx.profiler.server.json.JsonWriter;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link SamplingQuality} metadata parsing and coverage calculation.
 *
 * <p>Verifies in particular that absent fields (common in older snapshots or when specific
 * counters are disabled) neither crash nor fabricate a {@code 0%} coverage value.
 */
class SamplingQualityTest {

    private static Map<String, String> meta(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static String json(SamplingQuality q) {
        JsonWriter w = new JsonWriter();
        q.writeJson(w);
        return w.toString();
    }

    @Test
    void legacySnapshotWithoutSamplingKeysReportsUnrecorded() {
        SamplingQuality q = SamplingQuality.of(meta("jvm.version", "21.0.10"));

        assertFalse(q.recorded());
        assertTrue(Double.isNaN(q.coverage()));

        String s = json(q);
        assertTrue(s.contains("\"recorded\":false"), s);
        // Omit unknown coverage completely rather than emitting 0.
        assertFalse(s.contains("\"coverage\""), s);
        assertFalse(s.contains("NaN"), s);
    }

    @Test
    void usesPrecomputedCoverageFromMetadataWhenPresent() {
        SamplingQuality q = SamplingQuality.of(meta(
                "sampling.coverage", "0.9612",
                "sampling.coverageRaw", "0.4820",
                "sampling.safepointBias", "none"));

        assertEquals(0.9612, q.coverage(), 1e-9);
        assertEquals("none", q.safepointBias());
        String s = json(q);
        assertTrue(s.contains("\"coverageRaw\":0.482"), s);
    }

    @Test
    void computesCoverageFromCountersWhenPrecomputedRatioIsAbsent() {
        // 1000 signals received: 200 without thread identity, 500 on non-Java threads (code -3).
        // Denominator = 1000 - 200 - 500 = 300; 240 recorded samples -> coverage 0.8.
        SamplingQuality q = SamplingQuality.of(meta(
                "sampling.signalsReceived", "1000",
                "sampling.samplesRecorded", "240",
                "sampling.noThreadIdentity", "200",
                "sampling.traceFailedByCode", "-3:500,-5:60"));

        assertEquals(0.8, q.coverage(), 1e-9);
        // Raw ratio is 240/1000 = 0.24; ensure effective and raw ratios stay distinct.
        assertTrue(json(q).contains("\"coverageRaw\":0.24"), json(q));
    }

    @Test
    void excludesAllThreeNonJavaErrorCodesFromDenominatorWhileRetainingJavaLostSamples() {
        // 1000 signals: 100 without thread identity; 400 non-Java signals across codes 0 (150),
        // -3 (150), and -4 (100); plus 100 code -5 failures while running Java code (true sample loss).
        // Denominator = 1000 - 100 - 400 = 500; 400 recorded samples -> coverage 0.8.
        SamplingQuality q = SamplingQuality.of(meta(
                "sampling.signalsReceived", "1000",
                "sampling.samplesRecorded", "400",
                "sampling.noThreadIdentity", "100",
                "sampling.traceFailedByCode", "0:150,-3:150,-4:100,-5:100"));

        assertEquals(0.8, q.coverage(), 1e-9);
        // Excluding only -3 would yield 400/750 = 0.5333.
        assertNotEquals(0.5333, q.coverage(), 1e-3);
    }

    @Test
    void sortsCategorizedCountsDescendingAndTranslatesErrorCodes() {
        SamplingQuality q = SamplingQuality.of(meta(
                "sampling.traceFailedByCode", "-1:12,-3:281, -6:40 ",
                "sampling.backtraceGuardedByReason", "stackOutOfBounds:2,misalignedFrame:9"));

        String s = json(q);
        int first = s.indexOf("\"code\":-3");
        int second = s.indexOf("\"code\":-6");
        int third = s.indexOf("\"code\":-1");
        assertTrue(first >= 0 && first < second && second < third, s);
        assertTrue(s.contains("Thread not in Java, unknown state"), s);
        // Agent-defined guard reasons are passed through verbatim and sorted by count descending.
        int guardFirst = s.indexOf("misalignedFrame");
        int guardSecond = s.indexOf("stackOutOfBounds");
        assertTrue(guardFirst >= 0 && guardFirst < guardSecond, s);
    }

    @Test
    void malformedValuesAreTreatedAsAbsent() {
        SamplingQuality q = SamplingQuality.of(meta(
                "sampling.coverage", "not_a_number",
                "sampling.signalsReceived", "-5",
                "sampling.samplesRecorded", "",
                "sampling.safepointBias", "maybe",
                "sampling.traceFailedByCode", "bad,:,-3:,x:3"));

        assertFalse(q.recorded());
        assertEquals(null, q.safepointBias());
        String s = json(q);
        assertFalse(s.contains("\"signalsReceived\""), s);
        assertTrue(s.contains("\"traceFailedByCode\":[]"), s);
    }

    @Test
    void outOfRangeCoverageIsClampedToUnitInterval() {
        SamplingQuality q = SamplingQuality.of(meta("sampling.coverage", "1.7"));
        assertEquals(1.0, q.coverage(), 1e-9);

        SamplingQuality low = SamplingQuality.of(meta("sampling.coverage", "-0.3"));
        assertEquals(0.0, low.coverage(), 1e-9);
        assertTrue(low.recorded());
    }

    @Test
    void jvmtiSamplerReportsSafepointBias() {
        SamplingQuality q = SamplingQuality.of(meta(
                "sampler.kind", "jvmti",
                "sampling.safepointBias", "possible",
                "sampling.signalsReceived", "600",
                "sampling.samplesRecorded", "600"));

        assertEquals("possible", q.safepointBias());
        assertEquals(1.0, q.coverage(), 1e-9);
        assertTrue(json(q).contains("\"sampler\":\"jvmti\""), json(q));
    }
}
