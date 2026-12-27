package io.vlinx.profiler.cli;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioral tests for {@link ExportCommand}.
 *
 * <p>Assertions focus on the three contracts downstream scripts depend on: <b>distinct exit codes</b>,
 * <b>stdout carrying strictly exported data</b>, and <b>verbatim CSV headers</b>. Changing a column
 * name such as {@code self_time_ns} to {@code selfTime} would silently break historical CI baselines
 * that default missing columns to zero.
 */
class ExportCommandTest {

    @TempDir
    static Path dir;

    private static Path full;
    private static Path cpuOnly;

    /*
     * Hand-calculated synthetic snapshot fixture:
     *
     * CPU: two samples with stack [App.main -> Service.handle], weighted 10 ms and 20 ms.
     *      Service.handle self=30 ms total=30 ms; App.main self=0 total=30 ms.
     *
     * Heap: object 0 is a GC root referencing 1 and 2; 1 references 3. Shallow sizes 16/32/64/128.
     *       retained(0)=240, retained(1)=160, retained(2)=64, retained(3)=128.
     *       Biggest Objects has only object 0 as the sole top-level dominator.
     *
     * Monitors: one blocked event on com/example/Lock lasting 5 ms.
     */
    private static final long MS = 1_000_000L;

    @BeforeAll
    static void writeSnapshots() throws IOException {
        full = dir.resolve("full.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(full)) {
            int stack = fillCpu(w);
            fillHeap(w);
            fillMonitors(w, stack);
            fillThreadDump(w, stack);
        }
        cpuOnly = dir.resolve("cpu-only.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(cpuOnly)) {
            fillCpu(w);
        }
    }

    private static int fillCpu(SnapshotWriter w) throws IOException {
        w.putMeta("jvm.version", "21.0.10");
        w.putMeta("process.name", "synthetic");
        w.setBaseNanos(0);
        int main = w.internMethod("com/example/App", "main", "([Ljava/lang/String;)V", "App.java", 0);
        int handle = w.internMethod("com/example/Service", "handle", "()V", "Service.java", 0);
        w.addThread("main", "main", 1, 0, 0);
        int stack = w.internStack(new int[]{handle, main}, new int[]{20, 10});
        try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
            cpu.add(10 * MS, 0, stack, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
            cpu.add(20 * MS, 0, stack, VlxFormat.THREAD_STATE_RUNNABLE, 20 * MS);
        }
        return stack;
    }

    private static void fillHeap(SnapshotWriter w) throws IOException {
        // Embed a comma in one class name to verify RFC 4180 CSV quoting.
        int node = w.internClass("com/example/Node", null, 0, -1, 0);
        int weird = w.internClass("com/example/Odd,Name", null, 0, -1, 0);
        int field = w.internString("next");
        int[] classOf = {node, node, weird, node};
        long[] shallow = {16, 32, 64, 128};
        int[][] refs = {{1, 2}, {3}, {}, {}};
        try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(classOf.length)) {
            long start = 0;
            for (int i = 0; i < classOf.length; i++) {
                ow.add(classOf[i], shallow[i], start, refs[i].length,
                        i == 0 ? HeapGraph.FLAG_GC_ROOT : 0);
                start += refs[i].length;
            }
        }
        try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(3)) {
            for (int[] outs : refs) {
                for (int target : outs) {
                    rw.add(target, VlxFormat.REF_FIELD, field);
                }
            }
        }
        try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
            rr.add(0, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
        }
    }

    private static void fillMonitors(SnapshotWriter w, int stack) throws IOException {
        int lock = w.internClass("com/example/Lock", null, 16, -1, 0);
        try (SnapshotWriter.MonitorEventWriter mon = w.beginMonitorEvents()) {
            mon.add(12 * MS, VlxFormat.MONITOR_EVENT_BLOCKED, 0, 0, lock, 7, 5 * MS, stack);
        }
    }

    /*
     * Hand-crafted Thread Dump: three threads share the same Java stack (one group) and two have
     * no Java frames (a second group). Thread 0 holds monitor #7 while two threads block on it.
     */
    private static void fillThreadDump(SnapshotWriter w, int stack) throws IOException {
        int lock = w.internClass("com/example/Lock", null, 16, -1, 0);
        w.addThread("worker-1", "pool", 2, 0, 0);
        w.addThread("worker-2", "pool", 3, 0, 0);
        w.addThread("native-1", "main", 4, 0, 0);
        w.addThread("native-2", "main", 5, 0, 0);
        try (SnapshotWriter.ThreadDumpWriter d = w.beginThreadDumps()) {
            d.beginDump(30 * MS, w.internString("periodic dump"), 1, 3);
            d.addEntry(0, stack, VlxFormat.THREAD_STATE_RUNNABLE, 0, 0, -1, -1,
                    new long[]{7}, new int[]{lock});
            d.addEntry(1, stack, VlxFormat.THREAD_STATE_BLOCKED, 0, 7, lock, 0, null, null);
            d.addEntry(2, stack, VlxFormat.THREAD_STATE_BLOCKED, 0, 7, lock, 0, null, null);
            d.addEntry(3, -1, VlxFormat.THREAD_STATE_RUNNABLE, 0, 0, -1, -1, null, null);
            d.addEntry(4, -1, VlxFormat.THREAD_STATE_RUNNABLE, 0, 0, -1, -1, null, null);
            d.endDump();
        }
    }

    // ---------------- Exit codes ----------------

    @Test
    void successfulExportReturnsZero() {
        Run run = run("--view", "hotspots", full.toString());
        assertEquals(ExportCommand.EXIT_OK, run.code);
        assertFalse(run.out.isEmpty());
    }

    @Test
    void missingSnapshotReturnsTwo() {
        Run run = run(dir.resolve("missing.vlxsnap").toString(), "--view", "hotspots");
        assertEquals(ExportCommand.EXIT_SNAPSHOT, run.code);
        assertTrue(run.out.isEmpty(), "stdout must be empty when snapshot cannot be read");
        assertTrue(run.err.contains("Snapshot file not found"));
    }

    @Test
    void invalidSnapshotFileAlsoReturnsTwo() throws IOException {
        Path junk = dir.resolve("junk.bin");
        Files.writeString(junk, "not a snapshot");
        Run run = run(junk.toString(), "--view", "hotspots");
        assertEquals(ExportCommand.EXIT_SNAPSHOT, run.code);
        assertTrue(run.out.isEmpty());
    }

    @Test
    void viewWithoutDataReturnsThree() {
        // cpu-only has no heap section, so heap views must report EXIT_NO_DATA rather than EXIT_SNAPSHOT.
        Run run = run(cpuOnly.toString(), "--view", "biggest-objects");
        assertEquals(ExportCommand.EXIT_NO_DATA, run.code);
        assertTrue(run.out.isEmpty(), "stdout must not emit a partial table when data is absent");
    }

    @Test
    void missingMonitorEventsAlsoReturnsThree() {
        Run run = run(cpuOnly.toString(), "--view", "monitors");
        assertEquals(ExportCommand.EXIT_NO_DATA, run.code);
    }

    @Test
    void unknownViewNameReturnsOne() {
        Run run = run(full.toString(), "--view", "no-such-view");
        assertEquals(ExportCommand.EXIT_USAGE, run.code);
        assertTrue(run.err.contains("Available views"));
    }

    @Test
    void missingViewOptionReturnsOne() {
        Run run = run(full.toString());
        assertEquals(ExportCommand.EXIT_USAGE, run.code);
    }

    @Test
    void unsupportedFormatForViewReturnsOne() {
        Run run = run(full.toString(), "--view", "hotspots", "--format", "svg");
        assertEquals(ExportCommand.EXIT_USAGE, run.code);
    }

    @Test
    void unwritableOutputReturnsFour() {
        // Use an existing regular file as a parent directory so createDirectories fails deterministically.
        Run run = run(full.toString(), "--view", "hotspots",
                "-o", full.resolve("subdir/x.csv").toString());
        assertEquals(ExportCommand.EXIT_OUTPUT, run.code);
    }

    // ---------------- Frozen CSV headers ----------------

    @Test
    void csvHeadersRemainFrozenAcrossAllViews() {
        assertEquals("rank,object_id,class_name,shallow_size_bytes,retained_size_bytes,"
                        + "retained_percent,dominated_child_count,gc_root",
                header(run("--view", "biggest-objects", full.toString())));
        assertEquals("rank,class_name,instance_count,shallow_size_bytes,"
                        + "average_shallow_size_bytes,retained_size_sum_bytes,shallow_percent",
                header(run("--view", "class-histogram", full.toString())));
        assertEquals("rank,method,self_time_ns,total_time_ns,sample_count,"
                        + "self_percent,total_percent",
                header(run("--view", "hotspots", full.toString())));
        assertEquals("row,parent_row,depth,method,self_time_ns,total_time_ns,"
                        + "sample_count,total_percent",
                header(run("--view", "call-tree", full.toString())));
        assertEquals("rank,monitor_class,event_kind,event_count,total_time_ns,max_time_ns,"
                        + "average_time_ns,thread_count,total_percent",
                header(run("--view", "monitors", full.toString())));
        assertEquals("rank,thread_count,stack_top,threads,waiting_on,holding",
                header(run("--view", "thread-dump", full.toString())));
        assertEquals("rank,edge_kind,thread,monitor,event_count,total_time_ns,max_time_ns",
                header(run("--view", "lock-graph", full.toString())));
    }

    @Test
    void threadDumpExportsGroupedStacks() {
        List<String> rows = rows(run("--view", "thread-dump", full.toString()));
        assertEquals(2, rows.size(), "three threads sharing a stack plus two without Java frames");

        String[] first = rows.get(0).split(",");
        assertEquals("3", first[1]);
        assertEquals("com.example.Service.handle", first[2]);
        assertTrue(first[3].contains("worker-1") && first[3].contains("worker-2"));

        String[] second = rows.get(1).split(",");
        assertEquals("2", second[1]);
        assertEquals("", second[2], "threads without Java frames must have an empty stack_top");
    }

    @Test
    void lockGraphExportsContentionAndOwnershipEdges() {
        List<String> rows = rows(run("--view", "lock-graph", full.toString()));
        // Fixture has one blocked event owned by thread 0, yielding two edges: blocked and held.
        assertEquals(2, rows.size());
        assertTrue(rows.stream().anyMatch(r -> r.contains(",blocked,")));
        assertTrue(rows.stream().anyMatch(r -> r.contains(",held,")));
    }

    @Test
    void missingThreadDumpsReturnsThree() {
        Run run = run(cpuOnly.toString(), "--view", "thread-dump");
        assertEquals(ExportCommand.EXIT_NO_DATA, run.code);
        assertTrue(run.out.isEmpty());
        assertTrue(run.err.contains("No thread dumps"));
    }

    @Test
    void outOfRangeThreadDumpIndexReturnsThree() {
        Run run = run(full.toString(), "--view", "thread-dump", "--dump", "9");
        assertEquals(ExportCommand.EXIT_NO_DATA, run.code);
        assertTrue(run.err.contains("total: 1"));
    }

    // ---------------- Computed metrics ----------------

    @Test
    void biggestObjectsReportsRetainedSize() {
        List<String> rows = rows(run("--view", "biggest-objects", full.toString()));
        assertEquals(1, rows.size(), "object 0 is the sole top-level dominator");
        String[] cells = rows.get(0).split(",");
        assertEquals("1", cells[0]);
        assertEquals("0", cells[1]);
        assertEquals("com.example.Node", cells[2]);
        assertEquals("16", cells[3], "shallow size");
        assertEquals("240", cells[4], "retained size = 16+32+64+128");
        assertEquals("true", cells[7], "object 0 is a GC root");
    }

    @Test
    void hotSpotsReportsSelfTimeInNanoseconds() {
        List<String> rows = rows(run("--view", "hotspots", full.toString()));
        String[] first = rows.get(0).split(",");
        assertEquals("com.example.Service.handle()", first[1]);
        assertEquals("30000000", first[2], "10 ms + 20 ms samples both attributed to top frame");
        assertEquals("30000000", first[3]);
        assertEquals("2", first[4]);
        assertEquals("100.00", first[5]);
    }

    @Test
    void callTreeParentRowReferencesParentLine() {
        List<String> rows = rows(run("--view", "call-tree", full.toString()));
        assertEquals(2, rows.size());
        assertEquals("1,0,0,com.example.App.main(),0,30000000,2,100.00", rows.get(0));
        assertEquals("2,1,1,com.example.Service.handle(),30000000,30000000,2,100.00",
                rows.get(1));
    }

    @Test
    void monitorContentionAggregatesByClass() {
        List<String> rows = rows(run("--view", "monitors", full.toString()));
        assertEquals("1,com.example.Lock,blocked,1,5000000,5000000,5000000,1,100.00",
                rows.get(0));
    }

    @Test
    void classNameContainingCommaIsQuoted() {
        String body = run("--view", "class-histogram", full.toString()).out;
        assertTrue(body.contains("\"com.example.Odd,Name\""),
                "Unquoted comma in class name would shift downstream CSV columns. Actual output:\n" + body);
    }

    // ---------------- Output routing ----------------

    @Test
    void stdoutIsEmptyWhenOutputFileIsSpecified() throws IOException {
        Path file = dir.resolve("out/objects.csv");
        Run run = run("--view", "biggest-objects", full.toString(), "-o", file.toString());
        assertEquals(ExportCommand.EXIT_OK, run.code);
        assertTrue(run.out.isEmpty(), "stdout must stay empty when writing to a file; summary goes to stderr");
        assertTrue(run.err.contains("Wrote "));
        assertTrue(Files.readString(file, StandardCharsets.UTF_8).startsWith("rank,object_id"));
    }

    @Test
    void lineEndingsAreAlwaysLf() {
        String body = run("--view", "hotspots", full.toString()).out;
        assertFalse(body.contains("\r"), "CR characters would break cross-platform byte-level reproducibility");
        assertTrue(body.endsWith("\n"));
    }

    // ---------------- Flame Graph SVG ----------------

    @Test
    void flameSvgIsCompletelySelfContained() {
        Run run = run("--view", "flame", full.toString());
        assertEquals(ExportCommand.EXIT_OK, run.code);
        String svg = run.out;
        assertTrue(svg.startsWith("<?xml"));
        assertTrue(svg.contains("<svg xmlns=\"http://www.w3.org/2000/svg\""));
        assertTrue(svg.trim().endsWith("</svg>"));
        // Only the standard SVG XML namespace URI is permitted; no external HTTP(S) assets.
        String withoutNamespace = svg.replace("http://www.w3.org/2000/svg", "");
        assertFalse(withoutNamespace.contains("http://"), "unexpected external http:// URL");
        assertFalse(withoutNamespace.contains("https://"), "unexpected external https:// URL");
        assertFalse(svg.contains("xlink:href"));
        assertFalse(svg.contains("@import"));
        assertTrue(svg.contains("<style>"), "CSS must be inlined");
        assertTrue(svg.contains("<script"), "interactive script must be inlined");
    }

    @Test
    void flameSvgFrameWidthMatchesSampleDuration() {
        String svg = run("--view", "flame", full.toString()).out;
        // Both methods have 30 ms total time, so the root frame spans 30,000,000 ns.
        assertTrue(svg.contains("data-w=\"30000000\""), "Actual output:\n" + svg);
    }

    @Test
    void flameViewSupportsCollapsedFormat() {
        Run run = run("--view", "flame", "--format", "collapsed", full.toString());
        assertEquals(ExportCommand.EXIT_OK, run.code);
        assertEquals("com.example.App.main;com.example.Service.handle 30000000\n", run.out);
    }

    @Test
    void flameViewWithoutCpuSamplesReturnsThree() throws IOException {
        Path heapOnly = dir.resolve("heap-only.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(heapOnly)) {
            fillHeap(w);
        }
        Run run = run(heapOnly.toString(), "--view", "flame");
        assertEquals(ExportCommand.EXIT_NO_DATA, run.code);
        assertTrue(run.out.isEmpty());
    }

    @Test
    void viewOptionBeforePositionalSnapshotPathIsRecognized() {
        Run run = run("--view", "hotspots", "-n", "3", full.toString());
        assertEquals(ExportCommand.EXIT_OK, run.code);
        assertTrue(run.out.startsWith("rank,method"));
    }

    // ---------------- XML ----------------

    /*
     * XML output serves CI baseline comparisons, so element structure and field names are frozen.
     * Any drift would make XPath/DOM lookups silently return empty values coerced to zero.
     */

    @Test
    void xmlFieldNamesMatchCsvColumnsVerbatim() {
        String xml = run("--view", "hotspots", "--format", "xml", full.toString()).out;
        assertEquals("""
                  <columns>
                    <column name="rank" type="integer"/>
                    <column name="method" type="text"/>
                    <column name="self_time_ns" type="integer"/>
                    <column name="total_time_ns" type="integer"/>
                    <column name="sample_count" type="integer"/>
                    <column name="self_percent" type="decimal"/>
                    <column name="total_percent" type="decimal"/>
                  </columns>
                """, columnsBlock(xml));

        String objects = run("--view", "biggest-objects", "--format", "xml", full.toString()).out;
        assertEquals("""
                  <columns>
                    <column name="rank" type="integer"/>
                    <column name="object_id" type="integer"/>
                    <column name="class_name" type="text"/>
                    <column name="shallow_size_bytes" type="integer"/>
                    <column name="retained_size_bytes" type="integer"/>
                    <column name="retained_percent" type="decimal"/>
                    <column name="dominated_child_count" type="integer"/>
                    <column name="gc_root" type="text"/>
                  </columns>
                """, columnsBlock(objects));
    }

    @Test
    void xmlEnvelopeStructureRemainsStable() {
        String xml = run("--view", "monitors", "--format", "xml", full.toString()).out;
        assertTrue(xml.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<vlx-export schema=\"1\" view=\"monitors\">\n"), "Actual prefix:\n" + xml);
        assertTrue(xml.contains("<rows count=\"1\">"));
        assertTrue(xml.contains("""
                    <row>
                      <rank>1</rank>
                      <monitor_class>com.example.Lock</monitor_class>
                      <event_kind>blocked</event_kind>
                """), "Actual output:\n" + xml);
        assertTrue(xml.endsWith("</vlx-export>\n"));
    }

    @Test
    void xmlOmitsTimestampsAndSnapshotPaths() {
        // Embedding generation timestamps or local paths would pollute byte-level CI diffs.
        String xml = run("--view", "hotspots", "--format", "xml", full.toString()).out;
        assertFalse(xml.contains(full.toString()), "local file path must not appear in XML");
        assertFalse(xml.contains("generated"));
        assertFalse(xml.contains("timestamp"));
    }

    @Test
    void repeatedXmlExportsOfSameSnapshotAreByteIdentical() {
        String first = run("--view", "call-tree", "--format", "xml", full.toString()).out;
        String second = run("--view", "call-tree", "--format", "xml", full.toString()).out;
        assertEquals(first, second);
    }

    @Test
    void flameViewRejectsXmlFormat() {
        Run run = run("--view", "flame", "--format", "xml", full.toString());
        assertEquals(ExportCommand.EXIT_USAGE, run.code);
    }

    // ---------------- HTML ----------------

    @Test
    void htmlIsSelfContainedSingleFile() {
        Run run = run("--view", "hotspots", "--format", "html", full.toString());
        assertEquals(ExportCommand.EXIT_OK, run.code);
        String html = run.out;
        assertTrue(html.startsWith("<!doctype html>"));
        assertTrue(html.contains("<style>"), "CSS must be inlined");
        assertTrue(html.trim().endsWith("</html>"));
        assertFalse(html.contains("http://"), "external links break offline archived reports");
        assertFalse(html.contains("https://"));
        assertFalse(html.contains("<link"), "external stylesheets are forbidden");
        assertFalse(html.contains("<script src"), "external scripts are forbidden");
        assertFalse(html.contains("@import"));
    }

    @Test
    void htmlTableHeadersMatchCsvColumns() {
        String html = run("--view", "hotspots", "--format", "html", full.toString()).out;
        for (String column : header(run("--view", "hotspots", full.toString())).split(",")) {
            assertTrue(html.contains(">" + column + "</th>"), "missing header column " + column);
        }
    }

    @Test
    void htmlPreservesClassNameWithCommaAsSingleCell() {
        String html = run("--view", "class-histogram", "--format", "html", full.toString()).out;
        assertTrue(html.contains("<td>com.example.Odd,Name</td>"),
                "CSV quotes must be stripped when parsed back into HTML cells. Actual output:\n" + html);
    }

    @Test
    void flameHtmlStripsEmbeddedXmlDeclaration() {
        Run run = run("--view", "flame", "--format", "html", full.toString());
        assertEquals(ExportCommand.EXIT_OK, run.code);
        String html = run.out;
        assertTrue(html.startsWith("<!doctype html>"));
        assertTrue(html.contains("<svg "), "SVG must be embedded inline");
        assertFalse(html.contains("<?xml"),
                "An embedded XML declaration inside HTML renders as stray text above the chart");
    }

    // ---------------- Test execution helpers ----------------

    /** Extract the {@code <columns>} block from XML output for exact structural comparison. */
    private static String columnsBlock(String xml) {
        int begin = xml.indexOf("  <columns>");
        int end = xml.indexOf("  </columns>");
        return begin < 0 || end < 0 ? xml : xml.substring(begin, end + "  </columns>\n".length());
    }

    private record Run(int code, String out, String err) {
    }

    private static Run run(String... args) {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int code;
        try (PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
             PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8)) {
            code = ExportCommand.execute(args, out, err);
        }
        return new Run(code, outBytes.toString(StandardCharsets.UTF_8),
                errBytes.toString(StandardCharsets.UTF_8));
    }

    private static String header(Run run) {
        assertEquals(ExportCommand.EXIT_OK, run.code, "stderr: " + run.err);
        return run.out.substring(0, run.out.indexOf('\n'));
    }

    private static List<String> rows(Run run) {
        assertEquals(ExportCommand.EXIT_OK, run.code, "stderr: " + run.err);
        List<String> result = new ArrayList<>();
        String[] lines = run.out.split("\n");
        for (int i = 1; i < lines.length; i++) {
            if (!lines[i].isEmpty()) {
                result.add(lines[i]);
            }
        }
        return result;
    }
}
