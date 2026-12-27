package io.vlinx.profiler.engine.complexity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;

/** Shared complexity JSON serializer for the REST API and offline CLI. All int64 values are encoded as decimal strings. */
public final class ComplexityJson {
    private ComplexityJson() { }

    public static Map<String, Object> catalog() {
        List<Map<String, Object>> models = new ArrayList<>();
        for (var m : ComplexityAnalyzer.Model.values()) {
            models.add(object("id", m.id(), "basis", m.basis(), "minimumN", m.minimumN(),
                    "formula", "durationNanos = interceptNanos + coefficient * basis(n)",
                    "interceptUnit", "ns", "coefficientUnit", "ns / (" + m.basis() + ")",
                    "parameterDomain", "finite real numbers"));
        }
        return object("schemaVersion", 1, "models", models, "defaultBucketWidth", 1L,
                "defaultIncludeExceptional", false, "maxBuckets", ComplexityAnalyzer.MAX_BUCKETS,
                "minimumSamples", ComplexityAnalyzer.MIN_SAMPLES,
                "selectionRule", "highest weighted R²; exact ties use catalog order",
                "rSquaredExplanation", "1 - SSE/SST; typically 0 for a constant baseline and null for a constant response; negative values indicate worse fit than the mean baseline and are not clamped.",
                "durationUnit", "ns", "scaleUnit", "non-negative integer", "integerEncoding", "decimal string",
                "warning", ComplexityAnalyzer.WARNING);
    }

    public static Map<String, Object> analysis(ComplexityAnalyzer.Result result) {
        List<Map<String, Object>> buckets = new ArrayList<>(), fits = new ArrayList<>();
        for (var b : result.buckets()) {
            buckets.add(object("lowerN", b.lowerN(), "upperN", b.upperN(), "minN", b.minN(), "maxN", b.maxN(),
                    "count", b.count(), "meanNanos", b.meanNanos(), "standardDeviationNanos", b.standardDeviationNanos(),
                    "minNanos", b.minNanos(), "maxNanos", b.maxNanos()));
        }
        for (var f : result.models()) {
            fits.add(object("model", f.model(), "status", f.status(), "reason", f.reason(),
                    "interceptNanos", f.interceptNanos(), "coefficient", f.coefficient(),
                    "coefficientUnit", f.coefficientUnit(), "rSquared", f.rSquared(), "rmseNanos", f.rmseNanos(),
                    "residualSumSquares", f.residualSumSquares(), "residualUnit", "ns²",
                    "sampleCount", f.sampleCount(), "distinctNCount", f.distinctNCount(), "minN", f.minN(), "maxN", f.maxN()));
        }
        return object("status", result.status(), "reason", result.reason(), "sampleCount", result.sampleCount(),
                "excludedExceptional", result.excludedExceptional(), "rejectedSamples", result.rejectedSamples(),
                "distinctNCount", result.distinctNCount(), "minN", result.minN(), "maxN", result.maxN(),
                "bucketWidth", result.bucketWidth(), "buckets", buckets, "models", fits,
                "selectedModel", result.selectedModel(), "warning", ComplexityAnalyzer.WARNING);
    }

    public static Map<String, Object> object(Object... fields) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < fields.length; i += 2) result.put((String) fields[i], fields[i + 1]);
        return result;
    }

    public static String encode(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value);
        return out.toString();
    }

    private static void write(StringBuilder out, Object value) {
        if (value == null) { out.append("null"); return; }
        if (value instanceof String || value instanceof Long) { quote(out, value.toString()); return; }
        if (value instanceof Double d && !Double.isFinite(d)) throw new IllegalArgumentException("Complexity output contains non-finite numeric value");
        if (value instanceof Number || value instanceof Boolean) { out.append(value); return; }
        if (value instanceof Map<?, ?> map) {
            out.append('{'); boolean first = true;
            for (var entry : map.entrySet()) {
                if (!first) out.append(','); first = false;
                quote(out, (String) entry.getKey()); out.append(':'); write(out, entry.getValue());
            }
            out.append('}'); return;
        }
        if (value instanceof List<?> list) {
            out.append('['); boolean first = true;
            for (Object item : list) { if (!first) out.append(','); first = false; write(out, item); }
            out.append(']'); return;
        }
        throw new IllegalArgumentException("Unsupported complexity output field type");
    }

    private static void quote(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 32) out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            else out.append(c);
        }
        out.append('"');
    }
}
