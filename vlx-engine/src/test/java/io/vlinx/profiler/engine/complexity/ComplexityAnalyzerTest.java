package io.vlinx.profiler.engine.complexity;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static io.vlinx.profiler.engine.complexity.ComplexityAnalyzer.*;

class ComplexityAnalyzerTest {
    @Test void sixModelsRecoverKnownParameters() {
        for (Model model : Model.values()) {
            List<Sample> samples = new ArrayList<>();
            for (int n = 1; n <= 30; n++) samples.add(new Sample(n, 20 + 7 * model.feature(n), 3, false));
            Fit fit = analyze(samples, 1, false).models().stream().filter(f -> f.model().equals(model.id())).findFirst().orElseThrow();
            assertTrue(fit.fitted(), model.id());
            if (model == Model.CONSTANT) {
                assertEquals(27, fit.interceptNanos(), 1e-8);
                assertNull(fit.rSquared());
                assertEquals("CONSTANT_RESPONSE", fit.reason());
            } else {
                assertEquals(20, fit.interceptNanos(), 1e-7, model.id());
                assertEquals(7, fit.coefficient(), 1e-8, model.id());
                assertEquals(1, fit.rSquared(), 1e-12);
                assertTrue(fit.rmseNanos() < 1e-7);
            }
        }
    }
    @Test void weightedBucketsAndFittingEqualExpandedSamples() {
        List<Sample> compressed = List.of(new Sample(2, 10, 3, false), new Sample(3, 20, 2, false), new Sample(8, 40, 4, false));
        List<Sample> expanded = new ArrayList<>();
        for (Sample s : compressed) for (int i = 0; i < s.weight(); i++) expanded.add(new Sample(s.n(), s.durationNanos(), 1, false));
        Result a = analyze(compressed, 5, false), b = analyze(expanded, 5, false);
        assertEquals(9, a.sampleCount());
        assertEquals(3, a.distinctNCount());
        assertEquals(5, a.buckets().get(0).count());
        assertEquals(14, a.buckets().get(0).meanNanos(), 1e-12);
        assertEquals(Math.sqrt(24), a.buckets().get(0).standardDeviationNanos(), 1e-12);
        for (int i = 0; i < a.models().size(); i++) {
            assertEquals(b.models().get(i).coefficient(), a.models().get(i).coefficient(), 1e-10);
            assertEquals(b.models().get(i).rSquared(), a.models().get(i).rSquared(), 1e-10);
            assertEquals(b.models().get(i).residualSumSquares(), a.models().get(i).residualSumSquares(), 1e-9);
        }
        assertEquals(a.models(), analyze(compressed, 1, false).models(), "Display bucketWidth must not change per-sample curve fitting");
    }
    @Test void degenerateInputsHaveReasonsAndNeverFabricatePerfectFit() {
        assertEquals("INSUFFICIENT_SAMPLES", analyze(List.of(), 1, false).reason());
        assertEquals("INSUFFICIENT_SAMPLES", analyze(List.of(new Sample(1, 2, 1, false)), 1, false).reason());
        Result same = analyze(List.of(new Sample(4, 10, 2, false), new Sample(4, 20, 2, false)), 1, false);
        assertEquals("ALL_N_EQUAL", same.reason());
        assertEquals(0, same.models().get(0).rSquared(), 1e-12);
        assertEquals("ALL_N_EQUAL", same.models().get(1).reason());
        Result zero = analyze(List.of(new Sample(1, 0, 2, false), new Sample(2, 0, 2, false)), 1, false);
        assertEquals("ALL_ZERO_DURATION", zero.reason());
        for (Fit fit : zero.models()) { assertNull(fit.rSquared()); assertFalse(fit.fitted()); }
    }
    @Test void rejectsInvalidSamplesAndExcludesExceptionsByDefault() {
        Result result = analyze(List.of(new Sample(-1, 1, 1, false), new Sample(1, Double.NaN, 1, false),
                new Sample(1, Double.POSITIVE_INFINITY, 1, false), new Sample(1, -1, 1, false),
                new Sample(1, 1, 0, false), new Sample(1, 1, 3, true), new Sample(2, 4, 3, false)), 1, false);
        assertEquals(5, result.rejectedSamples()); assertEquals(3, result.excludedExceptional()); assertEquals(3, result.sampleCount());
        assertEquals(6, analyze(List.of(new Sample(1, 2, 3, true), new Sample(2, 4, 3, false)), 1, true).sampleCount());
    }
    @Test void domainPrecisionAndCapacityAreExplicit() {
        Result domain = analyze(List.of(new Sample(0, 3, 3, false), new Sample(1, 5, 3, false)), 1, false);
        assertEquals("OUTSIDE_MODEL_DOMAIN", domain.models().get(1).reason());
        Result precision = analyze(List.of(new Sample(Long.MAX_VALUE - 1, 3, 3, false), new Sample(Long.MAX_VALUE, 5, 3, false)), Long.MAX_VALUE, false);
        assertEquals("DEGENERATE_FEATURE", precision.models().get(2).reason());
        assertEquals(Long.MAX_VALUE, precision.buckets().get(1).upperN());
        List<Sample> many = new ArrayList<>();
        for (int n = 0; n <= MAX_BUCKETS; n++) many.add(new Sample(n, n, 1, false));
        assertThrows(IllegalArgumentException.class, () -> analyze(many, 1, false));
        assertEquals(2049, analyze(many, 2, false).buckets().size());
    }
    @Test void machineOutputPreservesInt64AndExplicitNullMetrics() {
        Result result = analyze(List.of(new Sample(Long.MAX_VALUE - 1, 3, 3, false), new Sample(Long.MAX_VALUE, 5, 3, false)), Long.MAX_VALUE, false);
        String json = ComplexityJson.encode(ComplexityJson.analysis(result));
        assertTrue(json.contains("\"maxN\":\"9223372036854775807\""));
        assertTrue(json.contains("\"rSquared\":null"));
        assertFalse(json.contains("NaN")); assertFalse(json.contains("Infinity"));
        assertEquals("{\"x\":\"a\\\"b\\\\c\\u000a\"}", ComplexityJson.encode(ComplexityJson.object("x", "a\"b\\c\n")));
        assertThrows(IllegalArgumentException.class, () -> ComplexityJson.encode(Double.NaN));
    }
    @Test void largeDurationsAndWeightsRemainFiniteOrAreRejected() {
        Result result = analyze(List.of(new Sample(1, Long.MAX_VALUE, 100000, false),
                new Sample(2, Long.MAX_VALUE / 2.0, 200000, false), new Sample(3, Double.MAX_VALUE, 1, false)), 1, false);
        assertEquals(1, result.rejectedSamples());
        assertFalse(ComplexityJson.encode(ComplexityJson.analysis(result)).contains("Infinity"));
        assertThrows(ArithmeticException.class, () -> analyze(List.of(new Sample(1, 1, Long.MAX_VALUE, false), new Sample(2, 2, 1, false)), 1, false));
    }
}
