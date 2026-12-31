package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.CallTree;
import io.vlinx.profiler.engine.CallTreeBuilder;
import io.vlinx.profiler.engine.CallTreeOptions;
import io.vlinx.profiler.engine.ClassHistogram;
import io.vlinx.profiler.engine.HotSpot;
import io.vlinx.profiler.engine.HotSpotAnalyzer;
import io.vlinx.profiler.engine.ProbeCallTree;
import io.vlinx.profiler.engine.ProbeComparator;
import io.vlinx.profiler.engine.ProbeHotSpots;
import io.vlinx.profiler.engine.SnapshotComparator;
import io.vlinx.profiler.engine.TelemetryComparator;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.AllocSampleCursor;
import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.TelemetrySeries;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * Compares two snapshots (or two or more snapshots in the Telemetries view).
 *
 * <p>Designed for terminal-based regression triage (e.g., over SSH) where a before-and-after
 * snapshot pair was captured around a code change.
 *
 * <p>Each row renders a centered bidirectional bar: rightward blocks indicate an increase,
 * leftward blocks indicate a decrease, and the center line marks zero.
 */
final class CompareCommand {

    private CompareCommand() {
    }

    /** Half-width of the bidirectional delta bar; total width is {@code 2 * BAR_HALF + 1}. */
    private static final int BAR_HALF = 14;

    private static final long MS = 1_000_000L;

    static void run(String[] args) throws Exception {
        List<String> files = positionals(args);
        String view = VlxCli.option(args, "--view", "hotspots");
        int limit = Integer.parseInt(VlxCli.option(args, "-n", "20"));

        if ("telemetry".equals(view)) {
            if (files.size() < 2) {
                System.err.println("At least two snapshots are required, e.g.: vprof compare a.vlxsnap b.vlxsnap c.vlxsnap --view telemetry");
                System.exit(1);
            }
            telemetry(files, VlxCli.option(args, "--measure", "last"));
            return;
        }

        if (files.size() != 2) {
            System.err.println("Two snapshots are required: baseline snapshot first, comparison snapshot second");
            System.exit(1);
        }
        Path before = Path.of(files.get(0));
        Path after = Path.of(files.get(1));

        try (SnapshotReader a = SnapshotReader.open(before);
             SnapshotReader b = SnapshotReader.open(after)) {
            System.out.printf("Comparing %s -> %s%n%n", before.getFileName(), after.getFileName());
            switch (view) {
                case "hotspots" -> hotspots(a, b, limit, "cpu");
                case "alloc-hotspots" -> hotspots(a, b, limit, "alloc");
                case "objects" -> objects(a, b, limit);
                case "calltree" -> callTree(a, b, "cpu", VlxCli.option(args, "--min", "1ms"));
                case "alloc-tree" -> callTree(a, b, "alloc", VlxCli.option(args, "--min", "0"));
                case "probe-hotspots" -> probeHotspots(a, b, limit,
                        VlxCli.option(args, "--probe", ""), VlxCli.option(args, "--split", ""));
                case "probe-tree" -> probeTree(a, b, VlxCli.option(args, "--min", "1ms"));
                default -> {
                    System.err.println("Unknown view: " + view);
                    System.err.println("Available views: hotspots, alloc-hotspots, objects, calltree, alloc-tree, "
                            + "probe-hotspots, probe-tree, telemetry");
                    System.exit(1);
                }
            }
        }
    }

    // ---------------- Hot Spots ----------------

    private static void hotspots(SnapshotReader a, SnapshotReader b, int limit, String kind)
            throws Exception {
        CpuSampleCursor samplesA = samples(a, kind);
        CpuSampleCursor samplesB = samples(b, kind);
        if (samplesA.size() == 0 && samplesB.size() == 0) {
            System.out.println("Neither snapshot contains "
                    + ("cpu".equals(kind) ? "CPU sampling" : "allocation sampling") + " data");
            return;
        }

        // Fetch a much deeper Hot Spots list before pairing so "only on one side" reflects
        // true absence rather than falling just outside top N.
        int analysisLimit = Math.max(limit * 5, 500);
        List<HotSpot> spotsA = new HotSpotAnalyzer(a.methods(), a.stacks())
                .analyze(samplesA, CallTreeOptions.defaults(), analysisLimit);
        List<HotSpot> spotsB = new HotSpotAnalyzer(b.methods(), b.stacks())
                .analyze(samplesB, CallTreeOptions.defaults(), analysisLimit);
        List<SnapshotComparator.HotSpotDelta> deltas =
                SnapshotComparator.compareHotSpots(spotsA, spotsB);

        boolean nanos = "cpu".equals(kind);
        long scale = maxAbsSelf(deltas);
        System.out.printf("%-46s %11s %11s %11s  %s%n",
                "Method", "Before", "After", "Delta", "Delta (- left / + right)");
        System.out.println("-".repeat(46 + 12 * 3 + 2 + BAR_HALF * 2 + 1));
        int n = Math.min(limit, deltas.size());
        for (int i = 0; i < n; i++) {
            SnapshotComparator.HotSpotDelta d = deltas.get(i);
            System.out.printf("%-46s %11s %11s %11s  %s %s%n",
                    truncate(d.label(), 46),
                    amount(d.selfBefore(), nanos),
                    amount(d.selfAfter(), nanos),
                    signedAmount(d.selfDelta(), nanos),
                    bar(d.selfDelta(), scale),
                    mark(d.presence()));
        }
        if (deltas.size() > n) {
            System.out.printf("%n%,d additional methods had smaller deltas (pass -n to show more)%n", deltas.size() - n);
        }
    }

    // ---------------- Class Histogram ----------------

    private static void objects(SnapshotReader a, SnapshotReader b, int limit) throws Exception {
        if (a.heapGraph() == null || b.heapGraph() == null) {
            System.out.println("Both snapshots must contain heap dump data to compare class histograms (capture with heap=true)");
            return;
        }
        List<SnapshotComparator.ClassDelta> deltas = SnapshotComparator.compareHistograms(
                ClassHistogram.compute(a.heapGraph()), ClassHistogram.compute(b.heapGraph()));

        long scale = 0;
        for (SnapshotComparator.ClassDelta d : deltas) {
            scale = Math.max(scale, Math.abs(d.shallowDelta()));
        }
        System.out.printf("%-46s %11s %11s %11s  %s%n",
                "Class", "Instances", "Before", "After", "Shallow Delta (- / +)");
        System.out.println("-".repeat(46 + 12 * 3 + 2 + BAR_HALF * 2 + 1));
        int n = Math.min(limit, deltas.size());
        for (int i = 0; i < n; i++) {
            SnapshotComparator.ClassDelta d = deltas.get(i);
            System.out.printf("%-46s %11s %11s %11s  %s %s%n",
                    truncate(d.className(), 46),
                    String.format("%+,d", d.instanceDelta()),
                    VlxCli.humanBytes(d.shallowBefore()),
                    VlxCli.humanBytes(d.shallowAfter()),
                    bar(d.shallowDelta(), scale),
                    d.isNew() ? "new" : (d.isGone() ? "gone" : ""));
        }
        if (deltas.size() > n) {
            System.out.printf("%n%,d additional classes had smaller deltas (pass -n to show more)%n", deltas.size() - n);
        }
    }

    // ---------------- Call Tree ----------------

    private static void callTree(SnapshotReader a, SnapshotReader b, String kind, String minText)
            throws Exception {
        CallTree treeA = buildTree(a, kind);
        CallTree treeB = buildTree(b, kind);
        long min = parseAmount(minText);
        SnapshotComparator.TreeDelta root = SnapshotComparator.compareCallTrees(treeA, treeB);

        boolean nanos = "cpu".equals(kind);
        System.out.printf("Total %s -> %s (delta %s)%n",
                amount(root.totalBefore(), nanos), amount(root.totalAfter(), nanos),
                signedAmount(root.totalDelta(), nanos));
        System.out.println("Expanding branches with abs(delta) >= " + amount(min, nanos));
        System.out.println();
        printTree(root, min, nanos);
    }

    /** Prints the Call Tree diff iteratively to avoid stack overflow on deep call stacks. */
    private static void printTree(SnapshotComparator.TreeDelta root, long minDelta, boolean nanos) {
        record Item(SnapshotComparator.TreeDelta node, int depth) {
        }
        List<Item> stack = new ArrayList<>();
        stack.add(new Item(root, 0));
        long scale = 0;
        for (SnapshotComparator.TreeDelta c : root.children()) {
            scale = Math.max(scale, Math.abs(c.totalDelta()));
        }
        while (!stack.isEmpty()) {
            Item item = stack.remove(stack.size() - 1);
            if (item.depth() > 0) {
                String name = "  ".repeat(item.depth() - 1) + item.node().label();
                System.out.printf("%-56s %11s  %s %s%n",
                        truncate(name, 56),
                        signedAmount(item.node().totalDelta(), nanos),
                        bar(item.node().totalDelta(), scale),
                        mark(item.node().presence()));
            }
            List<SnapshotComparator.TreeDelta> children = item.node().children();
            for (int i = children.size() - 1; i >= 0; i--) {
                if (Math.abs(children.get(i).totalDelta()) >= minDelta) {
                    stack.add(new Item(children.get(i), item.depth() + 1));
                }
            }
        }
    }

    private static CallTree buildTree(SnapshotReader reader, String kind) throws Exception {
        CallTreeBuilder builder = new CallTreeBuilder(reader.methods(), reader.stacks());
        CallTree tree = builder.build(samples(reader, kind), CallTreeOptions.defaults());
        tree.sortChildren(io.vlinx.profiler.engine.TimeMetric.TOTAL);
        return tree;
    }

    // ---------------- Probes ----------------

    /**
     * Compares invocation counts and durations of identical Probe payloads (e.g. SQL templates)
     * across two snapshots.
     *
     * <p>Count deltas and average/total duration deltas are shown side by side so slower individual
     * executions can be distinguished from N+1 invocation regressions.
     *
     * @param probeName filter to a single probe by name (e.g. {@code jdbc}, {@code redis}), or empty for all
     * @param split     filter to calls nested under a specific split endpoint, or empty for all
     */
    private static void probeHotspots(SnapshotReader a, SnapshotReader b, int limit,
                                      String probeName, String split) throws Exception {
        List<ProbeHotSpots.Group> groupsA = probeGroups(a, probeName, split);
        List<ProbeHotSpots.Group> groupsB = probeGroups(b, probeName, split);
        if (groupsA.isEmpty() && groupsB.isEmpty()) {
            System.out.println(probeName.isEmpty()
                    ? "Neither snapshot contains Probe events (attach -javaagent with probes=... when recording)"
                    : "Neither snapshot contains events for probe: " + probeName);
            return;
        }

        List<ProbeComparator.GroupDelta> deltas = ProbeComparator.compareHotSpots(
                groupsA, groupsB, probeNames(a, groupsA), probeNames(b, groupsB));
        long scale = 0;
        for (ProbeComparator.GroupDelta d : deltas) {
            scale = Math.max(scale, Math.abs(d.totalDelta()));
        }

        System.out.printf("%-46s %9s %9s %11s  %s%n",
                "Payload", "Count", "Avg", "Total Delta", "Total Delta (- / +)");
        System.out.println("-".repeat(46 + 10 + 10 + 12 + 2 + BAR_HALF * 2 + 1));
        int n = Math.min(limit, deltas.size());
        for (int i = 0; i < n; i++) {
            ProbeComparator.GroupDelta d = deltas.get(i);
            System.out.printf("%-46s %9s %9s %11s  %s %s%n",
                    truncate(d.payload(), 46),
                    String.format("%+,d", d.countDelta()),
                    signedAmount(d.avgDelta(), true),
                    signedAmount(d.totalDelta(), true),
                    bar(d.totalDelta(), scale),
                    mark(d.presence()));
        }
        if (deltas.size() > n) {
            System.out.printf("%n%,d additional probe payloads had smaller deltas (pass -n to show more)%n", deltas.size() - n);
        }
    }

    /**
     * Two-level comparison of split endpoints and nested Probe calls (e.g. SQL queries).
     *
     * <p>Level 1 reports the request duration of each endpoint along with the aggregate delta
     * of its nested Probe calls; level 2 lists each nested Probe payload under that endpoint.
     */
    private static void probeTree(SnapshotReader a, SnapshotReader b, String minText)
            throws Exception {
        ProbeCallTree.Tree treeA = ProbeCallTree.build(a.probeEvents(), splitProbesOf(a));
        ProbeCallTree.Tree treeB = ProbeCallTree.build(b.probeEvents(), splitProbesOf(b));
        if (treeA.roots().isEmpty() && treeB.roots().isEmpty()) {
            System.out.println("Neither snapshot contains Probe events (attach -javaagent with probes=... when recording)");
            return;
        }
        if (!treeA.hasSplits() && !treeB.hasSplits()) {
            System.out.println("Neither snapshot recorded split contexts (e.g. JDBC enabled without HTTP probe); "
                    + "showing fallback group only");
        }

        long min = parseAmount(minText);
        ProbeComparator.NodeDelta root = ProbeComparator.compareTrees(treeA, treeB, 0);
        if (treeA.hasSplits() || treeB.hasSplits()) {
            // Without a split endpoint layer, root total is always zero; omit it so it does not look like missing data.
            System.out.printf("Endpoint total %s -> %s (delta %s)%n",
                    VlxCli.humanNanos(root.totalBefore()), VlxCli.humanNanos(root.totalAfter()),
                    signedAmount(root.totalDelta(), true));
        }
        System.out.println("Expanding branches with abs(delta) >= " + VlxCli.humanNanos(min));
        System.out.println();

        // Compute bar scale across both levels; when no HTTP split probe is active,
        // level 1 deltas are zero and scaling only by level 1 would saturate every nested bar.
        long scale = 0;
        for (ProbeComparator.NodeDelta c : root.children()) {
            scale = Math.max(scale, Math.abs(c.totalDelta()));
            for (ProbeComparator.NodeDelta child : c.children()) {
                scale = Math.max(scale, Math.abs(child.totalDelta()));
            }
        }
        for (ProbeComparator.NodeDelta split : root.children()) {
            if (Math.abs(split.totalDelta()) < min && Math.abs(split.nestedNanosDelta()) < min) {
                continue;
            }
            System.out.printf("%-52s %11s  %s %s  nested %s%n",
                    truncate(split.label(), 52),
                    signedAmount(split.totalDelta(), true),
                    bar(split.totalDelta(), scale),
                    mark(split.presence()),
                    signedAmount(split.nestedNanosDelta(), true));
            for (ProbeComparator.NodeDelta child : split.children()) {
                if (Math.abs(child.totalDelta()) < min) {
                    continue;
                }
                System.out.printf("%-52s %11s  %s %s  calls %+,d%n",
                        truncate("  " + child.label(), 52),
                        signedAmount(child.totalDelta(), true),
                        bar(child.totalDelta(), scale),
                        mark(child.presence()),
                        child.countDelta());
            }
        }
    }

    /** Groups Probe events in a snapshot by payload text so entries pair across independent string pools. */
    private static List<ProbeHotSpots.Group> probeGroups(SnapshotReader reader, String probeName,
                                                         String split) throws Exception {
        int probeId = probeName.isEmpty() ? -1 : probeIdOf(reader, probeName);
        if (!probeName.isEmpty() && probeId < 0) {
            // Probe is absent in this snapshot; return empty so comparison reports all entries on the other side as added.
            return List.of();
        }
        return ProbeHotSpots.byPayloadText(reader.probeEvents(), probeId, split,
                ProbeHotSpots.Sort.TOTAL).groups();
    }

    /** Maps payload text to probe display names. */
    private static Map<String, String> probeNames(SnapshotReader reader,
                                                  List<ProbeHotSpots.Group> groups) {
        Map<String, String> names = new HashMap<>();
        for (ProbeHotSpots.Group g : groups) {
            String name = reader.meta().get("probe." + g.probeId() + ".displayName");
            if (name == null || name.isEmpty()) {
                name = reader.meta().get("probe." + g.probeId() + ".name");
            }
            names.put(g.payload(), name == null ? "" : name);
        }
        return names;
    }

    /** Resolves a probe's per-snapshot numeric ID by name, or returns -1 if absent. */
    private static int probeIdOf(SnapshotReader reader, String name) {
        for (Map.Entry<String, String> e : reader.meta().entries().entrySet()) {
            if (e.getKey().startsWith("probe.") && e.getKey().endsWith(".name")
                    && name.equals(e.getValue())) {
                try {
                    return Integer.parseInt(e.getKey().substring("probe.".length(),
                            e.getKey().length() - ".name".length()));
                } catch (NumberFormatException ignored) {
                    // Skip non-numeric keys such as probe.sample.<index>.
                }
            }
        }
        return -1;
    }

    /** Returns a predicate matching split-capable probes (e.g. HTTP) recorded in snapshot metadata. */
    private static IntPredicate splitProbesOf(SnapshotReader reader) {
        Set<Integer> ids = new HashSet<>();
        for (Map.Entry<String, String> e : reader.meta().entries().entrySet()) {
            if (e.getKey().startsWith("probe.") && e.getKey().endsWith(".split")
                    && "true".equals(e.getValue())) {
                try {
                    ids.add(Integer.parseInt(e.getKey().substring("probe.".length(),
                            e.getKey().length() - ".split".length())));
                } catch (NumberFormatException ignored) {
                    // Not of the form probe.<id>.split; skip.
                }
            }
        }
        return ids::contains;
    }

    // ---------------- Telemetries ----------------

    /**
     * Multi-snapshot Telemetries comparison (supports two or more snapshots).
     *
     * <p>Columns represent snapshots and rows represent telemetry channels, summarized by
     * {@code --measure} (defaulting to the last recorded value).
     */
    private static void telemetry(List<String> files, String measureText) throws Exception {
        TelemetryComparator.Measure measure;
        try {
            measure = TelemetryComparator.Measure.parse(measureText, TelemetryComparator.Measure.LAST);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(1);
            return;
        }

        List<SnapshotReader> readers = new ArrayList<>();
        try {
            List<TelemetrySeries> series = new ArrayList<>();
            for (String file : files) {
                SnapshotReader r = SnapshotReader.open(Path.of(file));
                readers.add(r);
                series.add(r.telemetry());
            }
            List<TelemetryComparator.ChannelComparison> comparisons =
                    TelemetryComparator.compare(series, null);
            if (comparisons.isEmpty()) {
                System.out.println("None of the snapshots contain Telemetries data (capture with telemetry=true)");
                return;
            }

            System.out.println("Telemetries comparison (measure: " + measure.lowerName() + ", columns: snapshot index)");
            System.out.println();
            StringBuilder head = new StringBuilder(String.format("%-16s", "Channel"));
            for (int i = 0; i < files.size(); i++) {
                head.append(String.format("%14s", "#" + (i + 1)));
            }
            head.append("        vs #1");
            System.out.println(head);
            System.out.println("-".repeat(16 + 14 * files.size() + 20));

            for (TelemetryComparator.ChannelComparison c : comparisons) {
                StringBuilder row = new StringBuilder(
                        String.format("%-16s", VlxFormat.telemetryChannelName(c.channelId())));
                boolean bytes = isBytes(c.channelId());
                for (TelemetryComparator.Stat s : c.stats()) {
                    row.append(String.format("%14s", s.present()
                            ? (bytes ? VlxCli.humanBytes(s.by(measure)) : String.format("%,d", s.by(measure)))
                            : "n/a"));
                }
                TelemetryComparator.Stat first = c.stats().get(0);
                TelemetryComparator.Stat last = c.stats().get(c.stats().size() - 1);
                if (first.present() && last.present()) {
                    long delta = last.by(measure) - first.by(measure);
                    row.append("        ").append(bytes
                            ? (delta >= 0 ? "+" : "-") + VlxCli.humanBytes(Math.abs(delta))
                            : String.format("%+,d", delta));
                }
                System.out.println(row);
            }

            System.out.println();
            for (int i = 0; i < files.size(); i++) {
                System.out.printf("  #%d  %s%n", i + 1, Path.of(files.get(i)).getFileName());
            }
        } finally {
            for (SnapshotReader r : readers) {
                try {
                    r.close();
                } catch (Exception ignored) {
                    // Ignore close failure on one reader so remaining readers are still closed.
                }
            }
        }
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

    /**
     * Renders a bidirectional bar centered at zero (right = increase, left = decrease),
     * avoiding reliance on terminal ANSI color support.
     */
    private static String bar(long delta, long scale) {
        int blocks = scale <= 0 ? 0
                : (int) Math.min(BAR_HALF, Math.round(Math.abs(delta) * (double) BAR_HALF / scale));
        if (delta > 0 && blocks == 0) {
            blocks = 1;     // Render at least 1 block for any non-zero delta so small changes remain visible.
        }
        if (delta < 0 && blocks == 0) {
            blocks = 1;
        }
        if (delta == 0) {
            return " ".repeat(BAR_HALF) + "│" + " ".repeat(BAR_HALF);
        }
        if (delta > 0) {
            return " ".repeat(BAR_HALF) + "│" + "█".repeat(blocks) + " ".repeat(BAR_HALF - blocks);
        }
        return " ".repeat(BAR_HALF - blocks) + "█".repeat(blocks) + "│" + " ".repeat(BAR_HALF);
    }

    private static String mark(SnapshotComparator.Presence presence) {
        return switch (presence) {
            case AFTER_ONLY -> "new";
            case BEFORE_ONLY -> "gone";
            case BOTH -> "";
        };
    }

    private static String amount(long value, boolean nanos) {
        return nanos ? VlxCli.humanNanos(value) : VlxCli.humanBytes(value);
    }

    private static String signedAmount(long value, boolean nanos) {
        String text = amount(Math.abs(value), nanos);
        return (value < 0 ? "-" : "+") + text;
    }

    /** Parses duration/byte thresholds such as {@code 1ms}, {@code 500us}, {@code 2s}, or raw integers. */
    private static long parseAmount(String text) {
        String t = text.trim().toLowerCase(java.util.Locale.ROOT);
        try {
            if (t.endsWith("ms")) {
                return (long) (Double.parseDouble(t.substring(0, t.length() - 2)) * MS);
            }
            if (t.endsWith("us")) {
                return (long) (Double.parseDouble(t.substring(0, t.length() - 2)) * 1000);
            }
            if (t.endsWith("s")) {
                return (long) (Double.parseDouble(t.substring(0, t.length() - 1)) * 1000 * MS);
            }
            return Long.parseLong(t);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid threshold: " + text + " (expected e.g. 1ms, 500us, 2s, or a raw integer)");
        }
    }

    private static long maxAbsSelf(List<SnapshotComparator.HotSpotDelta> deltas) {
        long max = 0;
        for (SnapshotComparator.HotSpotDelta d : deltas) {
            max = Math.max(max, Math.abs(d.selfDelta()));
        }
        return max;
    }

    /** Collects positional arguments (not starting with {@code -} and not values of options). */
    private static List<String> positionals(String[] args) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("-")) {
                i++;    // Skip option value; all options of `compare` take an argument.
                continue;
            }
            out.add(args[i]);
        }
        return out;
    }

    /**
     * Reads samples for CPU or allocation views. Allocation samples are wrapped in a
     * {@link CpuSampleCursor} weighted by {@code scaledBytesAt} (accounting for the TLAB/byte
     * sampling interval) so both views share the same Call Tree and Hot Spots engines.
     */
    private static CpuSampleCursor samples(SnapshotReader reader, String kind) throws Exception {
        if ("cpu".equals(kind)) {
            return reader.cpuSamples();
        }
        AllocSampleCursor alloc = reader.allocSamples();
        int n = alloc.count();
        long[] time = new long[n];
        int[] thread = new int[n];
        int[] stack = new int[n];
        byte[] state = new byte[n];
        long[] weight = new long[n];
        for (int i = 0; i < n; i++) {
            time[i] = alloc.timeAt(i);
            thread[i] = alloc.threadIdAt(i);
            stack[i] = alloc.stackIdAt(i);
            state[i] = VlxFormat.THREAD_STATE_RUNNABLE;
            weight[i] = alloc.scaledBytesAt(i);
        }
        return new CpuSampleCursor(time, thread, stack, state, weight);
    }

    /** Middle-truncates long labels so both the leading package prefix and method name remain visible. */
    private static String truncate(String text, int width) {
        if (text.length() <= width) {
            return text;
        }
        int keepTail = width - 3 - 12;
        return text.substring(0, 12) + "..." + text.substring(text.length() - keepTail);
    }
}
