package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.FrameCodec;
import io.vlinx.profiler.protocol.LiveFrames;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.protocol.WireProtocol;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.TelemetrySeries;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests for {@link LiveSession}: agent handshake, frame ingestion, snapshot-backed
 * view queries, outbound control commands, and post-disconnect session retention.
 *
 * <p>Uses a fake TCP agent writing wire frames defined in {@link LiveFrames}, binding the listener
 * to port 0 so parallel test runs never collide on fixed ports.
 */
class LiveSessionTest {

    private static final long MS = 1_000_000L;

    @TempDir
    Path dir;

    private AgentListener listener;
    private SessionManager sessions;
    private final List<Socket> agents = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() throws IOException {
        for (Socket s : agents) {
            s.close();
        }
        if (listener != null) {
            listener.close();
        }
        if (sessions != null) {
            sessions.close();
        }
    }

    private void startListener() throws IOException {
        sessions = new SessionManager();
        listener = new AgentListener(sessions, dir.resolve("work"), "127.0.0.1", 0, "test-token");
        listener.start();
    }

    /** Connects to the listener and performs the HELLO/WELCOME handshake. */
    private FakeAgent connect(String token, int enabledRecordings) throws Exception {
        Socket socket = new Socket("127.0.0.1", listener.port());
        agents.add(socket);
        FakeAgent agent = new FakeAgent(socket);

        LiveFrames.Hello hello = new LiveFrames.Hello();
        hello.protocolVersion = WireProtocol.PROTOCOL_VERSION;
        hello.agentVersion = "0.1.0";
        hello.token = token;
        hello.pid = 4242;
        hello.processName = "com.demo.Application";
        hello.jvmVersion = "21.0.10";
        hello.jvmVendor = "Eclipse Adoptium";
        hello.osName = "Linux";
        hello.osArch = "aarch64";
        hello.cpuCount = 8;
        hello.startMillis = 1_757_000_000_000L;
        hello.enabledRecordings = enabledRecordings;
        agent.send(WireProtocol.FRAME_HELLO, hello.encode());
        agent.welcome = LiveFrames.Welcome.decode(agent.expect(WireProtocol.FRAME_WELCOME));
        return agent;
    }

    @Test
    void handshakeAcceptedCreatesLiveSessionInList() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_CPU | LiveFrames.RECORD_TELEMETRY);

        assertTrue(agent.welcome.accepted, "Matching token should be accepted");
        String id = agent.welcome.sessionIdOrReason;

        Session session = waitForSession(id);
        assertEquals("live", session.kind());
        assertTrue(session.isLive());
        assertTrue(((LiveSession) session).isConnected());
        assertEquals(1, sessions.list().size());
    }

    @Test
    void rejectsMismatchedTokenWithClearReason() throws Exception {
        startListener();
        FakeAgent agent = connect("wrong-token", LiveFrames.RECORD_CPU);

        assertFalse(agent.welcome.accepted);
        assertTrue(agent.welcome.sessionIdOrReason.toLowerCase(Locale.ROOT).contains("token"),
                "Rejection reason should mention token; actual: " + agent.welcome.sessionIdOrReason);
        assertEquals(0, sessions.list().size(), "Rejected handshake must not create a session");
    }

    @Test
    void rejectsMismatchedProtocolVersion() throws Exception {
        startListener();
        Socket socket = new Socket("127.0.0.1", listener.port());
        agents.add(socket);
        FakeAgent agent = new FakeAgent(socket);

        LiveFrames.Hello hello = new LiveFrames.Hello();
        hello.protocolVersion = WireProtocol.PROTOCOL_VERSION + 99;
        hello.token = "test-token";
        agent.send(WireProtocol.FRAME_HELLO, hello.encode());

        LiveFrames.Welcome welcome =
                LiveFrames.Welcome.decode(agent.expect(WireProtocol.FRAME_WELCOME));
        assertFalse(welcome.accepted);
        assertTrue(welcome.sessionIdOrReason.toLowerCase(Locale.ROOT).contains("version"),
                "Actual: " + welcome.sessionIdOrReason);
    }

    @Test
    void rejectsWhenFirstFrameIsNotHello() throws Exception {
        startListener();
        Socket socket = new Socket("127.0.0.1", listener.port());
        agents.add(socket);
        FakeAgent agent = new FakeAgent(socket);
        agent.send(WireProtocol.FRAME_TELEMETRY, new byte[]{0});

        LiveFrames.Welcome welcome =
                LiveFrames.Welcome.decode(agent.expect(WireProtocol.FRAME_WELCOME));
        assertFalse(welcome.accepted);
        String reason = welcome.sessionIdOrReason.toLowerCase(Locale.ROOT);
        assertTrue(reason.contains("first") || reason.contains("hello")
                        || reason.contains("handshake") || reason.contains("frame"),
                "Actual: " + welcome.sessionIdOrReason);
    }

    @Test
    void telemetryStreamIsReadableThroughSnapshotTelemetryReader() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_TELEMETRY);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        List<LiveEvents.Telemetry> points = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            points.add(new LiveEvents.Telemetry(VlxFormat.TELEMETRY_HEAP_USED,
                    i * 1_000_000_000L, 10_000_000L + i * 1_000_000L));
        }
        agent.send(WireProtocol.FRAME_TELEMETRY, LiveAccumulator.encodeTelemetry(points));

        waitUntil(() -> live.data().durationNanos() >= 9_000_000_000L,
                "Telemetry points did not arrive");

        // Read through the standard SnapshotReader telemetry API without special-casing live sessions.
        synchronized (live.lock()) {
            TelemetrySeries series = live.reader().telemetry();
            long[] values = series.valuesOf(VlxFormat.TELEMETRY_HEAP_USED);
            assertEquals(10, values.length, "All 10 telemetry points must be readable");
            assertEquals(10_000_000L, values[0]);
            assertEquals(19_000_000L, values[9]);
        }
    }

    @Test
    void cpuSamplesStreamedWithDictionaryResolveMethodNames() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_CPU);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        // Stream dictionary entries first: three methods, one thread, and a three-frame stack tree.
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeMethods(0, List.of(
                LiveDictionary.method("com/example/App", "main", "()V", "App.java", 1),
                LiveDictionary.method("com/example/Service", "handle", "()V", "Service.java", 2),
                LiveDictionary.method("com/example/Repo", "query", "()V", "Repo.java", 3))));
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeThreads(0, List.of(
                LiveDictionary.thread("main", "main", 1, 0, 0))));
        // Stack prefix tree: 0 = main (root), 1 = handle under 0, 2 = query under 1.
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeStackNodes(0, List.of(
                LiveDictionary.stackNode(-1, 0, 1, 0),
                LiveDictionary.stackNode(0, 1, 2, 0),
                LiveDictionary.stackNode(1, 2, 3, 0))));

        agent.send(WireProtocol.FRAME_CPU_SAMPLES, LiveAccumulator.encodeCpuSamples(List.of(
                new LiveEvents.CpuSample(10 * MS, 0, 2, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS),
                new LiveEvents.CpuSample(20 * MS, 0, 2, VlxFormat.THREAD_STATE_RUNNABLE, 20 * MS),
                new LiveEvents.CpuSample(30 * MS, 0, 1, VlxFormat.THREAD_STATE_RUNNABLE, 5 * MS))));

        waitUntil(() -> live.data().durationNanos() >= 30 * MS, "CPU samples did not arrive");

        synchronized (live.lock()) {
            SnapshotReader reader = live.reader();
            CpuSampleCursor cpu = reader.cpuSamples();
            assertEquals(3, cpu.size(), "All 3 CPU samples must be materialized");
            assertEquals(3, reader.methods().size());
            assertEquals("com.example.Repo", reader.methods().dottedClassName(2));
            assertEquals(1, reader.threads().size());
        }
    }

    @Test
    void monitorThreadStateAndProbeEventsStreamEndToEnd() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token",
                LiveFrames.RECORD_MONITORS | LiveFrames.RECORD_PROBES);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        // Send dictionaries before referencing their indices in event frames.
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeMethods(0, List.of(
                LiveDictionary.method("com/example/App", "main", "()V", "App.java", 1))));
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeThreads(0, List.of(
                LiveDictionary.thread("main", "main", 1, 0, 0))));
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeClasses(0, List.of(
                LiveDictionary.classInfo("java/lang/Object", "", 16, -1, 0))));
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeStackNodes(0, List.of(
                LiveDictionary.stackNode(-1, 0, 1, 0))));
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeProbes(0, List.of(
                LiveDictionary.probe("jdbc", "JDBC", false),
                LiveDictionary.probe("http", "HTTP Server", true))));

        agent.send(WireProtocol.FRAME_MONITOR_EVENTS, LiveAccumulator.encodeMonitorEvents(List.of(
                new LiveEvents.MonitorEvent(10 * MS, 0, 0, -1, 0, 4242L, 5 * MS, 0))));
        agent.send(WireProtocol.FRAME_THREAD_STATES, LiveAccumulator.encodeThreadStates(List.of(
                new LiveEvents.ThreadStateChange(10 * MS, 0, VlxFormat.THREAD_STATE_BLOCKED),
                new LiveEvents.ThreadStateChange(20 * MS, 0, VlxFormat.THREAD_STATE_RUNNABLE))));
        agent.send(WireProtocol.FRAME_PROBE_EVENTS, LiveAccumulator.encodeProbeEvents(List.of(
                new LiveEvents.ProbeEvent(30 * MS, 0, 0, 0, 3 * MS,
                        "select * from orders where id = ?", "GET /orders", -1, 0))));

        waitUntil(() -> live.data().durationNanos() >= 30 * MS, "Events did not arrive");

        synchronized (live.lock()) {
            SnapshotReader reader = live.reader();
            assertEquals(1, reader.monitorEvents().count(), "Monitor event count");
            assertEquals(1, reader.probeEvents().count(), "Probe event count");
            // Probe descriptors must materialize into META so probe views display names instead of raw IDs.
            assertEquals("jdbc", reader.meta().get("probe.0.name"));
            assertEquals("HTTP Server", reader.meta().get("probe.1.displayName"));
            assertEquals("true", reader.meta().get("probe.1.split"));
        }
    }

    @Test
    void probePayloadCarriesLiteralTextRatherThanStringPoolIndex() throws Exception {
        // Agent and server maintain independent string pools, so payloads travel inline over the wire.
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_PROBES);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeMethods(0, List.of(
                LiveDictionary.method("com/example/App", "main", "()V", "App.java", 1))));
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeThreads(0, List.of(
                LiveDictionary.thread("main", "main", 1, 0, 0))));
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeStackNodes(0, List.of(
                LiveDictionary.stackNode(-1, 0, 1, 0))));
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeProbes(0, List.of(
                LiveDictionary.probe("jdbc", "JDBC", false))));
        agent.send(WireProtocol.FRAME_PROBE_EVENTS, LiveAccumulator.encodeProbeEvents(List.of(
                new LiveEvents.ProbeEvent(10 * MS, 0, 0, 0, MS,
                        "select 1", "", -1, 0))));

        waitUntil(() -> live.data().durationNanos() >= 10 * MS, "Probe event did not arrive");
        synchronized (live.lock()) {
            var probes = live.reader().probeEvents();
            probes.reset();
            assertTrue(probes.next());
            assertEquals("select 1", probes.payload(), "Probe payload text must arrive intact");
        }
    }

    @Test
    void threadDumpStreamsWithLiveVirtualThreadCount() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_CPU);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeMethods(0, List.of(
                LiveDictionary.method("com/example/App", "main", "()V", "App.java", 1))));
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeThreads(0, List.of(
                LiveDictionary.thread("main", "main", 1, 0, 0),
                LiveDictionary.thread("worker", "main", 2, 0, 0))));
        agent.send(WireProtocol.FRAME_DICTIONARY, LiveDictionary.encodeStackNodes(0, List.of(
                LiveDictionary.stackNode(-1, 0, 1, 0))));

        LiveEvents.ThreadDump dump = new LiveEvents.ThreadDump(
                50 * MS, "Live control command from UI", 1, 1234,
                List.of(
                        new LiveEvents.ThreadDumpEntry(0, 0, VlxFormat.THREAD_STATE_RUNNABLE,
                                0, 0, -1, -1, new long[0], new int[0]),
                        // Blocked on monitor 999 owned by thread 0 while holding monitor 777.
                        new LiveEvents.ThreadDumpEntry(1, 0, VlxFormat.THREAD_STATE_BLOCKED,
                                1, 999L, -1, 0, new long[]{777L}, new int[]{-1})));
        agent.send(WireProtocol.FRAME_THREAD_DUMP, LiveAccumulator.encodeThreadDump(dump));

        waitUntil(() -> live.data().durationNanos() >= 50 * MS, "Thread dump did not arrive");
        synchronized (live.lock()) {
            var dumps = live.reader().threadDumps();
            assertEquals(1, dumps.count());
            var first = dumps.get(0);
            assertEquals(1234, first.liveVirtualThreads());
            assertEquals(2, first.entries().size());
            assertEquals("Live control command from UI", dumps.label(0));
            assertTrue(first.hasLocks());
            var blocked = first.entries().get(1);
            assertEquals(999L, blocked.waitObjectId());
            assertEquals(0, blocked.waitOwnerThreadId());
            assertEquals(1, blocked.held().size());
            assertEquals(777L, blocked.held().get(0).objectId());
        }
    }

    @Test
    void lateArrivingGcDetailsPopulateCollectorName() throws Exception {
        // JVMTI pause timestamps arrive immediately while Java GC notifications arrive asynchronously.
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_CPU);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        // Send JVMTI pause event first without collector name.
        agent.send(WireProtocol.FRAME_GC_EVENTS, LiveAccumulator.encodeGcEvents(List.of(
                new LiveEvents.GcEvent(100 * MS, 5 * MS, "", "", 0, 0, 0))));
        waitUntil(() -> live.data().durationNanos() >= 100 * MS, "GC pause event did not arrive");

        // Send matching GC detail 10 ms apart (within the 50 ms matching window).
        agent.send(WireProtocol.FRAME_GC_DETAILS, LiveAccumulator.encodeGcDetails(List.of(
                new LiveEvents.GcDetail(110 * MS, 5 * MS, "G1 Young Generation",
                        "G1 Evacuation Pause", 80_000_000L, 20_000_000L, false))));

        waitUntil(() -> {
            live.refreshNow();
            synchronized (live.lock()) {
                var gc = live.reader().gcEvents();
                gc.reset();
                return gc.next() && "G1 Young Generation".equals(gc.collectorName());
            }
        }, "GC detail was not matched to pause event");

        synchronized (live.lock()) {
            var gc = live.reader().gcEvents();
            gc.reset();
            assertTrue(gc.next());
            assertEquals("G1 Young Generation", gc.collectorName());
            assertEquals("G1 Evacuation Pause", gc.cause());
            assertEquals(80_000_000L, gc.heapUsedBefore());
            assertEquals(20_000_000L, gc.heapUsedAfter());
        }
    }

    @Test
    void distantGcDetailsAreNotMatchedToUnrelatedPause() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_CPU);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        agent.send(WireProtocol.FRAME_GC_EVENTS, LiveAccumulator.encodeGcEvents(List.of(
                new LiveEvents.GcEvent(100 * MS, 5 * MS, "", "", 0, 0, 0))));
        // 500 ms skew exceeds the 50 ms matching window and must not pair with the earlier pause.
        agent.send(WireProtocol.FRAME_GC_DETAILS, LiveAccumulator.encodeGcDetails(List.of(
                new LiveEvents.GcDetail(600 * MS, 5 * MS, "G1 Old Generation", "System.gc()",
                        1, 1, true))));
        waitUntil(() -> live.data().durationNanos() >= 600 * MS, "GC detail did not arrive");

        live.refreshNow();
        synchronized (live.lock()) {
            var gc = live.reader().gcEvents();
            gc.reset();
            assertTrue(gc.next());
            assertEquals("", gc.collectorName(),
                    "Unmatched pause should keep an empty collector name rather than borrowing an unrelated GC");
        }
    }

    @Test
    void skipsRematerializingWhenDataIsClean() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_TELEMETRY);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        agent.send(WireProtocol.FRAME_TELEMETRY, LiveAccumulator.encodeTelemetry(
                List.of(new LiveEvents.Telemetry(VlxFormat.TELEMETRY_HEAP_USED, 0, 1))));
        waitUntil(() -> {
            synchronized (live.data()) {
                for (LiveEvents.Telemetry point : live.data().telemetryBuffer().toArray(new LiveEvents.Telemetry[0])) {
                    if (point.channel == VlxFormat.TELEMETRY_HEAP_USED && point.value == 1) return true;
                }
                return false;
            }
        }, "Telemetry point did not arrive");

        SnapshotReader first;
        synchronized (live.lock()) {
            first = live.reader();
        }
        assertFalse(live.data().isDirty(), "Materialization should clear dirty flag");

        SnapshotReader second;
        synchronized (live.lock()) {
            second = live.reader();
        }
        assertTrue(first == second, "Reader should be reused without rewriting when data has not changed");
    }

    @Test
    void savedSnapshotMatchesLiveDataWhenOpenedOffline() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_TELEMETRY);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        agent.send(WireProtocol.FRAME_TELEMETRY, LiveAccumulator.encodeTelemetry(List.of(
                new LiveEvents.Telemetry(VlxFormat.TELEMETRY_HEAP_USED, 0, 111_000_000L),
                new LiveEvents.Telemetry(VlxFormat.TELEMETRY_HEAP_USED, 1_000_000_000L, 222_000_000L))));
        waitUntil(() -> live.data().durationNanos() >= 1_000_000_000L, "Telemetry did not arrive");

        Path saved = live.saveSnapshot(dir.resolve("saved.vlxsnap"));
        assertTrue(Files.exists(saved));

        // Reopen through the offline snapshot session path and verify identical contents.
        Session offline = sessions.open(saved.toString());
        assertEquals("snapshot", offline.kind());
        synchronized (offline.lock()) {
            long[] values = offline.reader().telemetry().valuesOf(VlxFormat.TELEMETRY_HEAP_USED);
            assertEquals(2, values.length);
            assertEquals(111_000_000L, values[0]);
            assertEquals(222_000_000L, values[1]);
        }
        assertEquals("4242", offline.meta().get("process.pid"),
                "Handshake process metadata should be persisted into the saved snapshot");
    }

    @Test
    void explainsWhyDisabledStartupRecordingsCannotBeStartedAtRuntime() throws Exception {
        startListener();
        // Enable CPU sampling only; leave allocation sampling disabled.
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_CPU);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        assertTrue(live.canRun(WireProtocol.CMD_START_CPU_SAMPLING));
        assertEquals("", live.whyNot(WireProtocol.CMD_START_CPU_SAMPLING));

        assertFalse(live.canRun(WireProtocol.CMD_START_ALLOC_SAMPLING));
        assertTrue(live.whyNot(WireProtocol.CMD_START_ALLOC_SAMPLING).contains("not enabled at startup"),
                "Actual: " + live.whyNot(WireProtocol.CMD_START_ALLOC_SAMPLING));

        HttpException e = org.junit.jupiter.api.Assertions.assertThrows(HttpException.class,
                () -> live.sendCommand(WireProtocol.CMD_START_ALLOC_SAMPLING, ""));
        assertEquals(409, e.status());
        assertTrue(e.getMessage().contains("alloc=true"),
                "Error message should tell the user how to enable allocation sampling; actual: " + e.getMessage());

        // Commands that do not require startup hooks remain available at all times.
        assertTrue(live.canRun(WireProtocol.CMD_TAKE_HEAP_SNAPSHOT));
        assertTrue(live.canRun(WireProtocol.CMD_SAVE_SNAPSHOT));
        assertTrue(live.canRun(WireProtocol.CMD_ADD_BOOKMARK));
    }

    @Test
    void sendsControlCommandsToAgentWithMonotonicIds() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_CPU);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        long id = live.sendCommand(WireProtocol.CMD_STOP_CPU_SAMPLING, "");
        LiveFrames.Command got = LiveFrames.Command.decode(agent.expect(WireProtocol.FRAME_COMMAND));
        assertEquals(id, got.id, "Command ID must match so replies correlate");
        assertEquals(WireProtocol.CMD_STOP_CPU_SAMPLING, got.cmd);

        long second = live.sendCommand(WireProtocol.CMD_SAVE_SNAPSHOT, "/tmp/x.vlxsnap");
        LiveFrames.Command got2 = LiveFrames.Command.decode(agent.expect(WireProtocol.FRAME_COMMAND));
        assertEquals(second, got2.id);
        assertTrue(second > id, "Command IDs must increase monotonically");
        assertEquals("/tmp/x.vlxsnap", got2.arg);
    }

    @Test
    void retainsSessionAndDataAfterAgentDisconnects() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_TELEMETRY);
        String id = agent.welcome.sessionIdOrReason;
        LiveSession live = (LiveSession) waitForSession(id);

        agent.send(WireProtocol.FRAME_TELEMETRY, LiveAccumulator.encodeTelemetry(
                List.of(new LiveEvents.Telemetry(VlxFormat.TELEMETRY_HEAP_USED, 0, 999))));
        waitUntil(() -> live.data().isDirty(), "Telemetry did not arrive");

        agent.socket.close();
        waitUntil(() -> !live.isConnected(), "Disconnect was not detected");

        // Session stays registered and its collected data remains queryable and saveable.
        assertNotNull(sessions.find(id), "Data collected prior to agent exit must remain accessible");
        synchronized (live.lock()) {
            assertEquals(1, live.reader().telemetry()
                    .valuesOf(VlxFormat.TELEMETRY_HEAP_USED).length);
        }
        assertTrue(Files.exists(live.saveSnapshot(dir.resolve("after-disconnect.vlxsnap"))));

        // Outbound control commands must fail with a clear explanation once disconnected.
        HttpException e = org.junit.jupiter.api.Assertions.assertThrows(HttpException.class,
                () -> live.sendCommand(WireProtocol.CMD_STOP_CPU_SAMPLING, ""));
        assertEquals(409, e.status());
        assertTrue(e.getMessage().toLowerCase(Locale.ROOT).contains("disconnected"),
                "Actual: " + e.getMessage());
    }

    @Test
    void tracksAgentAndServerDropCountsSeparately() throws Exception {
        startListener();
        FakeAgent agent = connect("test-token", LiveFrames.RECORD_CPU);
        LiveSession live = (LiveSession) waitForSession(agent.welcome.sessionIdOrReason);

        LiveFrames.Heartbeat hb = new LiveFrames.Heartbeat();
        hb.timeNanos = 1_000_000_000L;
        hb.droppedEvents = 4321;
        hb.bufferFillPermyriad = 9900;
        agent.send(WireProtocol.FRAME_HEARTBEAT, hb.encode());

        waitUntil(() -> live.data().agentDropped() == 4321, "Heartbeat drop count did not arrive");
        assertEquals(0, live.data().serverDropped(),
                "Server ring buffers have not evicted anything; counters must stay separate");
    }

    @Test
    void multipleAgentsCreateIndependentSessions() throws Exception {
        startListener();
        FakeAgent a = connect("test-token", LiveFrames.RECORD_CPU);
        FakeAgent b = connect("test-token", LiveFrames.RECORD_CPU);

        assertTrue(a.welcome.accepted);
        assertTrue(b.welcome.accepted);
        org.junit.jupiter.api.Assertions.assertNotEquals(
                a.welcome.sessionIdOrReason, b.welcome.sessionIdOrReason,
                "Each attached process must receive its own session");
        waitUntil(() -> sessions.list().size() == 2, "Second session was not registered");
    }

    @Test
    void notifiesListenersForEveryFrameAndLifecycleEvent() throws Exception {
        startListener();
        List<String> seen = new CopyOnWriteArrayList<>();
        CountDownLatch connected = new CountDownLatch(1);
        listener.addListener(new AgentListener.Listener() {
            @Override
            public void onFrame(LiveSession session, FrameCodec.Frame frame) {
                seen.add(frame.typeName());
            }

            @Override
            public void onConnected(LiveSession session) {
                connected.countDown();
            }

            @Override
            public void onDisconnected(LiveSession session, String reason) {
                seen.add("DISCONNECTED");
            }
        });

        FakeAgent agent = connect("test-token", LiveFrames.RECORD_TELEMETRY);
        assertTrue(connected.await(5, TimeUnit.SECONDS), "onConnected listener was not notified");

        agent.send(WireProtocol.FRAME_TELEMETRY, LiveAccumulator.encodeTelemetry(
                List.of(new LiveEvents.Telemetry(VlxFormat.TELEMETRY_HEAP_USED, 0, 1))));
        waitUntil(() -> seen.contains("TELEMETRY"), "TELEMETRY frame was not forwarded to listener");

        agent.socket.close();
        waitUntil(() -> seen.contains("DISCONNECTED"), "onDisconnected listener was not notified");
    }

    // ---------------- Helpers ----------------

    private Session waitForSession(String id) throws InterruptedException {
        waitUntil(() -> sessions.find(id) != null, "Session " + id + " was not registered");
        return sessions.require(id);
    }

    /** Polls until {@code condition} holds on the background frame-reader thread. */
    private static void waitUntil(BooleanSupplier condition, String message)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.get()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError(message + " (timed out after 5 seconds)");
    }

    private interface BooleanSupplier {
        boolean get();
    }

    /** Fake agent writing wire frames directly over a TCP socket. */
    private static final class FakeAgent {
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        LiveFrames.Welcome welcome;

        FakeAgent(Socket socket) throws IOException {
            this.socket = socket;
            this.socket.setSoTimeout(5_000);
            this.in = new BufferedInputStream(socket.getInputStream());
            this.out = new BufferedOutputStream(socket.getOutputStream());
        }

        void send(int type, byte[] payload) throws IOException {
            FrameCodec.write(out, type, payload);
        }

        /** Reads frames until {@code type} arrives, skipping unrelated intermediate frames. */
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

    @Test void probeDetailsCommandsRequireTheIndependentCapability() throws Exception {
        startListener();FakeAgent agent=connect("test-token",LiveFrames.RECORD_PROBES);
        LiveSession live=(LiveSession)waitForSession(agent.welcome.sessionIdOrReason);
        for(int cmd=32;cmd<=35;cmd++) {
            final int command=cmd;assertFalse(live.canRun(command));assertTrue(live.whyNot(command).contains("capability"));
            HttpException failure=org.junit.jupiter.api.Assertions.assertThrows(HttpException.class,()->live.sendCommandAwait(command,"kind=grpc",100));
            assertEquals(409,failure.status());
        }
        assertEquals(35,live.commandAvailability().size());
    }
}
