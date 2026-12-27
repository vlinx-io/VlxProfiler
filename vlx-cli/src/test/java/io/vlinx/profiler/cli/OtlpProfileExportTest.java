package io.vlinx.profiler.cli;

import io.vlinx.profiler.protocol.VlxFormat;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioral tests for {@code vlx export --view cpu-profile}.
 *
 * <p>Assertions focus on four invariants: <b>shape of the seven dictionary tables</b>
 * (element 0 is the zero value and indices do not shift), <b>stack frame order</b>
 * (leaf/top-of-stack first), <b>consistency with Hot Spots totals</b>, and
 * <b>equivalence between binary protobuf and OTLP/JSON encodings</b>.
 *
 * <p>Stack orientation deserves its own test: if reversed, {@code protoc} still decodes the
 * payload without error and counts, totals, and function names all match, yet the resulting
 * Flame Graph is upside down with no second reference for the reader to spot the inversion.
 *
 * <p>A minimal protobuf wire reader decodes the exported bytes here so unit tests verify field
 * semantics quickly without requiring {@code protoc} on the local machine; schema conformance
 * against the official {@code .proto} definitions is verified separately in {@code tools/checkpoint.sh}.
 */
class OtlpProfileExportTest {

    @TempDir
    static Path dir;

    private static Path snapshot;
    private static Path noCpu;

    private static final long MS = 1_000_000L;

    /*
     * Hand-calculated synthetic snapshot:
     *
     * Methods: App.main, Service.handle, Service.slow
     * Threads: main (id 0), worker (id 1)
     * Stacks:  s1 = [handle, main] (handle at top of stack), s2 = [slow, main]
     *
     * Four samples:
     *   main   on s1, weight 10 ms
     *   main   on s1, weight 20 ms
     *   worker on s1, weight  5 ms
     *   main   on s2, weight  7 ms
     *
     * Expected totals: handle self 35 ms / total 35 ms; slow self 7 ms / total 7 ms;
     * main self 0 / total 42 ms. Total sample weight: 42 ms.
     * Merged by (stack, thread) into three Sample entries: (s1, main) = 30 ms with 2 timestamps,
     * (s1, worker) = 5 ms with 1 timestamp, and (s2, main) = 7 ms with 1 timestamp.
     */
    @BeforeAll
    static void writeSnapshots() throws IOException {
        snapshot = dir.resolve("cpu.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(snapshot)) {
            w.putMeta("jvm.version", "21.0.10");
            w.putMeta("process.name", "com.example.App --port 18910");
            w.putMeta("process.pid", "4321");
            w.putMeta("recording.startMillis", "1700000000000");
            w.putMeta("recording.durationNanos", String.valueOf(100 * MS));
            w.putMeta("sampling.intervalNanos", String.valueOf(10 * MS));
            w.setBaseNanos(0);
            int main = w.internMethod("com/example/App", "main",
                    "([Ljava/lang/String;)V", "App.java", 0);
            int handle = w.internMethod("com/example/Service", "handle", "()V", "Service.java", 0);
            int slow = w.internMethod("com/example/Service", "slow", "()V", "Service.java", 0);
            w.addThread("main", "main", 1, 0, 0);
            w.addThread("worker", "main", 2, 0, 0);
            int s1 = w.internStack(new int[]{handle, main}, new int[]{20, 10});
            int s2 = w.internStack(new int[]{slow, main}, new int[]{30, 10});
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                cpu.add(10 * MS, 0, s1, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
                cpu.add(20 * MS, 0, s1, VlxFormat.THREAD_STATE_RUNNABLE, 20 * MS);
                cpu.add(30 * MS, 1, s1, VlxFormat.THREAD_STATE_RUNNABLE, 5 * MS);
                cpu.add(40 * MS, 0, s2, VlxFormat.THREAD_STATE_RUNNABLE, 7 * MS);
            }
        }
        noCpu = dir.resolve("nocpu.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(noCpu)) {
            w.putMeta("process.name", "empty");
        }
    }

    // ================= Dictionary Structure =================

    @Test
    void allSevenDictionaryTablesExistAndStartWithZeroValue() throws IOException {
        Msg data = Msg.parse(exportProtobuf());
        Msg dict = data.msg(2);
        assertNotNull(dict, "ProfilesData must contain dictionary");

        // Index 0 of the five message tables must be an empty message per spec:
        // "The element at index 0 MUST be the zero value for the dictionary's element type"
        for (int field : new int[]{1, 2, 3, 6, 7}) {
            List<byte[]> table = dict.bytesList(field);
            assertFalse(table.isEmpty(), "Dictionary table #" + field + " is empty");
            assertEquals(0, table.get(0).length,
                    "Element 0 of table #" + field + " must be the zero value so index 0 means absent");
        }
        assertEquals("", new String(dict.bytesList(5).get(0), StandardCharsets.UTF_8),
                "string_table[0] must be the empty string");

        // mapping_table contains only the zero element: Java method frames have no load address or build ID
        assertEquals(1, dict.bytesList(1).size());

        // link_table[0] uses zero-filled 16-byte trace_id and 8-byte span_id per .proto comments
        Msg link = Msg.parse(dict.bytesList(4).get(0));
        assertEquals(16, link.bytes(1).length);
        assertEquals(8, link.bytes(2).length);
        for (byte b : link.bytes(1)) {
            assertEquals(0, b);
        }
    }

    @Test
    void dictionaryTableSizesMatchExpectedCounts() throws IOException {
        Msg dict = Msg.parse(exportProtobuf()).msg(2);
        // Three methods + zero element
        assertEquals(4, dict.bytesList(3).size(), "function_table");
        // (handle,20), (main,10), (slow,30) + zero element
        assertEquals(4, dict.bytesList(2).size(), "location_table");
        // s1, s2 + zero element
        assertEquals(3, dict.bytesList(7).size(), "stack_table");
        // One frame-type attribute + two thread names + zero element
        assertEquals(4, dict.bytesList(6).size(), "attribute_table");
    }

    @Test
    void stackLocationsAreOrderedLeafFirst() throws IOException {
        Model m = readModel(exportProtobuf());
        // Both stacks have two frames; the first location must correspond to the leaf frame
        List<String> s1 = m.stackFunctionNames(1);
        List<String> s2 = m.stackFunctionNames(2);
        // Registration order determines which index is s1, so check the pair together
        List<List<String>> both = List.of(s1, s2);
        assertTrue(both.contains(List.of("com.example.Service.handle()", "com.example.App.main()")),
                "Expected one stack with handle before main: " + both);
        assertTrue(both.contains(List.of("com.example.Service.slow()", "com.example.App.main()")),
                "Expected one stack with slow before main: " + both);
    }

    @Test
    void functionsCarryMethodDescriptorAndSourceFile() throws IOException {
        Model m = readModel(exportProtobuf());
        int fn = m.functionByName("com.example.App.main()");
        assertEquals("com/example/App.main([Ljava/lang/String;)V", m.systemName(fn),
                "system_name must store internal JVM class/method name plus descriptor");
        assertEquals("App.java", m.fileName(fn));
    }

    @Test
    void lineNumbersArePreserved() throws IOException {
        Model m = readModel(exportProtobuf());
        assertEquals(20, m.lineOfFunction("com.example.Service.handle()"));
        assertEquals(10, m.lineOfFunction("com.example.App.main()"));
        assertEquals(30, m.lineOfFunction("com.example.Service.slow()"));
    }

    // ================= Samples =================

    @Test
    void samplesMergeByStackAndThreadSummingWeightsAndKeepingAllTimestamps() throws IOException {
        Model m = readModel(exportProtobuf());
        assertEquals(3, m.samples.size(), "Three Sample entries: (s1,main), (s1,worker), (s2,main)");
        long weight = 0;
        int stamps = 0;
        for (Sample s : m.samples) {
            weight += s.value;
            stamps += s.timestamps.length;
        }
        assertEquals(42 * MS, weight, "total sample weight");
        assertEquals(4, stamps, "all four raw sample timestamps must be preserved");

        Map<String, Long> byThread = new LinkedHashMap<>();
        for (Sample s : m.samples) {
            String thread = s.attributeIndices.length == 0 ? "(unnamed)"
                    : m.attributeValues.get(s.attributeIndices[0]);
            byThread.merge(thread, s.value, Long::sum);
        }
        assertEquals(37 * MS, byThread.get("main"));
        assertEquals(5 * MS, byThread.get("worker"));
    }

    @Test
    void timestampsAreConvertedToUnixEpochNanosFromRecordingStart() throws IOException {
        Model m = readModel(exportProtobuf());
        long start = 1_700_000_000_000L * 1_000_000L;
        assertEquals(start, m.timeUnixNano, "Profile start time should match recording.startMillis");
        List<Long> all = new ArrayList<>();
        for (Sample s : m.samples) {
            for (long t : s.timestamps) {
                all.add(t);
            }
        }
        assertTrue(all.contains(start + 10 * MS));
        assertTrue(all.contains(start + 40 * MS));
        for (long t : all) {
            assertTrue(t >= m.timeUnixNano && t < m.timeUnixNano + m.durationNano,
                    "Timestamp must fall within [time_unix_nano, +duration): " + t);
        }
    }

    @Test
    void sampleTypeAndPeriodReflectSnapshotMetadata() throws IOException {
        Model m = readModel(exportProtobuf());
        assertEquals("cpu", m.strings.get(m.sampleTypeIdx));
        assertEquals("nanoseconds", m.strings.get(m.sampleUnitIdx));
        assertEquals(10 * MS, m.period, "period comes from sampling.intervalNanos");
    }

    // ================= Cross-Check Against Hot Spots =================

    @Test
    void selfTimesMatchHotSpotsView() throws IOException {
        Model m = readModel(exportProtobuf());
        Map<String, Long> otlpSelf = m.selfTimeByFunction();
        Map<String, Long> csvSelf = hotspotsSelfTime();
        for (Map.Entry<String, Long> e : csvSelf.entrySet()) {
            if (e.getValue() == 0) {
                continue;
            }
            assertEquals(e.getValue(), otlpSelf.get(e.getKey()),
                    "Self time mismatch for " + e.getKey());
        }
        assertEquals(csvSelf.get("com.example.Service.handle()"), 35 * MS);
        assertEquals(2, otlpSelf.size(), "Only handle and slow appear as leaf frames");
    }

    @Test
    void totalTimesMatchHotSpotsView() throws IOException {
        Model m = readModel(exportProtobuf());
        Map<String, Long> otlpTotal = m.totalTimeByFunction();
        Map<String, Long> csvTotal = hotspotsTotalTime();
        assertEquals(csvTotal, otlpTotal, "Total times must match across all methods");
        assertEquals(42 * MS, otlpTotal.get("com.example.App.main()").longValue());
    }

    // ================= Encodings =================

    @Test
    void jsonAndBinaryEncodingsCarryIdenticalData() throws IOException {
        Model binary = readModel(exportProtobuf());
        String json = new String(exportJson(), StandardCharsets.UTF_8);

        long jsonWeight = 0;
        for (String v : between(json, "\"values\":[\"", "\"]")) {
            jsonWeight += Long.parseLong(v);
        }
        long binaryWeight = 0;
        int binaryStamps = 0;
        for (Sample s : binary.samples) {
            binaryWeight += s.value;
            binaryStamps += s.timestamps.length;
        }
        assertEquals(binaryWeight, jsonWeight, "Total weights must match between encodings");

        int jsonStamps = 0;
        for (String group : between(json, "\"timestampsUnixNano\":[", "]")) {
            jsonStamps += countOccurrences(group, ",") + 1;
        }
        assertEquals(binaryStamps, jsonStamps, "Timestamp counts must match between encodings");

        assertEquals(1, countOccurrences(json, "\"stringTable\":["), "stringTable should appear once");
        assertEquals(binary.samples.size(), countOccurrences(json, "\"values\":[\""),
                "Sample entry count must match between encodings");
    }

    @Test
    void jsonFollowsOtlpProtobufJsonEncodingRules() throws IOException {
        String json = new String(exportJson(), StandardCharsets.UTF_8);
        // Keys use lowerCamelCase rather than proto snake_case
        assertTrue(json.contains("\"resourceProfiles\""), json.substring(0, 200));
        assertTrue(json.contains("\"stackTable\""));
        assertTrue(json.contains("\"timestampsUnixNano\""));
        assertFalse(json.contains("resource_profiles"), "snake_case keys are invalid in OTLP/JSON");
        assertFalse(json.contains("string_table"));
        // 64-bit integers are formatted as decimal strings
        assertTrue(json.contains("\"timeUnixNano\":\"1700000000000000000\""),
                "64-bit integers must be serialized as strings");
        assertTrue(json.contains("\"values\":[\""));
        // Trace and span IDs use hex strings rather than base64
        assertTrue(json.contains("\"traceId\":\"" + "0".repeat(32) + "\""));
        assertTrue(json.contains("\"spanId\":\"" + "0".repeat(16) + "\""));
    }

    @Test
    void omittingOutputFlagWritesRawBinaryToStdout() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int code = ExportCommand.execute(
                new String[]{snapshot.toString(), "--view", "cpu-profile"},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(ByteArrayOutputStream.nullOutputStream()));
        assertEquals(ExportCommand.EXIT_OK, code);
        // Binary bytes written through PrintStream must not undergo character transcoding
        assertArrayEquals(exportProtobuf(), out.toByteArray(),
                "Piped stdout bytes must match file output byte-for-byte");
    }

    @Test
    void exportingSameSnapshotTwiceProducesIdenticalBytes() throws IOException {
        assertArrayEquals(exportProtobuf(), exportProtobuf(),
                "Non-deterministic output breaks diff-based CI regression checks");
        assertArrayEquals(exportJson(), exportJson());
    }

    // ================= Exit Codes and Diagnostics =================

    @Test
    void exitsWithNoDataWhenSnapshotHasNoCpuSamples() throws IOException {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = ExportCommand.execute(
                new String[]{noCpu.toString(), "--view", "cpu-profile",
                        "-o", dir.resolve("x.pb").toString()},
                new PrintStream(ByteArrayOutputStream.nullOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(ExportCommand.EXIT_NO_DATA, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).toLowerCase(java.util.Locale.ROOT).contains("cpu"));
    }

    @Test
    void rejectsCsvFormatForCpuProfileView() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = ExportCommand.execute(
                new String[]{snapshot.toString(), "--view", "cpu-profile", "--format", "csv"},
                new PrintStream(ByteArrayOutputStream.nullOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(ExportCommand.EXIT_USAGE, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("otlp"));
    }

    @Test
    void droppedItemsAreReportedIndividuallyOnStderr() throws IOException {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        ExportCommand.execute(
                new String[]{snapshot.toString(), "--view", "cpu-profile",
                        "-o", dir.resolve("y.pb").toString()},
                new PrintStream(ByteArrayOutputStream.nullOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        String text = err.toString(StandardCharsets.UTF_8);
        // Each unmappable category must be itemized rather than collapsed into a single count
        assertTrue(text.contains("Bytecode offset"), text);
        assertTrue(text.contains("Thread state"), text);
        assertTrue(text.contains("Native library mappings"), text);
        assertTrue(text.contains("opentelemetry-proto v1.11.0"),
                "Stderr report should state the target proto specification version");
    }

    @Test
    void warnsWhenLimitOptionHasNoEffect() throws IOException {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = ExportCommand.execute(
                new String[]{snapshot.toString(), "--view", "cpu-profile", "-n", "5",
                        "-o", dir.resolve("z.pb").toString()},
                new PrintStream(ByteArrayOutputStream.nullOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(ExportCommand.EXIT_OK, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("-n"),
                "Silently ignoring an option is harder to diagnose than reporting it");
    }

    // ================= ProtoWriter Wire Encoding =================

    @Test
    void encodesNestedMessagesLongerThanSingleByteVarint() {
        // Length prefixes are varint-encoded: payloads over 127 bytes need two length bytes.
        // ProtoWriter reserves 1 byte up front and shifts the body if needed; a bug here would
        // leave short messages intact while corrupting larger ones.
        ProtoWriter w = new ProtoWriter(8);
        int mark = w.beginMessage(1);
        String long1 = "x".repeat(300);
        w.string(1, long1);
        w.varint(2, 123456789L);
        w.endMessage(mark);
        w.string(2, "tail");

        Msg outer = Msg.parse(w.toByteArray());
        Msg inner = outer.msg(1);
        assertEquals(long1, new String(inner.bytes(1), StandardCharsets.UTF_8));
        assertEquals(123456789L, inner.num(2));
        assertEquals("tail", new String(outer.bytes(2), StandardCharsets.UTF_8));
    }

    @Test
    void omitsScalarFieldsEqualToDefaultValues() {
        ProtoWriter w = new ProtoWriter();
        w.varint(1, 0);
        w.string(2, "");
        w.fixed64(3, 0);
        assertEquals(0, w.size(), "Default scalar values are omitted on the wire in proto3");
    }

    // ================= Export Test Helpers =================

    private static byte[] exportProtobuf() throws IOException {
        return runExport("otlp", "otlp.pb");
    }

    private static byte[] exportJson() throws IOException {
        return runExport("otlp-json", "otlp.json");
    }

    private static byte[] runExport(String format, String name) throws IOException {
        Path out = dir.resolve(format + "-" + name);
        int code = ExportCommand.execute(
                new String[]{snapshot.toString(), "--view", "cpu-profile",
                        "--format", format, "-o", out.toString()},
                new PrintStream(ByteArrayOutputStream.nullOutputStream()),
                new PrintStream(ByteArrayOutputStream.nullOutputStream()));
        assertEquals(ExportCommand.EXIT_OK, code);
        return Files.readAllBytes(out);
    }

    /** Self time per method (in ns) from the hotspots export view, backed by the same analyzer as vlx hotspots. */
    private static Map<String, Long> hotspotsSelfTime() throws IOException {
        return hotspotsColumn(2);
    }

    private static Map<String, Long> hotspotsTotalTime() throws IOException {
        return hotspotsColumn(3);
    }

    private static Map<String, Long> hotspotsColumn(int column) throws IOException {
        Path out = dir.resolve("hot.csv");
        assertEquals(ExportCommand.EXIT_OK, ExportCommand.execute(
                new String[]{snapshot.toString(), "--view", "hotspots", "-n", "0",
                        "-o", out.toString()},
                new PrintStream(ByteArrayOutputStream.nullOutputStream()),
                new PrintStream(ByteArrayOutputStream.nullOutputStream())));
        Map<String, Long> result = new LinkedHashMap<>();
        List<String> lines = Files.readAllLines(out, StandardCharsets.UTF_8);
        for (int i = 1; i < lines.size(); i++) {
            String[] cells = lines.get(i).split(",");
            long value = Long.parseLong(cells[column]);
            if (column == 3 || value > 0) {
                result.put(cells[1], value);
            }
        }
        return result;
    }

    private static List<String> between(String text, String open, String close) {
        List<String> out = new ArrayList<>();
        int at = 0;
        while ((at = text.indexOf(open, at)) >= 0) {
            int end = text.indexOf(close, at + open.length());
            out.add(text.substring(at + open.length(), end));
            at = end;
        }
        return out;
    }

    private static int countOccurrences(String text, String needle) {
        int n = 0;
        int at = 0;
        while ((at = text.indexOf(needle, at)) >= 0) {
            n++;
            at += needle.length();
        }
        return n;
    }

    // ================= Decoding Exported Bytes Back Into an Assertable Model =================

    private record Sample(int stackIndex, int[] attributeIndices, long value, long[] timestamps) {
    }

    /** Decoded model mirroring the .proto field layout. */
    private static final class Model {
        final List<String> strings = new ArrayList<>();
        final List<Integer> functionName = new ArrayList<>();
        final List<Integer> functionSystemName = new ArrayList<>();
        final List<Integer> functionFile = new ArrayList<>();
        final List<int[]> locations = new ArrayList<>();
        final List<long[]> stacks = new ArrayList<>();
        final List<String> attributeValues = new ArrayList<>();
        final List<Sample> samples = new ArrayList<>();
        int sampleTypeIdx;
        int sampleUnitIdx;
        long period;
        long timeUnixNano;
        long durationNano;

        String functionNameOf(int index) {
            return strings.get(functionName.get(index));
        }

        int functionByName(String name) {
            for (int i = 1; i < functionName.size(); i++) {
                if (functionNameOf(i).equals(name)) {
                    return i;
                }
            }
            throw new AssertionError("Function not found in function_table: " + name);
        }

        String systemName(int fn) {
            return strings.get(functionSystemName.get(fn));
        }

        String fileName(int fn) {
            return strings.get(functionFile.get(fn));
        }

        int lineOfFunction(String name) {
            int fn = functionByName(name);
            for (int i = 1; i < locations.size(); i++) {
                if (locations.get(i)[0] == fn) {
                    return locations.get(i)[1];
                }
            }
            throw new AssertionError("No location_table entry pointing to " + name);
        }

        List<String> stackFunctionNames(int stackIndex) {
            List<String> out = new ArrayList<>();
            for (long loc : stacks.get(stackIndex)) {
                out.add(functionNameOf(locations.get((int) loc)[0]));
            }
            return out;
        }

        Map<String, Long> selfTimeByFunction() {
            Map<String, Long> out = new LinkedHashMap<>();
            for (Sample s : samples) {
                long[] locs = stacks.get(s.stackIndex());
                out.merge(functionNameOf(locations.get((int) locs[0])[0]), s.value(), Long::sum);
            }
            return out;
        }

        Map<String, Long> totalTimeByFunction() {
            Map<String, Long> out = new LinkedHashMap<>();
            for (Sample s : samples) {
                // Count recursive occurrences on the same stack once, matching Hot Spots semantics
                List<String> seen = new ArrayList<>();
                for (long loc : stacks.get(s.stackIndex())) {
                    String name = functionNameOf(locations.get((int) loc)[0]);
                    if (!seen.contains(name)) {
                        seen.add(name);
                        out.merge(name, s.value(), Long::sum);
                    }
                }
            }
            return out;
        }
    }

    private static Model readModel(byte[] bytes) {
        Msg data = Msg.parse(bytes);
        Msg dict = data.msg(2);
        Model m = new Model();
        for (byte[] s : dict.bytesList(5)) {
            m.strings.add(new String(s, StandardCharsets.UTF_8));
        }
        for (byte[] raw : dict.bytesList(3)) {
            Msg fn = Msg.parse(raw);
            m.functionName.add((int) fn.num(1));
            m.functionSystemName.add((int) fn.num(2));
            m.functionFile.add((int) fn.num(3));
        }
        for (byte[] raw : dict.bytesList(2)) {
            Msg loc = Msg.parse(raw);
            byte[] lineRaw = loc.bytes(3);
            if (lineRaw == null) {
                m.locations.add(new int[]{0, 0});
                continue;
            }
            Msg line = Msg.parse(lineRaw);
            m.locations.add(new int[]{(int) line.num(1), (int) line.num(2)});
        }
        for (byte[] raw : dict.bytesList(7)) {
            Msg stack = Msg.parse(raw);
            byte[] packed = stack.bytes(1);
            m.stacks.add(packed == null ? new long[0] : unpackVarints(packed));
        }
        for (byte[] raw : dict.bytesList(6)) {
            Msg attr = Msg.parse(raw);
            byte[] value = attr.bytes(2);
            m.attributeValues.add(value == null ? ""
                    : new String(Msg.parse(value).bytes(1), StandardCharsets.UTF_8));
        }

        Msg profile = data.msg(1).msg(2).msg(2);
        Msg sampleType = profile.msg(1);
        m.sampleTypeIdx = (int) sampleType.num(1);
        m.sampleUnitIdx = (int) sampleType.num(2);
        m.period = profile.num(6);
        m.timeUnixNano = profile.num(3);
        m.durationNano = profile.num(4);
        for (byte[] raw : profile.bytesList(2)) {
            Msg s = Msg.parse(raw);
            byte[] attrs = s.bytes(2);
            long[] attrIdx = attrs == null ? new long[0] : unpackVarints(attrs);
            int[] attrInts = new int[attrIdx.length];
            for (int i = 0; i < attrIdx.length; i++) {
                attrInts[i] = (int) attrIdx[i];
            }
            long[] values = unpackVarints(s.bytes(4));
            byte[] stampRaw = s.bytes(5);
            long[] stamps = stampRaw == null ? new long[0] : unpackFixed64(stampRaw);
            m.samples.add(new Sample((int) s.num(1), attrInts, values[0], stamps));
        }
        return m;
    }

    private static long[] unpackVarints(byte[] b) {
        List<Long> out = new ArrayList<>();
        int p = 0;
        while (p < b.length) {
            long value = 0;
            int shift = 0;
            while (true) {
                byte c = b[p++];
                value |= ((long) (c & 0x7F)) << shift;
                if ((c & 0x80) == 0) {
                    break;
                }
                shift += 7;
            }
            out.add(value);
        }
        long[] result = new long[out.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = out.get(i);
        }
        return result;
    }

    private static long[] unpackFixed64(byte[] b) {
        long[] out = new long[b.length / 8];
        for (int i = 0; i < out.length; i++) {
            long v = 0;
            for (int k = 0; k < 8; k++) {
                v |= ((long) (b[i * 8 + k] & 0xFF)) << (k * 8);
            }
            out[i] = v;
        }
        return out;
    }

    /**
     * Minimal protobuf wire parser: splits a byte buffer into {@code fieldNumber -> value list}.
     *
     * <p>Recognizes only the three wire types used by OTLP profiles: varint, 64-bit fixed, and
     * length-delimited bytes.
     */
    private static final class Msg {
        private final Map<Integer, List<Object>> fields = new HashMap<>();

        static Msg parse(byte[] b) {
            Msg m = new Msg();
            int p = 0;
            while (p < b.length) {
                long tag = 0;
                int shift = 0;
                while (true) {
                    byte c = b[p++];
                    tag |= ((long) (c & 0x7F)) << shift;
                    if ((c & 0x80) == 0) {
                        break;
                    }
                    shift += 7;
                }
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                Object value;
                if (wire == 0) {
                    long v = 0;
                    shift = 0;
                    while (true) {
                        byte c = b[p++];
                        v |= ((long) (c & 0x7F)) << shift;
                        if ((c & 0x80) == 0) {
                            break;
                        }
                        shift += 7;
                    }
                    value = v;
                } else if (wire == 1) {
                    long v = 0;
                    for (int k = 0; k < 8; k++) {
                        v |= ((long) (b[p + k] & 0xFF)) << (k * 8);
                    }
                    p += 8;
                    value = v;
                } else if (wire == 2) {
                    long len = 0;
                    shift = 0;
                    while (true) {
                        byte c = b[p++];
                        len |= ((long) (c & 0x7F)) << shift;
                        if ((c & 0x80) == 0) {
                            break;
                        }
                        shift += 7;
                    }
                    byte[] chunk = new byte[(int) len];
                    System.arraycopy(b, p, chunk, 0, (int) len);
                    p += (int) len;
                    value = chunk;
                } else {
                    throw new AssertionError("Unknown wire type " + wire + " for field " + field);
                }
                m.fields.computeIfAbsent(field, k -> new ArrayList<>()).add(value);
            }
            return m;
        }

        long num(int field) {
            List<Object> v = fields.get(field);
            return v == null ? 0 : (Long) v.get(0);
        }

        byte[] bytes(int field) {
            List<Object> v = fields.get(field);
            return v == null ? null : (byte[]) v.get(0);
        }

        @SuppressWarnings("unchecked")
        List<byte[]> bytesList(int field) {
            List<Object> v = fields.get(field);
            if (v == null) {
                return List.of();
            }
            return (List<byte[]>) (List<?>) v;
        }

        Msg msg(int field) {
            byte[] raw = bytes(field);
            return raw == null ? null : parse(raw);
        }
    }
}
