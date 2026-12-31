package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.CallTree;
import io.vlinx.profiler.engine.CallTreeBuilder;
import io.vlinx.profiler.engine.CallTreeOptions;
import io.vlinx.profiler.engine.ClassHistogram;
import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.DominatorTreeCache;
import io.vlinx.profiler.engine.FlameGraph;
import io.vlinx.profiler.engine.FlameGraphBuilder;
import io.vlinx.profiler.engine.HotSpot;
import io.vlinx.profiler.engine.HotSpotAnalyzer;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.MonitorEventCursor;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.ThreadDumps;
import io.vlinx.profiler.snapshot.ThreadTable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Export a single snapshot view to a file or stdout without starting a server or UI.
 *
 * <p>Designed for scripting and CI pipelines with three guarantees: <b>data goes strictly to
 * stdout</b> while diagnostics and progress messages go to stderr, keeping piped CSV or SVG output
 * clean; <b>distinct exit codes</b> separate unreadable snapshots from empty views so CI can
 * distinguish broken environments from recordings that lack a specific section; and <b>column names
 * and units are frozen</b> because baseline regression scripts address columns by exact header name.
 *
 * <p>See the {@link #EXIT_OK} family of constants for exit codes.
 */
final class ExportCommand {

    /** Export succeeded. */
    static final int EXIT_OK = 0;
    /** Invalid arguments, such as an unknown view name or missing snapshot path. */
    static final int EXIT_USAGE = 1;
    /** Snapshot could not be read (missing, malformed, or truncated). */
    static final int EXIT_SNAPSHOT = 2;
    /** Snapshot was read, but the requested view has no data in it. */
    static final int EXIT_NO_DATA = 3;
    /** Output could not be written (missing directory, permission denied, or disk full). */
    static final int EXIT_OUTPUT = 4;

    private ExportCommand() {
    }

    static void run(String[] args) {
        int code = execute(args, System.out, System.err);
        if (code != EXIT_OK) {
            System.exit(code);
        }
    }

    /** Entry point for unit tests: returns the exit code without calling {@code System.exit}. */
    static int execute(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0 || VlxCli.flag(args, "-h") || VlxCli.flag(args, "--help")) {
            printUsage(err);
            return args.length == 0 ? EXIT_USAGE : EXIT_OK;
        }

        String path = snapshotPath(args);
        if (path == null) {
            err.println("A snapshot file is required");
            printUsage(err);
            return EXIT_USAGE;
        }

        String viewName = VlxCli.option(args, "--view", null);
        if (viewName == null) {
            err.println("Specify a view to export with --view");
            printUsage(err);
            return EXIT_USAGE;
        }
        View view = View.byName(viewName);
        if (view == null) {
            err.println("Unknown view: " + viewName);
            err.println("Available views: " + View.names());
            return EXIT_USAGE;
        }

        String formatName = VlxCli.option(args, "--format", view.defaultFormat);
        if (!view.supports(formatName)) {
            err.println(view.name + " supports " + String.join(" or ", view.formats)
                    + ", not " + formatName);
            return EXIT_USAGE;
        }

        int limit;
        int width;
        int dumpIndex;
        double minWidthPercent;
        try {
            limit = Integer.parseInt(VlxCli.option(args, "-n", "200"));
            width = Integer.parseInt(VlxCli.option(args, "--width", "1200"));
            dumpIndex = Integer.parseInt(VlxCli.option(args, "--dump", "0"));
            minWidthPercent = Double.parseDouble(VlxCli.option(args, "--min-width", "0.1"));
        } catch (NumberFormatException e) {
            err.println("Invalid numeric option: " + e.getMessage());
            return EXIT_USAGE;
        }
        if (width < 200) {
            width = 200;
        }

        String output = VlxCli.option(args, "-o", VlxCli.option(args, "--output", null));
        Options options = new Options(limit, width, dumpIndex, minWidthPercent, err, Path.of(path));

        // Buffer the complete output in memory before writing to disk so a mid-flight error never
        // leaves a truncated CSV file that CI could mistake for a valid baseline.
        StringBuilder body = new StringBuilder(1 << 16);
        // OTLP protobuf is raw binary and cannot live in a StringBuilder; OTLP/JSON is already
        // UTF-8 bytes as well, so both take the byte-array path directly.
        byte[] binary = null;
        int code;
        try (SnapshotReader reader = openSnapshot(Path.of(path), err)) {
            if (reader == null) {
                return EXIT_SNAPSHOT;
            }
            if (view == View.CPU_PROFILE) {
                if (VlxCli.option(args, "-n", null) != null) {
                    err.println("cpu-profile exports the entire profile; -n has no effect");
                }
                OtlpResult otlp = otlpProfile(reader, formatName, options);
                code = otlp.code();
                binary = otlp.bytes();
            } else {
                code = render(reader, view, formatName, options, body);
                if (code == EXIT_OK) {
                    // Reshape while SnapshotReader is still open because HTML headers read snapshot metadata.
                    reshape(reader, view, formatName, options, body);
                }
            }
        } catch (NoSuchFileException e) {
            err.println("Snapshot file not found: " + path);
            return EXIT_SNAPSHOT;
        } catch (IOException | RuntimeException e) {
            err.println("Failed to read snapshot: " + describe(e));
            debugTrace(e, err);
            return EXIT_SNAPSHOT;
        }
        if (code != EXIT_OK) {
            return code;
        }

        return binary != null ? emitBytes(binary, output, out, err) : emit(body, output, out, err);
    }

    /** OTLP export outcome: exit code plus encoded payload bytes. */
    private record OtlpResult(int code, byte[] bytes) {
    }

    /**
     * Export CPU samples as an OpenTelemetry profiles signal.
     *
     * <p>Both encodings follow the OTLP specification: {@code otlp} writes protobuf binary and
     * {@code otlp-json} writes OTLP/JSON. The payload contains a {@code ProfilesData} message
     * suitable for persistent storage. See {@link OtlpProfileExporter} for dictionary layout and
     * conversion notes.
     */
    private static OtlpResult otlpProfile(SnapshotReader reader, String format, Options options) {
        if (reader.cpuSamples().size() == 0) {
            options.err.println("No CPU samples in this snapshot");
            return new OtlpResult(EXIT_NO_DATA, null);
        }
        OtlpProfileExporter.Notes notes = new OtlpProfileExporter.Notes();
        OtlpProfileExporter.Model model = OtlpProfileExporter.build(reader, notes);
        if (model == null) {
            options.err.println("No CPU samples carry a call stack; OTLP Sample list would be empty");
            return new OtlpResult(EXIT_NO_DATA, null);
        }
        byte[] bytes = "otlp-json".equals(format)
                ? OtlpProfileExporter.toJson(model)
                : OtlpProfileExporter.toProtobuf(model);
        OtlpProfileExporter.report(model, notes, options.err);
        return new OtlpResult(EXIT_OK, bytes);
    }

    /** Write raw bytes out, following the same stdout/stderr split as {@link #emit}. */
    private static int emitBytes(byte[] body, String output, PrintStream out, PrintStream err) {
        if (output == null) {
            try {
                out.write(body);
                out.flush();
            } catch (IOException e) {
                err.println("Failed to write to stdout: " + describe(e));
                return EXIT_OUTPUT;
            }
            return EXIT_OK;
        }
        Path file = Path.of(output);
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(file, body);
        } catch (IOException e) {
            err.println("Failed to write " + file.toAbsolutePath() + ": " + describe(e));
            return EXIT_OUTPUT;
        }
        err.println("Wrote " + file.toAbsolutePath() + " (" + body.length + " bytes)");
        return EXIT_OK;
    }

    /**
     * Convert rendered CSV or SVG content into XML or HTML.
     *
     * <p>Every tabular view renders CSV first, and XML/HTML are derived from that single CSV table.
     * Routing through CSV keeps column names defined in a single place so CSV, XML, and HTML
     * headers can never drift apart.
     */
    private static void reshape(SnapshotReader reader, View view, String format,
                                Options options, StringBuilder body) {
        if (!"xml".equals(format) && !"html".equals(format)) {
            return;
        }
        String snapshotName = options.snapshot().getFileName().toString();
        StringBuilder shaped = new StringBuilder(body.length() * 2 + 4096);
        if (view == View.FLAME) {
            HtmlExporter.renderSvg(view.title, view.note, reader.meta(), snapshotName,
                    body, shaped);
        } else if ("xml".equals(format)) {
            XmlExporter.render(view.name, ExportTable.parse(body), shaped);
        } else {
            HtmlExporter.renderTable(view.title, view.note, reader.meta(), snapshotName,
                    ExportTable.parse(body), shaped);
        }
        body.setLength(0);
        body.append(shaped);
    }

    private static SnapshotReader openSnapshot(Path file, PrintStream err) throws IOException {
        if (!Files.exists(file)) {
            err.println("Snapshot file not found: " + file);
            return null;
        }
        return SnapshotReader.open(file);
    }

    private static int emit(CharSequence body, String output, PrintStream out, PrintStream err) {
        if (output == null) {
            // Write directly to stdout when -o is omitted; body already has exact LF line endings.
            try (Writer writer = new OutputStreamWriter(new UncloseableStream(out),
                    StandardCharsets.UTF_8)) {
                writer.write(body.toString());
            } catch (IOException e) {
                err.println("Failed to write to stdout: " + describe(e));
                return EXIT_OUTPUT;
            }
            out.flush();
            return EXIT_OK;
        }
        Path file = Path.of(output);
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                writer.write(body.toString());
            }
        } catch (IOException e) {
            err.println("Failed to write " + file.toAbsolutePath() + ": " + describe(e));
            return EXIT_OUTPUT;
        }
        // Progress summary goes to stderr so stdout only ever carries exported data.
        err.println("Wrote " + file.toAbsolutePath());
        return EXIT_OK;
    }

    private static int render(SnapshotReader reader, View view, String format,
                              Options options, StringBuilder body) throws IOException {
        switch (view) {
            case BIGGEST_OBJECTS:
                return heapView(reader, true, options, body);
            case CLASS_HISTOGRAM:
                return heapView(reader, false, options, body);
            case HOTSPOTS:
                return hotspots(reader, options, body);
            case CALL_TREE:
                return callTree(reader, options, body);
            case MONITORS:
                return monitors(reader, options, body);
            case THREAD_DUMP:
                return threadDump(reader, options, body);
            case LOCK_GRAPH:
                return lockGraph(reader, options, body);
            case FLAME:
                return flame(reader, format, options, body);
            default:
                return EXIT_USAGE;
        }
    }

    // ---------------- Heap views ----------------

    /**
     * Biggest Objects and Class Histogram share the same DominatorTree computation.
     *
     * <p>Dominator computation takes tens of seconds on multi-million-object heaps, and sharing the
     * cached tree guarantees that retained sizes across both views are consistent for CI cross-checks.
     */
    private static int heapView(SnapshotReader reader, boolean biggestObjects,
                                Options options, StringBuilder body) throws IOException {
        if (!reader.hasSection(VlxFormat.SECTION_HEAP_OBJECTS)) {
            options.err.println("No heap data in this snapshot");
            return EXIT_NO_DATA;
        }
        try (HeapGraph heap = reader.heapGraph()) {
            if (heap.objectCount() == 0) {
                options.err.println("Heap in this snapshot contains zero objects");
                return EXIT_NO_DATA;
            }
            // Reuse the disk-backed DominatorTree cache across repeated CI export invocations.
            try (DominatorTree dom = DominatorTreeCache.open(heap, options.snapshot())) {
                CsvWriter csv = new CsvWriter(new StringBuilderWriter(body));
                if (biggestObjects) {
                    return biggestObjects(heap, dom, csv, options);
                }
                return classHistogram(heap, dom, csv, options);
            }
        }
    }

    private static int biggestObjects(HeapGraph heap, DominatorTree dom, CsvWriter csv,
                                      Options options) throws IOException {
        // Use top-level dominators (direct children of the super-root): they are mutually disjoint,
        // so their retained sizes can be compared side-by-side without parent/child overlap.
        int[] top = dom.topLevelObjects();
        if (top.length == 0) {
            options.err.println("No reachable objects in heap; biggest-objects view is empty");
            return EXIT_NO_DATA;
        }
        long totalReachable = dom.totalReachableSize();
        csv.row("rank", "object_id", "class_name", "shallow_size_bytes",
                "retained_size_bytes", "retained_percent", "dominated_child_count", "gc_root");
        int rows = options.rowCount(top.length);
        for (int i = 0; i < rows; i++) {
            int oid = top[i];
            csv.row(i + 1, oid, heap.classes().displayName(heap.classIdOf(oid)),
                    heap.shallowSizeOf(oid), dom.retainedSize(oid),
                    CsvWriter.percent(dom.retainedSize(oid), totalReachable),
                    dom.childCountOf(oid), heap.isGcRoot(oid) ? "true" : "false");
        }
        csv.flush();
        return EXIT_OK;
    }

    private static int classHistogram(HeapGraph heap, DominatorTree dom, CsvWriter csv,
                                      Options options) throws IOException {
        ClassHistogram histogram = ClassHistogram.compute(heap, dom);
        List<ClassHistogram.Entry> entries = histogram.entries();
        if (entries.isEmpty()) {
            options.err.println("No objects in heap; class-histogram view is empty");
            return EXIT_NO_DATA;
        }
        long totalShallow = histogram.totalShallowSize();
        csv.row("rank", "class_name", "instance_count", "shallow_size_bytes",
                "average_shallow_size_bytes", "retained_size_sum_bytes", "shallow_percent");
        int rows = options.rowCount(entries.size());
        List<ClassHistogram.Entry> top = histogram.topByShallow(rows);
        for (int i = 0; i < top.size(); i++) {
            ClassHistogram.Entry e = top.get(i);
            csv.row(i + 1, e.className(), e.instanceCount(), e.shallowSize(),
                    e.averageShallowSize(), e.retainedSizeSum(),
                    CsvWriter.percent(e.shallowSize(), totalShallow));
        }
        csv.flush();
        return EXIT_OK;
    }

    // ---------------- CPU views ----------------

    private static int hotspots(SnapshotReader reader, Options options, StringBuilder body)
            throws IOException {
        CpuSampleCursor cpu = reader.cpuSamples();
        if (cpu.size() == 0) {
            options.err.println("No CPU samples in this snapshot");
            return EXIT_NO_DATA;
        }
        CallTreeOptions treeOptions = CallTreeOptions.defaults();
        HotSpotAnalyzer analyzer = new HotSpotAnalyzer(reader.methods(), reader.stacks());
        List<HotSpot> hotspots = analyzer.analyze(cpu, treeOptions, options.limit);
        if (hotspots.isEmpty()) {
            options.err.println("No CPU samples resolved to a method; hotspots view is empty");
            return EXIT_NO_DATA;
        }
        // Use total filtered sample weight rather than the sum of truncated top-N rows,
        // otherwise a small -n would artificially inflate the top entry toward 100%.
        long denominator = new CallTreeBuilder(reader.methods(), reader.stacks())
                .filteredWeight(cpu, treeOptions);

        CsvWriter csv = new CsvWriter(new StringBuilderWriter(body));
        csv.row("rank", "method", "self_time_ns", "total_time_ns", "sample_count",
                "self_percent", "total_percent");
        for (int i = 0; i < hotspots.size(); i++) {
            HotSpot h = hotspots.get(i);
            csv.row(i + 1, h.label(), h.selfTime(), h.totalTime(), h.sampleCount(),
                    CsvWriter.percent(h.selfTime(), denominator),
                    CsvWriter.percent(h.totalTime(), denominator));
        }
        csv.flush();
        return EXIT_OK;
    }

    /**
     * Flatten the Call Tree into a table.
     *
     * <p>Each row carries {@code parent_row} pointing to the 1-based row number of its parent node
     * in this output (or {@code 0} for root nodes), allowing downstream scripts to reconstruct the
     * hierarchy without fragile indentation parsing or orphaned rows after {@code -n} truncation.
     */
    private static int callTree(SnapshotReader reader, Options options, StringBuilder body)
            throws IOException {
        CpuSampleCursor cpu = reader.cpuSamples();
        if (cpu.size() == 0) {
            options.err.println("No CPU samples in this snapshot");
            return EXIT_NO_DATA;
        }
        CallTreeOptions treeOptions = CallTreeOptions.defaults();
        CallTree tree = CallTreeBuilder.build(reader, treeOptions);
        if (tree.nodeCount() == 0) {
            options.err.println("Could not build a Call Tree from CPU samples");
            return EXIT_NO_DATA;
        }
        tree.sortChildren(treeOptions.metric());

        long denominator = tree.totalTime();
        CsvWriter csv = new CsvWriter(new StringBuilderWriter(body));
        csv.row("row", "parent_row", "depth", "method", "self_time_ns", "total_time_ns",
                "sample_count", "total_percent");

        // Iterative pre-order traversal with an explicit stack so deep call stacks never overflow.
        Map<Integer, Integer> rowOfNode = new HashMap<>();
        int[] stack = new int[Math.max(64, tree.nodeCount())];
        int sp = 0;
        int[] roots = tree.roots();
        for (int i = roots.length - 1; i >= 0; i--) {
            stack[sp++] = roots[i];
        }
        int row = 0;
        int cap = options.limit > 0 ? options.limit : Integer.MAX_VALUE;
        while (sp > 0 && row < cap) {
            int node = stack[--sp];
            row++;
            rowOfNode.put(node, row);
            int parent = tree.parentOf(node);
            csv.row(row, parent < 0 ? 0 : rowOfNode.getOrDefault(parent, 0),
                    tree.depthOf(node), tree.label(node), tree.selfTime(node),
                    tree.totalTime(node), tree.sampleCount(node),
                    CsvWriter.percent(tree.totalTime(node), denominator));

            int[] children = tree.childrenOf(node);
            if (sp + children.length > stack.length) {
                stack = java.util.Arrays.copyOf(stack,
                        Math.max(sp + children.length, stack.length * 2));
            }
            for (int i = children.length - 1; i >= 0; i--) {
                stack[sp++] = children[i];
            }
        }
        csv.flush();
        return EXIT_OK;
    }

    private static int flame(SnapshotReader reader, String format, Options options,
                             StringBuilder body) throws IOException {
        CpuSampleCursor cpu = reader.cpuSamples();
        if (cpu.size() == 0) {
            options.err.println("No CPU samples in this snapshot");
            return EXIT_NO_DATA;
        }
        if ("collapsed".equals(format)) {
            return collapsed(reader, options, body);
        }
        CallTree tree = CallTreeBuilder.build(reader, CallTreeOptions.defaults());
        if (tree.nodeCount() == 0) {
            options.err.println("Could not build a Call Tree from CPU samples for Flame Graph");
            return EXIT_NO_DATA;
        }
        tree.sortChildren(io.vlinx.profiler.engine.TimeMetric.TOTAL);
        FlameGraph graph = FlameGraphBuilder.build(tree);
        if (graph.rectCount() == 0 || graph.totalWidth() <= 0) {
            options.err.println("Call Tree total time is zero; Flame Graph has zero width");
            return EXIT_NO_DATA;
        }
        FlameSvgRenderer.render(graph, reader.meta(), options.width, options.minWidthPercent, body);
        return EXIT_OK;
    }

    /** Collapsed stacks ({@code bottom;middle;top weight_ns} per line) for speedscope or flamegraph.pl. */
    private static int collapsed(SnapshotReader reader, Options options, StringBuilder body) {
        var methods = reader.methods();
        StackTree stacks = reader.stacks();
        CpuSampleCursor cpu = reader.cpuSamples();
        Map<String, Long> folded = new HashMap<>();
        StringBuilder line = new StringBuilder(512);
        cpu.reset();
        while (cpu.next()) {
            int stackId = cpu.stackId();
            if (stackId < 0) {
                continue;
            }
            int[] frames = stacks.walkStack(stackId);
            if (frames.length == 0) {
                continue;
            }
            line.setLength(0);
            for (int i = frames.length - 1; i >= 0; i--) {
                if (line.length() > 0) {
                    line.append(';');
                }
                int m = frames[i];
                line.append(methods.className(m).replace('/', '.'))
                        .append('.').append(methods.methodName(m));
            }
            folded.merge(line.toString(), cpu.weightNanos(), Long::sum);
        }
        if (folded.isEmpty()) {
            options.err.println("No valid call stacks in CPU samples");
            return EXIT_NO_DATA;
        }
        // Sort deterministically so repeated exports of the same snapshot are byte-identical for CI diffs.
        List<String> keys = new ArrayList<>(folded.keySet());
        keys.sort(null);
        for (String key : keys) {
            body.append(key).append(' ').append(folded.get(key)).append('\n');
        }
        return EXIT_OK;
    }

    // ---------------- Monitor contention ----------------

    /**
     * Aggregate monitor events by {@code (monitor class, event kind)}.
     *
     * <p>Grouping by monitor class rather than object instance prevents code paths that allocate
     * a fresh lock per task from fragmenting into thousands of single-event rows.
     */
    private static int monitors(SnapshotReader reader, Options options, StringBuilder body)
            throws IOException {
        MonitorEventCursor events = reader.monitorEvents();
        if (events.count() == 0) {
            options.err.println("No monitor events in this snapshot");
            return EXIT_NO_DATA;
        }
        ClassTable classes = reader.classes();
        Map<Long, Bucket> buckets = new HashMap<>();
        events.reset();
        while (events.next()) {
            long key = ((long) events.eventType() << 32) | (events.monitorClassId() & 0xFFFFFFFFL);
            Bucket bucket = buckets.computeIfAbsent(key,
                    k -> new Bucket(events.monitorClassId(), events.eventType()));
            bucket.add(events.durationNanos(), events.threadId());
        }
        if (buckets.isEmpty()) {
            options.err.println("No monitor events resolved to a monitor class");
            return EXIT_NO_DATA;
        }
        List<Bucket> sorted = new ArrayList<>(buckets.values());
        sorted.sort((a, b) -> {
            int cmp = Long.compare(b.totalNanos, a.totalNanos);
            return cmp != 0 ? cmp : Integer.compare(a.classId, b.classId);
        });

        long grandTotal = 0;
        for (Bucket b : sorted) {
            grandTotal += b.totalNanos;
        }

        CsvWriter csv = new CsvWriter(new StringBuilderWriter(body));
        csv.row("rank", "monitor_class", "event_kind", "event_count", "total_time_ns",
                "max_time_ns", "average_time_ns", "thread_count", "total_percent");
        int rows = options.rowCount(sorted.size());
        for (int i = 0; i < rows; i++) {
            Bucket b = sorted.get(i);
            csv.row(i + 1, className(classes, b.classId), kindName(b.eventType), b.count,
                    b.totalNanos, b.maxNanos, b.count == 0 ? 0 : b.totalNanos / b.count,
                    b.threads.size(), CsvWriter.percent(b.totalNanos, grandTotal));
        }
        csv.flush();
        return EXIT_OK;
    }

    // ---------------- Thread Dumps ----------------

    /**
     * Export a single Thread Dump with identical call stacks grouped into one row per group.
     *
     * <p>Grouping threads by identical stack trace matches the UI view and condenses dozens of
     * idle or blocked pool threads standing at the same frame into a handful of readable rows.
     */
    private static int threadDump(SnapshotReader reader, Options options, StringBuilder body)
            throws IOException {
        ThreadDumps dumps = reader.threadDumps();
        if (dumps.count() == 0) {
            options.err.println("No thread dumps in this snapshot. Capture dumps via a trigger, "
                    + "e.g. trigger=on=timer;interval=10s;do=threadDump");
            return EXIT_NO_DATA;
        }
        int index = options.dumpIndex();
        if (index < 0 || index >= dumps.count()) {
            options.err.println("Thread dump #" + index + " does not exist in this snapshot (total: "
                    + dumps.count() + ")");
            return EXIT_NO_DATA;
        }
        ThreadDumps.Dump dump = dumps.get(index);
        ThreadTable threads = reader.threads();
        StackTree stacks = reader.stacks();
        MethodTable methods = reader.methods();

        // Group by stack node ID; StackTree already deduplicates identical call paths to the same ID.
        Map<Integer, List<ThreadDumps.Entry>> byStack = new LinkedHashMap<>();
        for (ThreadDumps.Entry e : dump.entries()) {
            byStack.computeIfAbsent(e.stackId(), k -> new ArrayList<>()).add(e);
        }
        List<Map.Entry<Integer, List<ThreadDumps.Entry>>> sorted =
                new ArrayList<>(byStack.entrySet());
        sorted.sort((a, b) -> {
            int cmp = Integer.compare(b.getValue().size(), a.getValue().size());
            return cmp != 0 ? cmp : Integer.compare(a.getKey(), b.getKey());
        });

        CsvWriter csv = new CsvWriter(new StringBuilderWriter(body));
        csv.row("rank", "thread_count", "stack_top", "threads", "waiting_on", "holding");
        int rows = options.rowCount(sorted.size());
        for (int i = 0; i < rows; i++) {
            List<ThreadDumps.Entry> members = sorted.get(i).getValue();
            csv.row(i + 1, members.size(), stackTop(stacks, methods, sorted.get(i).getKey()),
                    joinNames(threads, members), joinWaiting(members), joinHeld(members));
        }
        csv.flush();
        return EXIT_OK;
    }

    private static String stackTop(StackTree stacks, MethodTable methods, int stackId) {
        if (stackId < 0 || stackId >= stacks.nodeCount()) {
            return "";
        }
        int method = stacks.topMethod(stackId);
        if (method < 0 || method >= methods.size()) {
            return "";
        }
        return methods.dottedClassName(method) + "." + methods.methodName(method);
    }

    private static String joinNames(ThreadTable threads, List<ThreadDumps.Entry> members) {
        StringBuilder sb = new StringBuilder();
        for (ThreadDumps.Entry e : members) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(e.threadId() >= 0 && e.threadId() < threads.size()
                    ? threads.name(e.threadId()) : "#" + e.threadId());
        }
        return sb.toString();
    }

    private static String joinWaiting(List<ThreadDumps.Entry> members) {
        StringBuilder sb = new StringBuilder();
        for (ThreadDumps.Entry e : members) {
            if (e.waitObjectId() == 0) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(e.waitObjectId());
        }
        return sb.toString();
    }

    private static String joinHeld(List<ThreadDumps.Entry> members) {
        StringBuilder sb = new StringBuilder();
        for (ThreadDumps.Entry e : members) {
            for (ThreadDumps.HeldLock lock : e.held()) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(lock.objectId());
            }
        }
        return sb.toString();
    }

    // ---------------- Monitor History Graph ----------------

    /**
     * Edges of the monitor contention graph: {@code blocked}, {@code waited}, and {@code held}.
     *
     * <p>Follows the exact same semantics as the server endpoint {@code /monitors/graph}, including
     * inferring {@code held} edges from the owner thread recorded on contended {@code blocked}
     * events (uncontended locks do not appear).
     */
    private static int lockGraph(SnapshotReader reader, Options options, StringBuilder body)
            throws IOException {
        MonitorEventCursor events = reader.monitorEvents();
        if (events.count() == 0) {
            options.err.println("No monitor events in this snapshot");
            return EXIT_NO_DATA;
        }
        ClassTable classes = reader.classes();
        ThreadTable threads = reader.threads();
        Map<String, Edge> edges = new LinkedHashMap<>();
        events.reset();
        while (events.next()) {
            boolean blocked = events.eventType() != VlxFormat.MONITOR_EVENT_WAITED;
            String monitor = className(classes, events.monitorClassId()) + "#"
                    + events.monitorObjectId();
            addEdge(edges, blocked ? "blocked" : "waited", events.threadId(), monitor,
                    events.durationNanos());
            if (blocked && events.ownerThreadId() >= 0) {
                addEdge(edges, "held", events.ownerThreadId(), monitor, events.durationNanos());
            }
        }
        List<Edge> sorted = new ArrayList<>(edges.values());
        sorted.sort((a, b) -> {
            int cmp = Long.compare(b.totalNanos, a.totalNanos);
            return cmp != 0 ? cmp : Long.compare(b.count, a.count);
        });

        CsvWriter csv = new CsvWriter(new StringBuilderWriter(body));
        csv.row("rank", "edge_kind", "thread", "monitor", "event_count",
                "total_time_ns", "max_time_ns");
        int rows = options.rowCount(sorted.size());
        for (int i = 0; i < rows; i++) {
            Edge e = sorted.get(i);
            csv.row(i + 1, e.kind,
                    e.threadId >= 0 && e.threadId < threads.size()
                            ? threads.name(e.threadId) : "#" + e.threadId,
                    e.monitor, e.count, e.totalNanos, e.maxNanos);
        }
        csv.flush();
        return EXIT_OK;
    }

    private static void addEdge(Map<String, Edge> edges, String kind, int threadId,
                                String monitor, long nanos) {
        Edge edge = edges.computeIfAbsent(kind + "|" + threadId + "|" + monitor,
                k -> new Edge(kind, threadId, monitor));
        edge.count++;
        edge.totalNanos += nanos;
        if (nanos > edge.maxNanos) {
            edge.maxNanos = nanos;
        }
    }

    private static final class Edge {
        final String kind;
        final int threadId;
        final String monitor;
        long count;
        long totalNanos;
        long maxNanos;

        Edge(String kind, int threadId, String monitor) {
            this.kind = kind;
            this.threadId = threadId;
            this.monitor = monitor;
        }
    }

    private static String className(ClassTable classes, int classId) {
        if (classId < 0 || classId >= classes.size()) {
            return "unknown";
        }
        return classes.displayName(classId);
    }

    /** Fixed English event kind identifiers so CI filters remain locale-independent. */
    private static String kindName(int eventType) {
        if (eventType == VlxFormat.MONITOR_EVENT_BLOCKED) {
            return "blocked";
        }
        if (eventType == VlxFormat.MONITOR_EVENT_WAITED) {
            return "waited";
        }
        return "type-" + eventType;
    }

    private static final class Bucket {
        final int classId;
        final int eventType;
        final java.util.HashSet<Integer> threads = new java.util.HashSet<>();
        long count;
        long totalNanos;
        long maxNanos;

        Bucket(int classId, int eventType) {
            this.classId = classId;
            this.eventType = eventType;
        }

        void add(long nanos, int threadId) {
            count++;
            totalNanos += nanos;
            if (nanos > maxNanos) {
                maxNanos = nanos;
            }
            threads.add(threadId);
        }
    }

    // ---------------- Helpers ----------------

    private record Options(int limit, int width, int dumpIndex, double minWidthPercent,
                           PrintStream err, java.nio.file.Path snapshot) {

        /** Passing 0 or a negative value to {@code -n} exports all available rows. */
        int rowCount(int available) {
            return limit > 0 ? Math.min(limit, available) : available;
        }
    }

    /**
     * View identifier, human-readable HTML title and description, and supported output formats.
     *
     * <p>Titles and descriptions are rendered only in HTML output; CSV and XML omit extra prose
     * headers so automated parsers see pure structured data.
     */
    private enum View {
        BIGGEST_OBJECTS("biggest-objects", "Biggest Objects",
                "Ranked by retained size: total memory freed if the object is collected", "csv", "csv", "xml", "html"),
        CLASS_HISTOGRAM("class-histogram", "Class Histogram",
                "Instance count and memory usage grouped by class", "csv", "csv", "xml", "html"),
        HOTSPOTS("hotspots", "CPU Hot Spots",
                "Ranked by self time: CPU time spent directly inside each method", "csv", "csv", "xml", "html"),
        CALL_TREE("call-tree", "Call Tree",
                "Flattened call tree where parent_row points to the parent row number in this table", "csv", "csv", "xml", "html"),
        MONITORS("monitors", "Monitor Contention",
                "Aggregated by monitor class so short-lived lock instances do not fragment contention",
                "csv", "csv", "xml", "html"),
        THREAD_DUMP("thread-dump", "Thread Dump",
                "Threads sharing an identical call stack grouped into a single row", "csv", "csv", "xml", "html"),
        LOCK_GRAPH("lock-graph", "Monitor History Graph",
                "Blocked, waited, and held edges between threads and monitors with counts and durations", "csv", "csv", "xml", "html"),
        FLAME("flame", "CPU Flame Graph",
                "Horizontal width represents time share and vertical height represents call depth; click a frame to zoom", "svg", "svg", "collapsed", "html"),
        CPU_PROFILE("cpu-profile", "CPU Profile (OTLP)",
                "Full CPU profile exported as an OpenTelemetry profiles signal for backends such as Grafana Pyroscope",
                "otlp", "otlp", "otlp-json");

        final String name;
        final String title;
        final String note;
        final String defaultFormat;
        final String[] formats;

        View(String name, String title, String note, String defaultFormat, String... formats) {
            this.name = name;
            this.title = title;
            this.note = note;
            this.defaultFormat = defaultFormat;
            this.formats = formats;
        }

        boolean supports(String format) {
            for (String f : formats) {
                if (f.equals(format)) {
                    return true;
                }
            }
            return false;
        }

        static View byName(String name) {
            for (View v : values()) {
                if (v.name.equals(name)) {
                    return v;
                }
            }
            return null;
        }

        static String names() {
            StringBuilder sb = new StringBuilder();
            for (View v : values()) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(v.name);
            }
            return sb.toString();
        }
    }

    /** Options that consume the next token as their value rather than as the snapshot path. */
    private static final java.util.Set<String> VALUED_OPTIONS = java.util.Set.of(
            "--view", "--format", "-o", "--output", "-n", "--width", "--min-width", "--dump");

    /**
     * Find the positional snapshot path: the first non-flag token that is not an option's value.
     *
     * <p>Simply picking the first non-dash token would misinterpret {@code flame} as the file path
     * in invocations like {@code vlx export --view flame app.vlxsnap}.
     */
    private static String snapshotPath(String[] args) {
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (VALUED_OPTIONS.contains(arg)) {
                i++;
                continue;
            }
            if (!arg.startsWith("-")) {
                return arg;
            }
        }
        return null;
    }

    private static String describe(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private static void debugTrace(Throwable e, PrintStream err) {
        if (System.getenv("VLX_DEBUG") != null) {
            e.printStackTrace(err);
        }
    }

    /** Unsynchronized {@link Writer} backed directly by a {@link StringBuilder}. */
    private static final class StringBuilderWriter extends Writer {
        private final StringBuilder sb;

        StringBuilderWriter(StringBuilder sb) {
            this.sb = sb;
        }

        @Override
        public void write(char[] buf, int off, int len) {
            sb.append(buf, off, len);
        }

        @Override
        public void write(String str) {
            sb.append(str);
        }

        @Override
        public void write(int c) {
            sb.append((char) c);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    /** Wrapper that flushes without closing {@code System.out} when used with try-with-resources. */
    private static final class UncloseableStream extends OutputStream {
        private final OutputStream target;

        UncloseableStream(OutputStream target) {
            this.target = target;
        }

        @Override
        public void write(int b) throws IOException {
            target.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            target.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            target.flush();
        }

        @Override
        public void close() throws IOException {
            target.flush();
        }
    }

    static void printUsage(PrintStream err) {
        err.println("""
                Export a snapshot view to a file or stdout without starting a server or UI.

                Usage: vprof export <snapshot> --view <view> [options]

                Views
                  biggest-objects    Top dominator objects ranked by retained size      CSV / XML / HTML
                  class-histogram    Class histogram ranked by shallow size             CSV / XML / HTML
                  hotspots           CPU Hot Spots ranked by self time                  CSV / XML / HTML
                  call-tree          Flattened Call Tree with parent_row references     CSV / XML / HTML
                  monitors           Monitor contention aggregated by monitor class     CSV / XML / HTML
                  thread-dump        Thread Dump grouped by identical stack trace       CSV / XML / HTML
                  lock-graph         Monitor history graph edges                        CSV / XML / HTML
                  flame              CPU Flame Graph                                    SVG / collapsed / HTML
                  cpu-profile        Full CPU profile in OpenTelemetry format           OTLP / OTLP-JSON

                Formats
                  csv                Stable column names and raw base units for scripts
                  xml                Deterministic schema for CI baselines (no timestamps or paths)
                  html               Self-contained single-file HTML report for offline viewing
                  svg / collapsed    Flame Graph specific formats
                  otlp               OpenTelemetry profiles protobuf binary
                  otlp-json          Single-line OTLP/JSON encoding of OpenTelemetry profiles

                Options
                  -o, --output <file>   Output file path (default: write to stdout)
                  --format <format>     csv, xml, html, svg, collapsed, otlp, or otlp-json
                  -n <rows>             Maximum rows to export (default: 200; 0 exports all)
                  --dump <index>        0-based Thread Dump index for thread-dump view (default: 0)
                  --width <px>          SVG canvas width in pixels (default: 1200)
                  --min-width <pct>     Minimum frame width percentage in SVG (default: 0.1)

                Exit codes
                  0  Export succeeded
                  1  Invalid command-line arguments
                  2  Snapshot could not be read
                  3  Snapshot read, but the requested view contains no data
                  4  Failed to write output

                Exported data is written strictly to stdout; messages and summaries go to stderr.

                Examples
                  vprof export app.vlxsnap --view biggest-objects -o objects.csv
                  vprof export app.vlxsnap --view flame -o flame.svg
                  vprof export app.vlxsnap --view hotspots --format html -o hotspots.html
                  vprof export app.vlxsnap --view hotspots --format xml -o hotspots.xml
                  vprof export app.vlxsnap --view hotspots -n 50 | column -s, -t
                  vprof export app.vlxsnap --view cpu-profile -o cpu.otlp.pb
                  vprof export app.vlxsnap --view cpu-profile --format otlp-json -o cpu.otlp.json
                """);
    }
}
