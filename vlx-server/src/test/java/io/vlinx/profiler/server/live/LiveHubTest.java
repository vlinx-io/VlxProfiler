package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.FrameCodec;
import io.vlinx.profiler.protocol.LiveFrames;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.protocol.WireProtocol;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.server.ws.WsConnection;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Browser-facing WebSocket tests for {@link LiveHub}: initial state messages, live pushes, and
 * control command forwarding.
 *
 * <p>Exercises {@link LiveHub} over a real {@link WsConnection} backed by a loopback socket pair
 * so WebSocket framing is verified end-to-end alongside hub routing.
 */
class LiveHubTest {

    @TempDir
    Path dir;

    private SessionManager sessions;
    private AgentListener listener;
    private final List<Socket> opened = new ArrayList<>();
    private ServerSocket pairServer;

    @AfterEach
    void tearDown() throws IOException {
        for (Socket s : opened) {
            s.close();
        }
        if (pairServer != null) {
            pairServer.close();
        }
        if (listener != null) {
            listener.close();
        }
        if (sessions != null) {
            sessions.close();
        }
    }

    @Test
    void liveSessionSendsInitialStateWithCommandAvailabilityOnAttach() throws Exception {
        LiveSession live = startLive(LiveFrames.RECORD_CPU);
        WsPair ws = openWs(live.id());
        LiveHub hub = new LiveHub(sessions);

        hub.attach(ws.server);
        Map<String, Object> state = ws.readJson();
        assertEquals("state", state.get("type"));
        assertEquals("live", state.get("kind"));
        assertEquals(Boolean.TRUE, state.get("connected"));

        Map<String, Object> cpu = command(state, "startCpuSampling");
        assertEquals(Boolean.TRUE, cpu.get("enabled"));
        assertEquals("", cpu.get("why"));

        Map<String, Object> alloc = command(state, "startAllocSampling");
        assertEquals(Boolean.FALSE, alloc.get("enabled"));
        assertTrue(((String) alloc.get("why")).contains("not enabled at startup"),
                "Disabled commands must explain why they cannot run; actual: " + alloc.get("why"));
    }

    @Test
    void offlineSnapshotExplicitlyReportsControlCommandsUnsupported() throws Exception {
        sessions = new SessionManager();
        Session snapshot = sessions.open(writeSnapshot().toString());
        WsPair ws = openWs(snapshot.id());
        LiveHub hub = new LiveHub(sessions);

        hub.attach(ws.server);
        Map<String, Object> message = ws.readJson();
        assertEquals("kind", message.get("type"));
        assertEquals("snapshot", message.get("kind"));

        hub.onText(ws.server, "{\"type\":\"command\",\"cmd\":\"stopCpuSampling\"}");
        Map<String, Object> error = ws.readJson();
        assertEquals("error", error.get("type"));
        assertTrue(((String) error.get("text")).contains("do not support control commands"));
    }

    @Test
    void forwardsControlCommandToAgentAndReturnsCommandId() throws Exception {
        LiveSession live = startLive(LiveFrames.RECORD_CPU);
        WsPair ws = openWs(live.id());
        LiveHub hub = new LiveHub(sessions);
        hub.attach(ws.server);
        ws.readJson();      // Drain initial state message.

        hub.onText(ws.server, "{\"type\":\"command\",\"cmd\":\"stopCpuSampling\"}");
        Map<String, Object> sent = ws.readJson();
        assertEquals("commandSent", sent.get("type"));
        assertEquals("stopCpuSampling", sent.get("cmd"));

        // Verify the agent received the command frame.
        LiveFrames.Command got = LiveFrames.Command.decode(agent.expect(WireProtocol.FRAME_COMMAND));
        assertEquals(WireProtocol.CMD_STOP_CPU_SAMPLING, got.cmd);
        assertEquals(((Number) sent.get("id")).longValue(), got.id);
    }

    @Test
    void disabledStartupRecordingErrorIncludesRequiredAgentOption() throws Exception {
        LiveSession live = startLive(LiveFrames.RECORD_CPU);
        WsPair ws = openWs(live.id());
        LiveHub hub = new LiveHub(sessions);
        hub.attach(ws.server);
        ws.readJson();

        hub.onText(ws.server, "{\"type\":\"command\",\"cmd\":\"startAllocSampling\"}");
        Map<String, Object> error = ws.readJson();
        assertEquals("error", error.get("type"));
        String text = (String) error.get("text");
        assertTrue(text.contains("alloc=true"),
                "Error message must name the required startup option; actual: " + text);
    }

    @Test
    void returnsExplicitErrorForUnknownCommandsAndMalformedMessages() throws Exception {
        LiveSession live = startLive(LiveFrames.RECORD_CPU);
        WsPair ws = openWs(live.id());
        LiveHub hub = new LiveHub(sessions);
        hub.attach(ws.server);
        ws.readJson();

        hub.onText(ws.server, "{\"type\":\"command\",\"cmd\":\"nonExistentCommand\"}");
        assertTrue(((String) ws.readJson().get("text")).contains("Unknown command"));

        hub.onText(ws.server, "{\"type\":\"somethingElse\"}");
        assertTrue(((String) ws.readJson().get("text")).contains("type=command"));

        hub.onText(ws.server, "not valid JSON");
        assertEquals("error", ws.readJson().get("type"), "Malformed JSON must not be ignored silently");
    }

    @Test
    void forwardsAddBookmarkToAgentAndAppliesAuthoritativeTimestamp() throws Exception {
        LiveSession live = startLive(LiveFrames.RECORD_CPU);
        WsPair ws = openWs(live.id());
        LiveHub hub = new LiveHub(sessions);
        hub.attach(ws.server);
        ws.readJson();

        hub.onText(ws.server, "{\"type\":\"command\",\"cmd\":\"addBookmark\",\"arg\":\"load-test-start\"}");
        Map<String, Object> reply = ws.readJson();
        assertEquals("commandSent", reply.get("type"));
        live.data().accept(new FrameCodec.Frame(WireProtocol.FRAME_BOOKMARKS,
                new FrameCodec.Builder().varint(1).varint(123).varint(0x59a5e0)
                        .varint(0).text("load-test-start").toByteArray()));
        live.refreshNow();
        synchronized (live.lock()) {
            var marks = live.reader().bookmarks();
            assertEquals(1, marks.count());
            assertTrue(marks.next());
            assertEquals(123, marks.timeNanos());
            assertEquals("load-test-start", marks.name());
        }
    }

    @Test
    void pushesTelemetryFramesAsCompactJsonTuples() throws Exception {
        LiveSession live = startLive(LiveFrames.RECORD_TELEMETRY);
        WsPair ws = openWs(live.id());
        LiveHub hub = new LiveHub(sessions);
        hub.attach(ws.server);
        ws.readJson();

        byte[] payload = LiveAccumulator.encodeTelemetry(List.of(
                new LiveEvents.Telemetry(VlxFormat.TELEMETRY_HEAP_USED, 1_000_000_000L, 12_345),
                new LiveEvents.Telemetry(VlxFormat.TELEMETRY_THREAD_COUNT, 1_000_000_000L, 40)));
        hub.onFrame(live, new FrameCodec.Frame(WireProtocol.FRAME_TELEMETRY, payload));

        Map<String, Object> message = ws.readJson();
        assertEquals("telemetry", message.get("type"));
        List<?> points = (List<?>) message.get("points");
        assertEquals(2, points.size());
        List<?> first = (List<?>) points.get(0);
        assertEquals(3, first.size(), "Each point is encoded as [channel, timeNanos, value]");
        assertEquals(12_345L, ((Number) first.get(2)).longValue());
    }

    @Test
    void reportsAgentAndServerDropCountersSeparatelyOnHeartbeat() throws Exception {
        LiveSession live = startLive(LiveFrames.RECORD_CPU);
        WsPair ws = openWs(live.id());
        LiveHub hub = new LiveHub(sessions);
        hub.attach(ws.server);
        ws.readJson();

        LiveFrames.Heartbeat hb = new LiveFrames.Heartbeat();
        hb.timeNanos = 5_000_000_000L;
        hb.droppedEvents = 777;
        hb.bufferFillPermyriad = 8800;
        hb.cpuSamplesTotal = 1024;
        FrameCodec.Frame frame = new FrameCodec.Frame(WireProtocol.FRAME_HEARTBEAT, hb.encode());
        live.data().accept(frame);
        hub.onFrame(live, frame);

        Map<String, Object> stats = ws.readJson();
        assertEquals("stats", stats.get("type"));
        assertEquals(777L, ((Number) stats.get("agentDropped")).longValue());
        assertEquals(0L, ((Number) stats.get("serverDropped")).longValue(),
                "Agent and server drop counts have distinct causes and must stay separate");
        assertEquals(8800L, ((Number) stats.get("agentBufferPermyriad")).longValue());
    }

    @Test
    void notifiesWatchingBrowsersWhenAgentDisconnects() throws Exception {
        LiveSession live = startLive(LiveFrames.RECORD_CPU);
        WsPair ws = openWs(live.id());
        LiveHub hub = new LiveHub(sessions);
        hub.attach(ws.server);
        ws.readJson();

        hub.onDisconnected(live, "Connection dropped mid-frame");
        Map<String, Object> message = ws.readJson();
        assertEquals("disconnected", message.get("type"));
        assertTrue(((String) message.get("text")).contains("still be queried"),
                "Disconnect notice should reassure the user that collected data remains available; actual: "
                        + message.get("text"));
    }

    @Test
    void skipsSerializationWhenNoWatchersAreAttached() throws Exception {
        LiveSession live = startLive(LiveFrames.RECORD_TELEMETRY);
        LiveHub hub = new LiveHub(sessions);
        // With zero attached WebSockets, onFrame should return immediately without error.
        hub.onFrame(live, new FrameCodec.Frame(WireProtocol.FRAME_TELEMETRY,
                LiveAccumulator.encodeTelemetry(List.of(
                        new LiveEvents.Telemetry(VlxFormat.TELEMETRY_HEAP_USED, 0, 1)))));
    }

    // ---------------- Test fixtures ----------------

    private FakeAgentSocket agent;

    /** Starts an AgentListener, connects a fake agent, and returns the resulting LiveSession. */
    private LiveSession startLive(int enabledRecordings) throws Exception {
        sessions = new SessionManager();
        listener = new AgentListener(sessions, dir.resolve("work"), "127.0.0.1", 0, "test-token");
        listener.start();

        Socket socket = new Socket("127.0.0.1", listener.port());
        opened.add(socket);
        agent = new FakeAgentSocket(socket);

        LiveFrames.Hello hello = new LiveFrames.Hello();
        hello.protocolVersion = WireProtocol.PROTOCOL_VERSION;
        hello.token = "test-token";
        hello.pid = 1;
        hello.processName = "test";
        hello.startMillis = System.currentTimeMillis();
        hello.enabledRecordings = enabledRecordings;
        agent.send(WireProtocol.FRAME_HELLO, hello.encode());
        LiveFrames.Welcome welcome =
                LiveFrames.Welcome.decode(agent.expect(WireProtocol.FRAME_WELCOME));
        assertTrue(welcome.accepted, welcome.sessionIdOrReason);

        long deadline = System.currentTimeMillis() + 5_000;
        while (sessions.find(welcome.sessionIdOrReason) == null
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        Session session = sessions.require(welcome.sessionIdOrReason);
        return (LiveSession) session;
    }

    /** Writes a minimal offline snapshot file. */
    private Path writeSnapshot() throws IOException {
        Path file = dir.resolve("offline.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.setCreatedAtMillis(System.currentTimeMillis());
            int m = w.internMethod("com/example/App", "main", "()V", "App.java", 1);
            w.addThread("main", "main", 1, 0, 0);
            int stack = w.internStack(new int[]{m}, null);
            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                cpu.add(0, 0, stack, VlxFormat.THREAD_STATE_RUNNABLE, 1_000_000L);
            }
        }
        return file;
    }

    /** Creates a WebSocket connection over a loopback socket pair: server side for hub, client side for reading frames. */
    private WsPair openWs(String sessionId) throws IOException {
        pairServer = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
        Socket client = new Socket("127.0.0.1", pairServer.getLocalPort());
        Socket server = pairServer.accept();
        opened.add(client);
        opened.add(server);
        client.setSoTimeout(5_000);
        WsConnection connection = new WsConnection(sessionId, server,
                server.getInputStream(), server.getOutputStream(), NO_OP);
        return new WsPair(connection, client.getInputStream());
    }

    private static final WsConnection.Listener NO_OP = new WsConnection.Listener() {
        @Override
        public void onOpen(WsConnection connection) {
        }

        @Override
        public void onText(WsConnection connection, String message) {
        }

        @Override
        public void onClose(WsConnection connection, int code, String reason) {
        }
    };

    private static Map<String, Object> command(Map<String, Object> state, String name) {
        for (Object raw : (List<?>) state.get("commands")) {
            Map<?, ?> row = (Map<?, ?>) raw;
            if (name.equals(row.get("cmd"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) row;
                return typed;
            }
        }
        throw new AssertionError("Command not found in state: " + name);
    }

    /** Holds the server-side WsConnection passed to the hub and the client-side stream reading frames. */
    private static final class WsPair {
        final WsConnection server;
        final InputStream clientIn;

        WsPair(WsConnection server, InputStream clientIn) {
            this.server = server;
            this.clientIn = clientIn;
        }

        Map<String, Object> readJson() throws IOException {
            return JsonParser.parseObject(readText());
        }

        /** Reads a single unmasked server-to-client WebSocket text frame. */
        String readText() throws IOException {
            int b1 = clientIn.read();
            if (b1 < 0) {
                throw new AssertionError("Connection closed before receiving message");
            }
            assertEquals(0x81, b1, "Expected a complete WebSocket text frame");
            int b2 = clientIn.read();
            assertFalse((b2 & 0x80) != 0, "Server-sent WebSocket frames must not be masked");
            long length = b2 & 0x7F;
            if (length == 126) {
                length = (clientIn.read() << 8) | clientIn.read();
            } else if (length == 127) {
                length = 0;
                for (int i = 0; i < 8; i++) {
                    length = (length << 8) | clientIn.read();
                }
            }
            byte[] payload = new byte[(int) length];
            int read = 0;
            while (read < payload.length) {
                int n = clientIn.read(payload, read, payload.length - read);
                if (n < 0) {
                    throw new AssertionError("Connection closed mid-frame");
                }
                read += n;
            }
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    /** Fake agent writing wire frames directly over a TCP socket. */
    private static final class FakeAgentSocket {
        private final InputStream in;
        private final OutputStream out;

        FakeAgentSocket(Socket socket) throws IOException {
            socket.setSoTimeout(5_000);
            this.in = new java.io.BufferedInputStream(socket.getInputStream());
            this.out = new java.io.BufferedOutputStream(socket.getOutputStream());
        }

        void send(int type, byte[] payload) throws IOException {
            FrameCodec.write(out, type, payload);
        }

        byte[] expect(int type) throws IOException {
            for (int i = 0; i < 20; i++) {
                FrameCodec.Frame frame = FrameCodec.read(in);
                if (frame == null) {
                    throw new AssertionError("Connection closed while waiting for " + WireProtocol.frameName(type));
                }
                if (frame.type() == type) {
                    return frame.payload();
                }
            }
            throw new AssertionError("Did not receive " + WireProtocol.frameName(type) + " within 20 frames");
        }
    }
}
