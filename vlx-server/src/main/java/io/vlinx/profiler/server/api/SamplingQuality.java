package io.vlinx.profiler.server.api;

import io.vlinx.profiler.server.json.JsonWriter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Sampling quality metrics for a snapshot: effective sampling coverage and breakdown of
 * dropped or unrecorded signals.
 *
 * <p>Parsed from the {@code sampling.*} keys in the {@code META} section (see section 3.1 of
 * {@code docs/snapshot-format.md}). Parses numeric counters, translates {@code AsyncGetCallTrace}
 * error codes into human-readable descriptions, and omits absent fields explicitly.
 *
 * <p><b>Absence is normal, not an error.</b> Older snapshots and disabled counters omit these keys.
 * Every field distinguishes "present" from "absent", and absent fields are omitted from JSON
 * rather than serialized as {@code 0} (which would misrepresent "not recorded" as "zero samples").
 */
public final class SamplingQuality {

    /** Coverage ratio below which the UI displays a low-coverage warning. */
    public static final double LOW_COVERAGE = 0.8;

    /** Sentinel indicating a counter is absent from snapshot metadata. */
    private static final long ABSENT = -1;

    private final String sampler;
    private final String safepointBias;
    private final double coverage;
    private final double coverageRaw;
    private final long signalsReceived;
    private final long samplesRecorded;
    private final long samplesDroppedBuffer;
    private final long noThreadIdentity;
    private final long traceFailed;
    private final long backtraceGuarded;
    private final List<CodeCount> traceFailedByCode;
    private final List<ReasonCount> backtraceGuardedByReason;

    /** Failure count for an {@code AsyncGetCallTrace} error code; {@code text} is null for unknown codes. */
    public record CodeCount(int code, long count, String text) {
    }

    /** Guarded unwind count by agent-defined reason string, passed through verbatim. */
    public record ReasonCount(String reason, long count) {
    }

    private SamplingQuality(String sampler, String safepointBias, double coverage, double coverageRaw,
                            long signalsReceived, long samplesRecorded, long samplesDroppedBuffer,
                            long noThreadIdentity, long traceFailed, long backtraceGuarded,
                            List<CodeCount> traceFailedByCode, List<ReasonCount> backtraceGuardedByReason) {
        this.sampler = sampler;
        this.safepointBias = safepointBias;
        this.coverage = coverage;
        this.coverageRaw = coverageRaw;
        this.signalsReceived = signalsReceived;
        this.samplesRecorded = samplesRecorded;
        this.samplesDroppedBuffer = samplesDroppedBuffer;
        this.noThreadIdentity = noThreadIdentity;
        this.traceFailed = traceFailed;
        this.backtraceGuarded = backtraceGuarded;
        this.traceFailedByCode = traceFailedByCode;
        this.backtraceGuardedByReason = backtraceGuardedByReason;
    }

    public static SamplingQuality of(Map<String, String> meta) {
        String sampler = trimmedOrNull(meta.get("sampler.kind"));
        String bias = normalizeBias(meta.get("sampling.safepointBias"));

        long signals = parseCount(meta.get("sampling.signalsReceived"));
        long recorded = parseCount(meta.get("sampling.samplesRecorded"));
        long dropped = parseCount(meta.get("sampling.samplesDroppedBuffer"));
        long noIdentity = parseCount(meta.get("sampling.noThreadIdentity"));
        long traceFailed = parseCount(meta.get("sampling.traceFailed"));
        long guarded = parseCount(meta.get("sampling.backtraceGuarded"));

        List<CodeCount> byCode = parseCodes(meta.get("sampling.traceFailedByCode"));
        List<ReasonCount> byReason = parseReasons(meta.get("sampling.backtraceGuardedByReason"));

        double coverageRaw = parseRatio(meta.get("sampling.coverageRaw"));
        if (Double.isNaN(coverageRaw) && signals > 0 && recorded >= 0) {
            coverageRaw = ratio(recorded, signals);
        }

        double coverage = parseRatio(meta.get("sampling.coverage"));
        if (Double.isNaN(coverage)) {
            coverage = computeCoverage(signals, recorded, noIdentity, byCode);
        }

        return new SamplingQuality(sampler, bias, coverage, coverageRaw,
                signals, recorded, dropped, noIdentity, traceFailed, guarded, byCode, byReason);
    }

    /**
     * Computes effective Java sampling coverage from raw counters when {@code sampling.coverage}
     * is omitted, following section 3.1 of {@code docs/snapshot-format.md}.
     *
     * <p>Excludes signals delivered to threads not running Java code (unattached native threads,
     * GC/JIT/VM threads without Java stacks): error codes {@code 0} (no Java stack),
     * {@code -3} (not in Java, unknown state), and {@code -4} (not in Java, non-walkable stack).
     * Codes {@code -5} and {@code -6} occur when a thread <b>is</b> executing Java code yet its
     * stack could not be unwound; those remain in the denominator as genuine lost samples.
     */
    private static double computeCoverage(long signals, long recorded, long noIdentity, List<CodeCount> byCode) {
        if (signals <= 0 || recorded < 0) {
            return Double.NaN;
        }
        long denominator = signals;
        if (noIdentity > 0) {
            denominator -= noIdentity;
        }
        for (CodeCount c : byCode) {
            if (c.code() == 0 || c.code() == -3 || c.code() == -4) {
                denominator -= c.count();
            }
        }
        if (denominator <= 0) {
            return Double.NaN;
        }
        return ratio(recorded, denominator);
    }

    /** Rounds computed ratios to 4 decimal places to match the precision written by the native agent. */
    private static double ratio(long numerator, long denominator) {
        double v = (double) numerator / (double) denominator;
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return Double.NaN;
        }
        return clamp(Math.round(v * 10000.0) / 10000.0);
    }

    /** Returns true if at least one sampling quality metric was recorded in snapshot metadata. */
    public boolean recorded() {
        return !Double.isNaN(coverage) || !Double.isNaN(coverageRaw) || safepointBias != null
                || signalsReceived >= 0 || samplesRecorded >= 0 || traceFailed >= 0
                || backtraceGuarded >= 0 || !traceFailedByCode.isEmpty() || !backtraceGuardedByReason.isEmpty();
    }

    public double coverage() {
        return coverage;
    }

    public String safepointBias() {
        return safepointBias;
    }

    public void writeJson(JsonWriter json) {
        json.beginObject();
        json.field("recorded", recorded());
        json.field("lowThreshold", LOW_COVERAGE);

        if (sampler != null) {
            json.field("sampler", sampler);
        }
        if (safepointBias != null) {
            json.field("safepointBias", safepointBias);
        }
        if (!Double.isNaN(coverage)) {
            json.field("coverage", coverage);
        }
        if (!Double.isNaN(coverageRaw)) {
            json.field("coverageRaw", coverageRaw);
        }

        json.name("counters").beginObject();
        counter(json, "signalsReceived", signalsReceived);
        counter(json, "samplesRecorded", samplesRecorded);
        counter(json, "samplesDroppedBuffer", samplesDroppedBuffer);
        counter(json, "noThreadIdentity", noThreadIdentity);
        counter(json, "traceFailed", traceFailed);
        counter(json, "backtraceGuarded", backtraceGuarded);
        json.endObject();

        json.name("traceFailedByCode").beginArray();
        for (CodeCount c : traceFailedByCode) {
            json.beginObject().field("code", c.code()).field("count", c.count());
            if (c.text() != null) {
                json.field("text", c.text());
            }
            json.endObject();
        }
        json.endArray();

        json.name("backtraceGuardedByReason").beginArray();
        for (ReasonCount r : backtraceGuardedByReason) {
            json.beginObject().field("reason", r.reason()).field("count", r.count()).endObject();
        }
        json.endArray();

        json.endObject();
    }

    private static void counter(JsonWriter json, String key, long value) {
        if (value >= 0) {
            json.field(key, value);
        }
    }

    // ---------------- Parsing ----------------

    private static String trimmedOrNull(String raw) {
        if (raw == null) {
            return null;
        }
        String v = raw.trim();
        return v.isEmpty() ? null : v;
    }

    /** Accepts only the documented bias values ("none" or "possible"), treating unknown values as absent. */
    private static String normalizeBias(String raw) {
        String v = trimmedOrNull(raw);
        if (v == null) {
            return null;
        }
        if (v.equals("none") || v.equals("possible")) {
            return v;
        }
        return null;
    }

    /** Parses a non-negative counter, returning {@link #ABSENT} when missing, malformed, or negative. */
    private static long parseCount(String raw) {
        String v = trimmedOrNull(raw);
        if (v == null) {
            return ABSENT;
        }
        try {
            long n = Long.parseLong(v);
            return n < 0 ? ABSENT : n;
        } catch (NumberFormatException e) {
            return ABSENT;
        }
    }

    /** Parses a ratio clamped to {@code [0, 1]}, returning {@code NaN} when absent or invalid. */
    private static double parseRatio(String raw) {
        String v = trimmedOrNull(raw);
        if (v == null) {
            return Double.NaN;
        }
        try {
            double d = Double.parseDouble(v);
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return Double.NaN;
            }
            return clamp(d);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private static double clamp(double v) {
        if (v < 0) {
            return 0;
        }
        return Math.min(v, 1);
    }

    /** Parses comma-separated {@code code:count} pairs (e.g. {@code -3:281,-1:12}), sorted by count descending. */
    private static List<CodeCount> parseCodes(String raw) {
        List<CodeCount> out = new ArrayList<>();
        for (String[] pair : splitPairs(raw)) {
            int code;
            try {
                code = Integer.parseInt(pair[0]);
            } catch (NumberFormatException e) {
                continue;
            }
            long count = parseCount(pair[1]);
            if (count <= 0) {
                continue;
            }
            out.add(new CodeCount(code, count, asgctErrorText(code)));
        }
        out.sort(Comparator.comparingLong(CodeCount::count).reversed());
        return out;
    }

    private static List<ReasonCount> parseReasons(String raw) {
        List<ReasonCount> out = new ArrayList<>();
        for (String[] pair : splitPairs(raw)) {
            long count = parseCount(pair[1]);
            if (count <= 0 || pair[0].isEmpty()) {
                continue;
            }
            out.add(new ReasonCount(pair[0], count));
        }
        out.sort(Comparator.comparingLong(ReasonCount::count).reversed());
        return out;
    }

    /**
     * Splits {@code key:value,key:value} into pairs using the last colon so reason identifiers
     * containing colons remain intact.
     */
    private static List<String[]> splitPairs(String raw) {
        List<String[]> out = new ArrayList<>();
        String v = trimmedOrNull(raw);
        if (v == null) {
            return out;
        }
        for (String item : v.split(",")) {
            String entry = item.trim();
            int colon = entry.lastIndexOf(':');
            if (colon <= 0 || colon == entry.length() - 1) {
                continue;
            }
            out.add(new String[]{entry.substring(0, colon).trim(), entry.substring(colon + 1).trim()});
        }
        return out;
    }

    /**
     * Human-readable description for a HotSpot {@code AsyncGetCallTrace} error code
     * ({@code ticks_*} enum in {@code forte.cpp}, matching {@code sampler_signal.cpp} in the agent).
     * Returns {@code null} for unrecognized codes so the UI displays the raw numeric code.
     */
    static String asgctErrorText(int code) {
        switch (code) {
            case 0:
                return "Thread has no Java stack";
            case -1:
                return "No agent subscribed to ClassLoad events";
            case -2:
                return "Thread is in GC";
            case -3:
                return "Thread not in Java, unknown state";
            case -4:
                return "Thread not in Java, non-walkable stack";
            case -5:
                return "Thread in Java, unknown state";
            case -6:
                return "Thread in Java, non-walkable stack";
            case -7:
                return "Thread in unsamplable transition state";
            case -8:
                return "Thread is exiting";
            case -9:
                return "Thread is deoptimizing";
            case -10:
                return "Thread is entering safepoint";
            default:
                return null;
        }
    }
}
