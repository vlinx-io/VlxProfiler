package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.protocol.WireFormat;
import io.vlinx.profiler.protocol.WireReader;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Binary wire transport tests for Call Tree and Flame Graph endpoints: JSON and binary responses
 * must match value-for-value, and JSON must remain the default format.
 *
 * <p>The goal here is not merely verifying that the binary payload decodes, but ensuring that the
 * decoded data matches the JSON response field-for-field across every node. Spot-checking a few
 * fields is insufficient: in a columnar layout, missing a single push in one column shifts every
 * subsequent row out of alignment while still producing a plausible-looking tree in the UI.
 */
class WireFormatApiTest {

    @TempDir
    Path dir;

    private static final long MS = 1_000_000L;

    /** Method pool dimensions. Reusing methods across many paths exercises string table deduplication. */
    private static final int CLASSES = 24;
    private static final int METHODS_PER_CLASS = 6;
    private static final int STACK_DEPTH = 10;
    private static final int STACKS = 400;
    private static final int SAMPLES = 4000;

    /**
     * Builds a realistic synthetic snapshot: hundreds of call stacks, ten frames deep, with heavy
     * method reuse across paths.
     *
     * <p>Paths are generated deterministically via a fixed linear congruential sequence rather than
     * random numbers so test runs are reproducible.
     */
    private Path writeSnapshot() throws Exception {
        Path file = dir.resolve("wire.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(1_755_000_000_000L);
            w.putMeta("recording.durationNanos", "40000000000");
            w.putMeta("sampling.intervalNanos", "10000000");
            int thread = w.addThread("worker-1", "main", 1, 0, 0);

            int[] methods = new int[CLASSES * METHODS_PER_CLASS];
            for (int c = 0; c < CLASSES; c++) {
                for (int m = 0; m < METHODS_PER_CLASS; m++) {
                    methods[c * METHODS_PER_CLASS + m] = w.internMethod(
                            "com/example/service/layer" + c + "/Component" + c + "Handler",
                            "handleRequestStage" + m,
                            "(Ljava/lang/String;JLjava/util/Map;)Ljava/util/List;",
                            "Component" + c + "Handler.java", 40 + m);
                }
            }

            int root = w.internMethod("com/example/App", "main", "([Ljava/lang/String;)V", "App.java", 1);
            int[] stackIds = new int[STACKS];
            long seed = 20260902L;
            for (int s = 0; s < STACKS; s++) {
                int[] path = new int[STACK_DEPTH];
                int[] lines = new int[STACK_DEPTH];
                path[0] = root;
                for (int d = 1; d < STACK_DEPTH; d++) {
                    seed = seed * 6364136223846793005L + 1442695040888963407L;
                    int pick = (int) ((seed >>> 33) % methods.length);
                    path[d] = methods[pick];
                    lines[d] = 40 + (d % 7);
                }
                // internStack expects top-of-stack first, whereas path was built bottom-up; reverse before interning.
                int[] top = new int[STACK_DEPTH];
                int[] topLines = new int[STACK_DEPTH];
                for (int i = 0; i < STACK_DEPTH; i++) {
                    top[i] = path[STACK_DEPTH - 1 - i];
                    topLines[i] = lines[STACK_DEPTH - 1 - i];
                }
                stackIds[s] = w.internStack(top, topLines);
            }

            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                for (int i = 0; i < SAMPLES; i++) {
                    cpu.add(i * 10 * MS, thread, stackIds[i % STACKS],
                            VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
                }
            }
            // Allocation endpoints use the same aggregation pipeline weighted by bytes instead of
            // time. Populate allocation samples so /alloc/tree and /alloc/flame compare non-empty trees.
            int payload = w.internClass("com/example/Payload", "app", 48, -1, 0);
            try (SnapshotWriter.AllocSampleWriter alloc = w.beginAllocSamples()) {
                for (int i = 0; i < SAMPLES; i++) {
                    alloc.add(i * 10 * MS, thread, stackIds[i % STACKS], payload,
                            64 + (i % 512), 512 * 1024, 0);
                }
            }
        }
        return file;
    }

    private interface Check {
        void run(Router router, String base) throws Exception;
    }

    private void withSnapshot(Check check) throws Exception {
        Path file = writeSnapshot();
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(file.toString());
            Router router = new Router();
            new CpuApi(sessions).register(router);
            check.run(router, "/api/sessions/" + session.id());
        }
    }

    // ---------------- Value-for-value comparison ----------------

    @Test
    void callTreeMatchesFieldForFieldAcrossFormats() throws Exception {
        withSnapshot((router, base) -> {
            Map<String, Object> json = json(router, base + "/cpu/tree");
            WireReader wire = wire(router, base + "/cpu/tree?format=binary");
            compareTree(json, wire, 500);
        });
    }

    @Test
    void allocationEndpointsMatchFieldForFieldAcrossFormats() throws Exception {
        withSnapshot((router, base) -> {
            compareTree(json(router, base + "/alloc/tree"),
                    wire(router, base + "/alloc/tree?format=binary"), 500);
            compareFlame(json(router, base + "/alloc/flame"),
                    wire(router, base + "/alloc/flame?format=binary"), 500);
        });
    }

    /**
     * Instrumentation endpoints. This snapshot contains no Call Tracer / instrumentation records,
     * so both formats must produce identical empty results - "no data" must remain distinguishable
     * from an endpoint error.
     */
    @Test
    void instrumentationEndpointsMatchWhenEmpty() throws Exception {
        withSnapshot((router, base) -> {
            compareTree(json(router, base + "/instrument/tree"),
                    wire(router, base + "/instrument/tree?format=binary"), 0);
            compareFlame(json(router, base + "/instrument/flame"),
                    wire(router, base + "/instrument/flame?format=binary"), 0);
        });
    }

    @Test
    void flameGraphMatchesFieldForFieldAcrossFormats() throws Exception {
        withSnapshot((router, base) -> {
            compareFlame(json(router, base + "/cpu/flame"),
                    wire(router, base + "/cpu/flame?format=binary"), 500);
        });
    }

    @Test
    void formatsMatchAcrossAggregationMeasureAndFilterVariants() throws Exception {
        withSnapshot((router, base) -> {
            String[] variants = {
                    "?aggregation=class",
                    "?aggregation=package",
                    "?measure=self",
                    "?filters=compact:com.example.service.layer3",
                    "?view=Stage2&viewMode=contains",
                    "?threadState=all",
            };
            for (String v : variants) {
                compareTree(json(router, base + "/cpu/tree" + v),
                        wire(router, base + "/cpu/tree" + v + "&format=binary"), 1);
                compareFlame(json(router, base + "/cpu/flame" + v),
                        wire(router, base + "/cpu/flame" + v + "&format=binary"), 1);
            }
        });
    }

    /** Empty results must also match: when minWeight prunes every node, both formats must return an empty tree without error. */
    @Test
    void prunedEmptyTreeMatchesAcrossFormats() throws Exception {
        withSnapshot((router, base) -> {
            String q = "?minWeight=999999999999";
            compareTree(json(router, base + "/cpu/tree" + q),
                    wire(router, base + "/cpu/tree" + q + "&format=binary"), 0);
        });
    }

    // ---------------- Default format contract ----------------

    @Test
    void defaultsToJsonWhenFormatUnspecified() throws Exception {
        withSnapshot((router, base) -> {
            HttpResponse r = raw(router, base + "/cpu/tree", Map.of());
            assertEquals("application/json; charset=utf-8", r.headers().get("Content-Type"),
                    "JSON must remain the default when no format is requested");
            assertEquals('{', (char) r.body()[0]);
        });
    }

    @Test
    void browserWildcardAcceptHeaderStillReturnsJson() throws Exception {
        withSnapshot((router, base) -> {
            HttpResponse r = raw(router, base + "/cpu/tree",
                    Map.of("accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"));
            assertEquals("application/json; charset=utf-8", r.headers().get("Content-Type"),
                    "Wildcard Accept header must not opt into binary wire format");
        });
    }

    @Test
    void explicitWireAcceptHeaderReturnsBinary() throws Exception {
        withSnapshot((router, base) -> {
            HttpResponse r = raw(router, base + "/cpu/tree",
                    Map.of("accept", WireFormat.CONTENT_TYPE));
            assertEquals(WireFormat.CONTENT_TYPE, r.headers().get("Content-Type"));
            assertEquals("1.0", r.headers().get(WireFormat.VERSION_HEADER));
            assertEquals(WireFormat.PAYLOAD_CALL_TREE, new WireReader(r.body()).payloadType());
        });
    }

    @Test
    void formatQueryParameterOverridesAcceptHeader() throws Exception {
        withSnapshot((router, base) -> {
            HttpResponse r = raw(router, base + "/cpu/tree?format=json",
                    Map.of("accept", WireFormat.CONTENT_TYPE));
            assertEquals("application/json; charset=utf-8", r.headers().get("Content-Type"),
                    "Explicit format=json query parameter must override Accept header");
        });
    }

    @Test
    void misspelledFormatParameterFailsFastInsteadOfFallingBackToJson() throws Exception {
        withSnapshot((router, base) -> {
            HttpException e = assertThrows(HttpException.class,
                    () -> raw(router, base + "/cpu/tree?format=binry", Map.of()));
            assertEquals(400, e.status());
        });
    }

    // ---------------- Payload size ----------------

    @Test
    void binaryPayloadIsSubstantiallySmallerThanJson() throws Exception {
        withSnapshot((router, base) -> {
            int jsonBytes = raw(router, base + "/cpu/tree", Map.of()).body().length;
            int wireBytes = raw(router, base + "/cpu/tree?format=binary", Map.of()).body().length;
            assertTrue(wireBytes * 4 < jsonBytes,
                    "Call Tree binary payload should be under 1/4 of JSON size, got JSON=" + jsonBytes
                            + " bytes, binary=" + wireBytes + " bytes");

            int flameJson = raw(router, base + "/cpu/flame", Map.of()).body().length;
            int flameWire = raw(router, base + "/cpu/flame?format=binary", Map.of()).body().length;
            assertTrue(flameWire * 4 < flameJson,
                    "Flame Graph binary payload should be under 1/4 of JSON size, got JSON=" + flameJson
                            + " bytes, binary=" + flameWire + " bytes");
        });
    }

    // ---------------- Versioning and forward compatibility ----------------

    @Test
    void majorVersionMismatchFailsFast() throws Exception {
        withSnapshot((router, base) -> {
            byte[] body = raw(router, base + "/cpu/tree?format=binary", Map.of()).body();
            body[4] = (byte) (WireFormat.VERSION_MAJOR + 1);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> new WireReader(body));
            assertTrue(e.getMessage().toLowerCase().contains("version"),
                    "Error message should clearly indicate a version problem: " + e.getMessage());
        });
    }

    @Test
    void unknownExtraSectionDoesNotAffectKnownSections() throws Exception {
        withSnapshot((router, base) -> {
            byte[] original = raw(router, base + "/cpu/tree?format=binary", Map.of()).body();
            byte[] patched = withExtraSection(original, 9999, WireFormat.ENC_U64, new byte[8]);
            WireReader before = new WireReader(original);
            WireReader after = new WireReader(patched);
            assertEquals(before.sectionCount() + 1, after.sectionCount());
            assertEquals(before.u64(WireFormat.SEC_TOTAL_WEIGHT), after.u64(WireFormat.SEC_TOTAL_WEIGHT));
            assertArrayEquals(before.column(WireFormat.SEC_NODE_TOTAL),
                    after.column(WireFormat.SEC_NODE_TOTAL));
            assertArrayEquals(before.column(WireFormat.SEC_NODE_PARENT),
                    after.column(WireFormat.SEC_NODE_PARENT));
        });
    }

    /**
     * Appends an extra section to an existing wire payload to simulate a newer server sending an
     * unfamiliar field to an older client.
     *
     * <p>The descriptor is appended to the end of the section table and its bytes are placed after
     * all existing section bodies, matching how {@code WireWriter} adds sections.
     */
    private static byte[] withExtraSection(byte[] src, int id, int encoding, byte[] body) {
        int count = le32(src, 8);
        int oldTable = WireFormat.HEADER_SIZE + WireFormat.SECTION_ENTRY_SIZE * count;
        byte[] out = new byte[src.length + WireFormat.SECTION_ENTRY_SIZE + body.length];
        System.arraycopy(src, 0, out, 0, oldTable);
        putLe32(out, 8, count + 1);
        int p = oldTable;
        putLe32(out, p, id);
        putLe32(out, p + 4, encoding);
        putLe32(out, p + 8, body.length);
        p += WireFormat.SECTION_ENTRY_SIZE;
        System.arraycopy(src, oldTable, out, p, src.length - oldTable);
        p += src.length - oldTable;
        System.arraycopy(body, 0, out, p, body.length);
        return out;
    }

    private static int le32(byte[] b, int p) {
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8) | ((b[p + 2] & 0xFF) << 16) | ((b[p + 3] & 0xFF) << 24);
    }

    private static void putLe32(byte[] b, int p, int v) {
        b[p] = (byte) v;
        b[p + 1] = (byte) (v >>> 8);
        b[p + 2] = (byte) (v >>> 16);
        b[p + 3] = (byte) (v >>> 24);
    }

    // ---------------- Comparison helpers ----------------

    private static void compareTree(Map<String, Object> json, WireReader wire, int minNodes) {
        assertEquals(WireFormat.PAYLOAD_CALL_TREE, wire.payloadType());
        assertEquals(num(json.get("totalWeight")), wire.u64(WireFormat.SEC_TOTAL_WEIGHT), "totalWeight");
        assertEquals(json.get("filtered"), wire.bool(WireFormat.SEC_FILTERED), "filtered");
        assertEquals(json.get("viewFiltered"), wire.bool(WireFormat.SEC_VIEW_FILTERED), "viewFiltered");

        List<?> nodes = (List<?>) json.get("nodes");
        String[] pool = wire.has(WireFormat.SEC_STRINGS) ? wire.strings(WireFormat.SEC_STRINGS) : new String[0];
        long[] name = wire.column(WireFormat.SEC_NODE_NAME);
        long[] sig = wire.column(WireFormat.SEC_NODE_SIG);
        long[] cls = wire.column(WireFormat.SEC_NODE_CLS);
        long[] parent = wire.column(WireFormat.SEC_NODE_PARENT);
        long[] total = wire.column(WireFormat.SEC_NODE_TOTAL);
        long[] self = wire.column(WireFormat.SEC_NODE_SELF);
        long[] count = wire.column(WireFormat.SEC_NODE_COUNT);

        assertEquals(nodes.size(), name.length, "node count");
        for (long[] col : new long[][]{sig, cls, parent, total, self, count}) {
            assertEquals(name.length, col.length, "All columns must have identical length to prevent row misalignment");
        }
        assertTrue(nodes.size() >= minNodes,
                "Fixture tree is too small for meaningful comparison, got only " + nodes.size() + " nodes");

        for (int i = 0; i < nodes.size(); i++) {
            Map<?, ?> n = (Map<?, ?>) nodes.get(i);
            String at = "node[" + i + "].";
            // Node id has no dedicated column because it equals the array index; verify explicitly so index reconstruction holds.
            assertEquals((long) i, num(n.get("id")), at + "id must equal array index");
            assertEquals(n.get("name"), pool[(int) name[i]], at + "name");
            assertEquals(n.get("sig"), pool[(int) sig[i]], at + "sig");
            assertEquals(n.get("cls"), pool[(int) cls[i]], at + "cls");
            assertEquals(num(n.get("parent")), parent[i], at + "parent");
            assertEquals(num(n.get("total")), total[i], at + "total");
            assertEquals(num(n.get("self")), self[i], at + "self");
            assertEquals(num(n.get("count")), count[i], at + "count");
        }
    }

    private static void compareFlame(Map<String, Object> json, WireReader wire, int minFrames) {
        assertEquals(WireFormat.PAYLOAD_FLAME, wire.payloadType());
        assertEquals(num(json.get("totalWeight")), wire.u64(WireFormat.SEC_TOTAL_WEIGHT), "totalWeight");
        assertEquals(num(json.get("maxDepth")), wire.u64(WireFormat.SEC_MAX_DEPTH), "maxDepth");

        List<?> frames = (List<?>) json.get("frames");
        String[] pool = wire.strings(WireFormat.SEC_STRINGS);
        long[] depth = wire.column(WireFormat.SEC_FRAME_DEPTH);
        long[] start = wire.column(WireFormat.SEC_FRAME_START);
        long[] width = wire.column(WireFormat.SEC_FRAME_WIDTH);
        long[] name = wire.column(WireFormat.SEC_FRAME_NAME);
        long[] node = wire.column(WireFormat.SEC_FRAME_NODE);

        assertEquals(frames.size(), depth.length, "frame count");
        for (long[] col : new long[][]{start, width, name, node}) {
            assertEquals(depth.length, col.length, "All columns must have identical length");
        }
        assertTrue(frames.size() >= minFrames,
                "Fixture flame graph is too small, got only " + frames.size() + " frames");

        for (int i = 0; i < frames.size(); i++) {
            Map<?, ?> f = (Map<?, ?>) frames.get(i);
            String at = "frame[" + i + "].";
            assertEquals(num(f.get("depth")), depth[i], at + "depth");
            assertEquals(num(f.get("start")), start[i], at + "start");
            assertEquals(num(f.get("width")), width[i], at + "width");
            assertEquals(f.get("name"), pool[(int) name[i]], at + "name");
            assertEquals(num(f.get("nodeId")), node[i], at + "nodeId");
        }
    }

    // ---------------- Test utilities ----------------

    private static long num(Object v) {
        return ((Number) v).longValue();
    }

    private static Map<String, Object> json(Router router, String path) throws Exception {
        return JsonParser.parseObject(new String(raw(router, path, Map.of()).body(), StandardCharsets.UTF_8));
    }

    private static WireReader wire(Router router, String path) throws Exception {
        HttpResponse r = raw(router, path, Map.of());
        assertEquals(WireFormat.CONTENT_TYPE, r.headers().get("Content-Type"), path);
        return new WireReader(r.body());
    }

    private static HttpResponse raw(Router router, String path, Map<String, String> headers) throws Exception {
        HttpRequest request = new HttpRequest("GET", path, headers, new byte[0]);
        Router.Handler handler = router.match(request);
        assertNotNull(handler, "No route matched: " + path);
        HttpResponse response = handler.handle(request);
        assertEquals(200, response.status(), path + " should return 200");
        return response;
    }
}
