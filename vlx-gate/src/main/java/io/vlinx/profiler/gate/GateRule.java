package io.vlinx.profiler.gate;

import java.util.Locale;

/**
 * A single regression gate rule specifying what metric to watch, how much percentage drift above
 * the baseline is allowed, and an optional absolute upper limit.
 *
 * <p>Each target field corresponds to one data category in a snapshot:
 * <ul>
 *   <li>{@code method} - a method in Hot Spots (estimated time in sampling mode, exact invocation
 *       counts and timings in instrumentation mode).</li>
 *   <li>{@code probe} - a probe payload string, such as a normalized SQL template.</li>
 *   <li>{@code telemetry} - a telemetry channel, such as {@code heap-used}.</li>
 * </ul>
 *
 * <p>Exactly one of the three target fields must be set; setting zero or more than one fails
 * immediately rather than guessing.
 *
 * <p>Shared by Maven XML configuration and the Gradle DSL, so fields use plain {@code String} and
 * {@code Double} properties with centralized parsing and validation here.
 */
public final class GateRule {

    /** Snapshot data category targeted by the rule. */
    public enum Kind {
        HOTSPOT, PROBE, TELEMETRY
    }

    /** Specific quantity within the target category to evaluate. */
    public enum Metric {
        /** Self time spent directly inside the method. */
        SELF_TIME,
        /** Total time including callees (or total duration across matching probe events). */
        TOTAL_TIME,
        /** Count: invocations in instrumentation mode, samples in sampling mode, or events for probes. */
        COUNT,
        /** Average time per event (total time divided by count); supported only for probe rules. */
        AVG_TIME,
        /** Scalar summary reduced from a telemetry series according to {@code measure}. */
        VALUE
    }

    private String method;
    private String probe;
    private String telemetry;
    private String metric;
    private String measure;
    private Double driftPercent;
    private String max;
    private String note;

    public GateRule() {
    }

    public void setMethod(String value) {
        this.method = value;
    }

    public void setProbe(String value) {
        this.probe = value;
    }

    public void setTelemetry(String value) {
        this.telemetry = value;
    }

    public void setMetric(String value) {
        this.metric = value;
    }

    public void setMeasure(String value) {
        this.measure = value;
    }

    public void setDriftPercent(Double value) {
        this.driftPercent = value;
    }

    public void setMax(String value) {
        this.max = value;
    }

    public void setNote(String value) {
        this.note = value;
    }

    public String method() {
        return method;
    }

    public String probe() {
        return probe;
    }

    public String telemetry() {
        return telemetry;
    }

    public Double driftPercent() {
        return driftPercent;
    }

    public String note() {
        return note;
    }

    /** Determines the rule category; fails if zero or more than one target field is set. */
    public Kind kind() {
        int written = (isSet(method) ? 1 : 0) + (isSet(probe) ? 1 : 0) + (isSet(telemetry) ? 1 : 0);
        if (written == 0) {
            throw new IllegalArgumentException(
                    "Rule does not specify a target; set one of method, probe, or telemetry");
        }
        if (written > 1) {
            throw new IllegalArgumentException(
                    "Rule sets more than one of method, probe, and telemetry; target is ambiguous");
        }
        if (isSet(method)) {
            return Kind.HOTSPOT;
        }
        return isSet(probe) ? Kind.PROBE : Kind.TELEMETRY;
    }

    /** Target identifier displayed in reports. */
    public String target() {
        return switch (kind()) {
            case HOTSPOT -> method.trim();
            case PROBE -> probe.trim();
            case TELEMETRY -> telemetry.trim();
        };
    }

    /** Resolves the metric to evaluate, defaulting to {@link Metric#TOTAL_TIME} for methods/probes and {@link Metric#VALUE} for telemetries. */
    public Metric metric() {
        Kind kind = kind();
        if (!isSet(metric)) {
            return kind == Kind.TELEMETRY ? Metric.VALUE : Metric.TOTAL_TIME;
        }
        String m = metric.trim().toLowerCase(Locale.ROOT);
        Metric parsed = switch (m) {
            case "self", "self-time" -> Metric.SELF_TIME;
            case "total", "total-time" -> Metric.TOTAL_TIME;
            case "count" -> Metric.COUNT;
            case "avg", "avg-time" -> Metric.AVG_TIME;
            case "value" -> Metric.VALUE;
            default -> throw new IllegalArgumentException(
                    "Unknown metric: " + metric + " (expected self, total, count, avg, or value)");
        };
        checkMetricFits(kind, parsed);
        return parsed;
    }

    private static void checkMetricFits(Kind kind, Metric metric) {
        boolean fits = switch (kind) {
            case HOTSPOT -> metric == Metric.SELF_TIME || metric == Metric.TOTAL_TIME
                    || metric == Metric.COUNT;
            case PROBE -> metric == Metric.TOTAL_TIME || metric == Metric.COUNT
                    || metric == Metric.AVG_TIME;
            case TELEMETRY -> metric == Metric.VALUE;
        };
        if (!fits) {
            throw new IllegalArgumentException(
                    "Metric " + metric + " is not supported for " + kind + " rules");
        }
    }

    /** Telemetry reduction measure, defaulting to {@code last} (the final sample in the capture). */
    public String measure() {
        return isSet(measure) ? measure.trim().toLowerCase(Locale.ROOT) : "last";
    }

    /**
     * Parses the optional absolute upper limit, or returns {@code null} if unset.
     *
     * <p>Syntax follows the metric's unit: durations accept e.g. {@code 500ms}, counts require an
     * integer, and telemetries accept byte units (e.g. {@code 512MB}) or plain numbers.
     */
    public Long absoluteLimit() {
        if (!isSet(max)) {
            return null;
        }
        return switch (metric()) {
            case COUNT -> {
                try {
                    yield Long.parseLong(max.trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Count limit must be an integer, got: " + max);
                }
            }
            case VALUE -> Amounts.parseBytesOrNumber(max);
            default -> Amounts.parseNanos(max);
        };
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
