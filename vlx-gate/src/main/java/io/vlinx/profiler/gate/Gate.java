package io.vlinx.profiler.gate;

import io.vlinx.profiler.engine.CallTree;
import io.vlinx.profiler.engine.CallTreeOptions;
import io.vlinx.profiler.engine.HotSpot;
import io.vlinx.profiler.engine.HotSpotAnalyzer;
import io.vlinx.profiler.engine.InstrumentTree;
import io.vlinx.profiler.engine.ProbeComparator;
import io.vlinx.profiler.engine.ProbeHotSpots;
import io.vlinx.profiler.engine.SnapshotComparator;
import io.vlinx.profiler.engine.TelemetryComparator;
import io.vlinx.profiler.engine.TimeMetric;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.SnapshotReader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Evaluates a baseline snapshot and a current snapshot against a {@link GateSpec}.
 *
 * <p><b>Deltas are not computed here.</b> Method pairing, tree alignment, and probe payload
 * grouping all live in {@link SnapshotComparator}, {@link ProbeComparator}, and
 * {@link TelemetryComparator} — the exact same comparators used by {@code vlx compare} and the UI
 * comparison views. This class only extracts snapshot data, selects the target specified by each
 * rule, and delegates pass/fail evaluation to {@link GateJudge}, ensuring the build plugin never
 * disagrees with {@code vlx compare}.
 */
public final class Gate {

    /** Kebab-case keys for telemetry channels. Both these keys and {@link VlxFormat#telemetryChannelName(int)} display names are accepted. */
    private static final Map<String, Integer> TELEMETRY_KEYS = telemetryKeys();

    private Gate() {
    }

    /**
     * Runs all gate rules against two snapshots.
     *
     * @param baseline baseline snapshot path
     * @param current  snapshot captured by the current build
     */
    public static GateReport run(Path baseline, Path current, GateSpec spec) throws IOException {
        try (SnapshotReader before = SnapshotReader.open(baseline);
             SnapshotReader after = SnapshotReader.open(current)) {

            boolean beforeInstrument = isInstrument(before);
            boolean afterInstrument = isInstrument(after);
            if (beforeInstrument != afterInstrument) {
                throw new IllegalStateException(
                        "Snapshot capture modes do not match: baseline used "
                                + (beforeInstrument ? "instrumentation" : "sampling")
                                + ", while current used "
                                + (afterInstrument ? "instrumentation" : "sampling") + ". "
                                + "Instrumented counts are exact whereas sampled values are estimated, "
                                + "so the two cannot be compared. "
                                + "Align the capture mode or record a new baseline.");
            }

            Context ctx = new Context(before, after, beforeInstrument);
            List<Finding> findings = new ArrayList<>();
            for (GateRule rule : spec.rules()) {
                findings.add(GateJudge.judge(rule, measure(rule, ctx), spec.driftPercent()));
            }
            return new GateReport(findings, baseline.toString(), current.toString(),
                    beforeInstrument);
        }
    }

    /** Holds both open snapshots and lazily computed comparator outputs shared across rules. */
    private static final class Context {
        final SnapshotReader before;
        final SnapshotReader after;
        final boolean instrument;
        private List<SnapshotComparator.HotSpotDelta> hotspots;
        private List<ProbeComparator.GroupDelta> probes;
        private List<TelemetryComparator.ChannelComparison> telemetry;

        Context(SnapshotReader before, SnapshotReader after, boolean instrument) {
            this.before = before;
            this.after = after;
            this.instrument = instrument;
        }

        List<SnapshotComparator.HotSpotDelta> hotspots() throws IOException {
            if (hotspots == null) {
                hotspots = SnapshotComparator.compareHotSpots(spots(before), spots(after));
            }
            return hotspots;
        }

        List<ProbeComparator.GroupDelta> probes() throws IOException {
            if (probes == null) {
                probes = ProbeComparator.compareHotSpots(groups(before), groups(after));
            }
            return probes;
        }

        List<TelemetryComparator.ChannelComparison> telemetry() throws IOException {
            if (telemetry == null) {
                telemetry = TelemetryComparator.compare(
                        List.of(before.telemetry(), after.telemetry()), null);
            }
            return telemetry;
        }

        /**
         * Returns the full Hot Spots list for a snapshot.
         *
         * <p>Passing {@code limit = 0} disables truncation; truncating to top-N would falsely
         * report a present method as missing whenever it falls outside the top ranks.
         */
        private List<HotSpot> spots(SnapshotReader reader) throws IOException {
            if (instrument) {
                CallTree tree = InstrumentTree.build(reader, CallTreeOptions.defaults());
                return InstrumentTree.hotSpots(tree, TimeMetric.SELF, Integer.MAX_VALUE);
            }
            return new HotSpotAnalyzer(reader.methods(), reader.stacks())
                    .analyze(reader.cpuSamples(), CallTreeOptions.defaults(), 0);
        }

        private List<ProbeHotSpots.Group> groups(SnapshotReader reader) throws IOException {
            return ProbeHotSpots.byPayloadText(reader.probeEvents(), -1, "",
                    ProbeHotSpots.Sort.TOTAL).groups();
        }
    }

    private static GateJudge.Measurement measure(GateRule rule, Context ctx) throws IOException {
        return switch (rule.kind()) {
            case HOTSPOT -> hotspot(rule, ctx);
            case PROBE -> probe(rule, ctx);
            case TELEMETRY -> telemetry(rule, ctx);
        };
    }

    // ---------------- Hot Spots ----------------

    private static GateJudge.Measurement hotspot(GateRule rule, Context ctx) throws IOException {
        String pattern = rule.target();
        GateRule.Metric metric = rule.metric();
        if (isWildcard(pattern) && metric == GateRule.Metric.TOTAL_TIME) {
            throw new IllegalArgumentException(pattern
                    + " uses a wildcard with total time. Total time cannot be summed across methods: "
                    + "when one matched method calls another, both total times include the same elapsed interval, "
                    + "causing double counting. "
                    + "Use self time (self) or count (count) for wildcard rules.");
        }

        long baseline = 0;
        long current = 0;
        boolean inBaseline = false;
        boolean inCurrent = false;
        for (SnapshotComparator.HotSpotDelta d : ctx.hotspots()) {
            if (!matches(d.label(), pattern)) {
                continue;
            }
            inBaseline |= d.presence() != SnapshotComparator.Presence.AFTER_ONLY;
            inCurrent |= d.presence() != SnapshotComparator.Presence.BEFORE_ONLY;
            switch (metric) {
                case SELF_TIME -> {
                    baseline += d.selfBefore();
                    current += d.selfAfter();
                }
                case TOTAL_TIME -> {
                    baseline += d.totalBefore();
                    current += d.totalAfter();
                }
                case COUNT -> {
                    baseline += d.countBefore();
                    current += d.countAfter();
                }
                default -> throw new IllegalArgumentException(
                        "Metric " + metric + " is not supported for method rules");
            }
        }
        return new GateJudge.Measurement(pattern, hotspotMetricName(metric, ctx.instrument),
                metric == GateRule.Metric.COUNT ? Finding.Unit.COUNT : Finding.Unit.NANOS,
                inBaseline, inCurrent, baseline, current);
    }

    private static String hotspotMetricName(GateRule.Metric metric, boolean instrument) {
        return switch (metric) {
            case SELF_TIME -> "self time";
            case TOTAL_TIME -> "total time";
            // Distinguish exact instrumented invocations from statistical sample counts in reports.
            case COUNT -> instrument ? "invocation count" : "sample count";
            default -> metric.name();
        };
    }

    // ---------------- Probes ----------------

    private static GateJudge.Measurement probe(GateRule rule, Context ctx) throws IOException {
        String pattern = rule.target();
        GateRule.Metric metric = rule.metric();
        long countBefore = 0;
        long countAfter = 0;
        long totalBefore = 0;
        long totalAfter = 0;
        boolean inBaseline = false;
        boolean inCurrent = false;
        for (ProbeComparator.GroupDelta d : ctx.probes()) {
            if (!matches(d.payload(), pattern)) {
                continue;
            }
            inBaseline |= d.presence() != SnapshotComparator.Presence.AFTER_ONLY;
            inCurrent |= d.presence() != SnapshotComparator.Presence.BEFORE_ONLY;
            countBefore += d.countBefore();
            countAfter += d.countAfter();
            totalBefore += d.totalBefore();
            totalAfter += d.totalAfter();
        }

        long baseline;
        long current;
        String name;
        Finding.Unit unit = Finding.Unit.NANOS;
        switch (metric) {
            case COUNT -> {
                baseline = countBefore;
                current = countAfter;
                name = "event count";
                unit = Finding.Unit.COUNT;
            }
            case AVG_TIME -> {
                // Track per-call latency separately: doubled total time could mean each SQL query
                // got twice as slow or that it was executed twice as often (e.g. N+1), requiring
                // completely different fixes.
                baseline = countBefore == 0 ? 0 : totalBefore / countBefore;
                current = countAfter == 0 ? 0 : totalAfter / countAfter;
                name = "average time";
            }
            default -> {
                baseline = totalBefore;
                current = totalAfter;
                name = "total time";
            }
        }
        // Zero probe events across both snapshots means probes were never enabled during capture,
        // which needs a different fix than a single SQL query not executing in this run.
        String hint = ctx.probes().isEmpty()
                ? "Neither snapshot contains any probe events; enable the required probes via the 'probes' option during capture."
                : null;
        return new GateJudge.Measurement(pattern, name, unit, inBaseline, inCurrent,
                baseline, current, hint);
    }

    // ---------------- Telemetries ----------------

    private static GateJudge.Measurement telemetry(GateRule rule, Context ctx) throws IOException {
        int channel = channelOf(rule.target());
        TelemetryComparator.Measure measure =
                TelemetryComparator.Measure.parse(rule.measure(), TelemetryComparator.Measure.LAST);
        String name = VlxFormat.telemetryChannelName(channel) + " (" + measure.lowerName() + ")";
        Finding.Unit unit = isBytes(channel) ? Finding.Unit.BYTES : Finding.Unit.COUNT;

        for (TelemetryComparator.ChannelComparison c : ctx.telemetry()) {
            if (c.channelId() != channel) {
                continue;
            }
            TelemetryComparator.Stat a = c.stats().get(0);
            TelemetryComparator.Stat b = c.stats().get(1);
            return new GateJudge.Measurement(rule.target(), name, unit,
                    a.present(), b.present(),
                    a.present() ? a.by(measure) : 0, b.present() ? b.by(measure) : 0);
        }
        return new GateJudge.Measurement(rule.target(), name, unit, false, false, 0, 0,
                "Neither snapshot contains this channel: either telemetry was not enabled during capture, or the target JVM does not expose this channel.");
    }

    private static int channelOf(String key) {
        Integer id = TELEMETRY_KEYS.get(key.trim().toLowerCase(Locale.ROOT));
        if (id != null) {
            return id;
        }
        for (int c = 0; c < VlxFormat.TELEMETRY_CHANNEL_COUNT; c++) {
            if (VlxFormat.telemetryChannelName(c).equals(key.trim())) {
                return c;
            }
        }
        throw new IllegalArgumentException("Unknown telemetry channel: " + key
                + " (expected one of: " + String.join(", ", TELEMETRY_KEYS.keySet()) + ")");
    }

    private static Map<String, Integer> telemetryKeys() {
        Map<String, Integer> keys = new LinkedHashMap<>();
        keys.put("heap-used", VlxFormat.TELEMETRY_HEAP_USED);
        keys.put("heap-committed", VlxFormat.TELEMETRY_HEAP_COMMITTED);
        keys.put("heap-max", VlxFormat.TELEMETRY_HEAP_MAX);
        keys.put("nonheap-used", VlxFormat.TELEMETRY_NONHEAP_USED);
        keys.put("nonheap-committed", VlxFormat.TELEMETRY_NONHEAP_COMMITTED);
        keys.put("threads", VlxFormat.TELEMETRY_THREAD_COUNT);
        keys.put("daemon-threads", VlxFormat.TELEMETRY_DAEMON_THREAD_COUNT);
        keys.put("virtual-threads", VlxFormat.TELEMETRY_VIRTUAL_THREAD_COUNT);
        keys.put("classes", VlxFormat.TELEMETRY_CLASS_COUNT);
        keys.put("cpu-process", VlxFormat.TELEMETRY_CPU_LOAD_PROCESS);
        keys.put("cpu-system", VlxFormat.TELEMETRY_CPU_LOAD_SYSTEM);
        keys.put("gc-time", VlxFormat.TELEMETRY_GC_TIME_CUMULATIVE);
        keys.put("recorded-objects", VlxFormat.TELEMETRY_RECORDED_OBJECTS);
        keys.put("recorded-bytes", VlxFormat.TELEMETRY_RECORDED_BYTES);
        return keys;
    }

    private static boolean isBytes(int channel) {
        return channel == VlxFormat.TELEMETRY_HEAP_USED
                || channel == VlxFormat.TELEMETRY_HEAP_COMMITTED
                || channel == VlxFormat.TELEMETRY_HEAP_MAX
                || channel == VlxFormat.TELEMETRY_NONHEAP_USED
                || channel == VlxFormat.TELEMETRY_NONHEAP_COMMITTED
                || channel == VlxFormat.TELEMETRY_RECORDED_BYTES;
    }

    // ---------------- Common Helpers ----------------

    /** Whether the snapshot was recorded in instrumentation mode (stored in META at capture time). */
    private static boolean isInstrument(SnapshotReader reader) {
        return "true".equals(reader.meta().get("instrument.mode"));
    }

    private static boolean isWildcard(String pattern) {
        return pattern.endsWith("*");
    }

    /**
     * Checks whether a snapshot label matches a rule target pattern.
     *
     * <p>Method display names in snapshots end with {@code ()} (e.g. {@code com.example.Foo.bar()});
     * rules may include or omit the parentheses. A trailing {@code *} performs prefix matching to
     * cover an entire class or package.
     */
    static boolean matches(String label, String pattern) {
        String l = stripParens(label);
        String p = pattern.trim();
        if (p.endsWith("*")) {
            return l.startsWith(p.substring(0, p.length() - 1));
        }
        return l.equals(stripParens(p));
    }

    private static String stripParens(String text) {
        return text.endsWith("()") ? text.substring(0, text.length() - 2) : text;
    }
}
