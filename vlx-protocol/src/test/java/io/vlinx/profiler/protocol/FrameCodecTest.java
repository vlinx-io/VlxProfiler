package io.vlinx.profiler.protocol;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for live wire frame encoding and decoding.
 *
 * <p>Because the live channel bridges a Java server and a C++ agent, boundary cases are pinned
 * down explicitly here: empty payloads, oversized lengths, truncated frames, and back-to-back
 * multi-frame streams.
 */
class FrameCodecTest {

    @Test
    void roundTripSingleFrame() throws IOException {
        byte[] payload = {1, 2, 3, 4, 5};
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameCodec.write(out, WireProtocol.FRAME_TELEMETRY, payload);

        assertEquals(WireProtocol.FRAME_HEADER_SIZE + payload.length, out.size(),
                "Frame header must be fixed at 5 bytes");

        FrameCodec.Frame frame = FrameCodec.read(new ByteArrayInputStream(out.toByteArray()));
        assertNotNull(frame);
        assertEquals(WireProtocol.FRAME_TELEMETRY, frame.type());
        assertEquals("TELEMETRY", frame.typeName());
        assertArrayEquals(payload, frame.payload());
    }

    @Test
    void emptyPayloadFrame() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameCodec.write(out, WireProtocol.FRAME_DETACH, new byte[0]);
        FrameCodec.Frame frame = FrameCodec.read(new ByteArrayInputStream(out.toByteArray()));
        assertNotNull(frame);
        assertEquals(WireProtocol.FRAME_DETACH, frame.type());
        assertEquals(0, frame.payload().length);
    }

    @Test
    void readConsecutiveFramesUntilCleanEof() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameCodec.write(out, WireProtocol.FRAME_HELLO, new byte[]{9});
        FrameCodec.write(out, WireProtocol.FRAME_HEARTBEAT, new byte[0]);
        FrameCodec.write(out, WireProtocol.FRAME_LOG, new byte[]{7, 7});

        InputStream in = new ByteArrayInputStream(out.toByteArray());
        assertEquals(WireProtocol.FRAME_HELLO, FrameCodec.read(in).type());
        assertEquals(WireProtocol.FRAME_HEARTBEAT, FrameCodec.read(in).type());
        FrameCodec.Frame third = FrameCodec.read(in);
        assertEquals(WireProtocol.FRAME_LOG, third.type());
        assertArrayEquals(new byte[]{7, 7}, third.payload());
        assertNull(FrameCodec.read(in), "Clean EOF at frame boundary must return null rather than throwing");
    }

    @Test
    void truncatedFrameThrowsEofException() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameCodec.write(out, WireProtocol.FRAME_TELEMETRY, new byte[]{1, 2, 3, 4, 5, 6, 7, 8});
        byte[] full = out.toByteArray();
        // Drop the last 3 bytes to simulate an abrupt peer crash or dropped socket.
        byte[] truncated = new byte[full.length - 3];
        System.arraycopy(full, 0, truncated, 0, truncated.length);

        assertThrows(EOFException.class,
                () -> FrameCodec.read(new ByteArrayInputStream(truncated)),
                "A truncated frame indicates a broken stream and must not be treated as clean EOF");
    }

    @Test
    void oversizedFrameLengthRejectedWithoutAllocation() {
        // Frame type 1 with length 0x7FFFFFFF; allocating directly would exhaust server heap.
        byte[] evil = {1, (byte) 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        IOException e = assertThrows(IOException.class,
                () -> FrameCodec.read(new ByteArrayInputStream(evil)));
        assertTrue(e.getMessage().contains("exceeds maximum"),
                "Expected frame length limit message, got: " + e.getMessage());
    }

    @Test
    void maxFramePayloadFitsFourByteLengthField() {
        // Header length field is 4 bytes; MAX_FRAME_PAYLOAD must fit within signed 32-bit int bounds.
        assertTrue(WireProtocol.MAX_FRAME_PAYLOAD > 0
                        && WireProtocol.MAX_FRAME_PAYLOAD <= Integer.MAX_VALUE,
                "MAX_FRAME_PAYLOAD must fit within a 4-byte length field");
        assertEquals(5, WireProtocol.FRAME_HEADER_SIZE, "1-byte frame type plus 4-byte length");
    }

    // ---------------- Payload builder & cursor ----------------

    @Test
    void payloadBuilderAndCursorRoundTripAllFieldTypes() {
        byte[] payload = new FrameCodec.Builder()
                .varint(0)
                .varint(1)
                .varint(Long.MAX_VALUE)
                .svarint(-1)
                .svarint(Long.MIN_VALUE)
                .bool(true)
                .bool(false)
                .text("\u4e2d\u6587 and ascii")
                .text("")
                .bytes(new byte[]{10, 20, 30})
                .toByteArray();

        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        assertEquals(0, c.varint());
        assertEquals(1, c.varint());
        assertEquals(Long.MAX_VALUE, c.varint());
        assertEquals(-1, c.svarint());
        assertEquals(Long.MIN_VALUE, c.svarint());
        assertTrue(c.bool());
        assertFalse(c.bool());
        assertEquals("\u4e2d\u6587 and ascii", c.text());
        assertEquals("", c.text());
        assertArrayEquals(new byte[]{10, 20, 30}, c.bytes());
        assertFalse(c.hasMore(), "Cursor should be exhausted");
    }

    @Test
    void cursorThrowsOnReadPastEnd() {
        byte[] payload = new FrameCodec.Builder().varint(42).toByteArray();
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        assertEquals(42, c.varint());
        assertThrows(IllegalArgumentException.class, c::varint,
                "Reading past payload bounds must throw immediately rather than decoding garbage");
    }

    @Test
    void oversizedDeclaredStringLengthThrows() {
        // Craft a payload declaring 100 string bytes with only 3 trailing bytes present.
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(100);
        byte[] head = b.toByteArray();
        byte[] payload = new byte[head.length + 3];
        System.arraycopy(head, 0, payload, 0, head.length);

        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        assertThrows(IllegalArgumentException.class, c::text);
    }

    // ---------------- Typed frame payloads ----------------

    @Test
    void helloFrameRoundTripPreservesAllFields() {
        LiveFrames.Hello sent = new LiveFrames.Hello();
        sent.protocolVersion = WireProtocol.PROTOCOL_VERSION;
        sent.agentVersion = "0.1.0";
        sent.token = "one-time-token";
        sent.pid = 48213;
        sent.processName = "com.demo.Application";
        sent.jvmVersion = "21.0.10+7-LTS";
        sent.jvmVendor = "Eclipse Adoptium";
        sent.osName = "Linux";
        sent.osArch = "aarch64";
        sent.cpuCount = 10;
        sent.startMillis = 1_757_000_000_000L;
        sent.enabledRecordings = LiveFrames.RECORD_CPU | LiveFrames.RECORD_TELEMETRY;

        LiveFrames.Hello got = LiveFrames.Hello.decode(sent.encode());
        assertEquals(sent.protocolVersion, got.protocolVersion);
        assertEquals(sent.agentVersion, got.agentVersion);
        assertEquals(sent.token, got.token);
        assertEquals(sent.pid, got.pid);
        assertEquals(sent.processName, got.processName);
        assertEquals(sent.jvmVersion, got.jvmVersion);
        assertEquals(sent.jvmVendor, got.jvmVendor);
        assertEquals(sent.osName, got.osName);
        assertEquals(sent.osArch, got.osArch);
        assertEquals(sent.cpuCount, got.cpuCount);
        assertEquals(sent.startMillis, got.startMillis);
        assertEquals(sent.enabledRecordings, got.enabledRecordings);

        assertEquals("48213", got.toMeta().get("process.pid"));
        assertEquals("aarch64", got.toMeta().get("os.arch"));
    }

    @Test
    void welcomeFrameReusesFieldForSessionIdOrRejectReason() {
        LiveFrames.Welcome accepted = LiveFrames.Welcome.decode(
                LiveFrames.Welcome.accept("s3", 2000).encode());
        assertTrue(accepted.accepted);
        assertEquals("s3", accepted.sessionIdOrReason);
        assertEquals(2000, accepted.heartbeatMillis);

        LiveFrames.Welcome rejected = LiveFrames.Welcome.decode(
                LiveFrames.Welcome.reject("invalid token").encode());
        assertFalse(rejected.accepted);
        assertEquals("invalid token", rejected.sessionIdOrReason);
    }

    @Test
    void heartbeatPreservesDroppedEventCount() {
        LiveFrames.Heartbeat sent = new LiveFrames.Heartbeat();
        sent.timeNanos = 5_000_000_000L;
        sent.droppedEvents = 1234;
        sent.bufferFillPermyriad = 9800;
        sent.cpuSamplesTotal = 284_310;
        sent.allocSamplesTotal = 176_042;

        LiveFrames.Heartbeat got = LiveFrames.Heartbeat.decode(sent.encode());
        assertEquals(1234, got.droppedEvents, "Dropped event count must propagate to the UI");
        assertEquals(9800, got.bufferFillPermyriad);
        assertEquals(284_310, got.cpuSamplesTotal);
        assertEquals(176_042, got.allocSamplesTotal);
    }

    @Test
    void telemetryBatchRoundTrip() {
        List<LiveFrames.TelemetryPoint> sent = new ArrayList<>();
        sent.add(new LiveFrames.TelemetryPoint(VlxFormat.TELEMETRY_HEAP_USED, 0, 12_345_678));
        sent.add(new LiveFrames.TelemetryPoint(VlxFormat.TELEMETRY_THREAD_COUNT, 1_000_000_000L, 40));
        // Negative values must survive round-trip for signed delta telemetry channels.
        sent.add(new LiveFrames.TelemetryPoint(99, 2_000_000_000L, -500));

        List<LiveFrames.TelemetryPoint> got =
                LiveFrames.decodeTelemetry(LiveFrames.encodeTelemetry(sent));
        assertEquals(3, got.size());
        for (int i = 0; i < 3; i++) {
            assertEquals(sent.get(i).channel, got.get(i).channel);
            assertEquals(sent.get(i).timeNanos, got.get(i).timeNanos);
            assertEquals(sent.get(i).value, got.get(i).value, "Value at point index " + i);
        }
    }

    @Test
    void emptyTelemetryBatchRoundTrip() {
        assertTrue(LiveFrames.decodeTelemetry(
                LiveFrames.encodeTelemetry(new ArrayList<>())).isEmpty());
    }

    @Test
    void commandAndReplyCorrelateById() {
        LiveFrames.Command sent = LiveFrames.Command.of(7,
                WireProtocol.CMD_SAVE_SNAPSHOT, "/tmp/x.vlxsnap");
        LiveFrames.Command got = LiveFrames.Command.decode(sent.encode());
        assertEquals(7, got.id);
        assertEquals(WireProtocol.CMD_SAVE_SNAPSHOT, got.cmd);
        assertEquals("/tmp/x.vlxsnap", got.arg);

        LiveFrames.CommandReply reply = LiveFrames.CommandReply.decode(
                LiveFrames.CommandReply.of(7, true, "Saved to /tmp/x.vlxsnap").encode());
        assertEquals(7, reply.id, "Reply must preserve the originating command ID");
        assertTrue(reply.ok);
    }

    @Test
    void logLinePreservesLevelAndTimestamp() {
        LiveFrames.LogLine got = LiveFrames.LogLine.decode(
                LiveFrames.LogLine.of(LiveFrames.LOG_WARN, 3_000_000_000L,
                        "Buffer full, dropped 12 events").encode());
        assertEquals(LiveFrames.LOG_WARN, got.level);
        assertEquals("warn", got.levelName());
        assertEquals(3_000_000_000L, got.timeNanos);
        assertEquals("Buffer full, dropped 12 events", got.text);
    }

    @Test
    void commandShortNamesRoundTripWithCodes() {
        for (int cmd = WireProtocol.CMD_START_CPU_SAMPLING;
             cmd <= WireProtocol.CMD_ADD_BOOKMARK; cmd++) {
            String name = LiveFrames.commandName(cmd);
            assertFalse("unknown".equals(name), "Command " + cmd + " is missing a short name");
            assertEquals(cmd, LiveFrames.commandCode(name),
                    "Short name " + name + " did not map back to code " + cmd);
        }
        assertEquals(-1, LiveFrames.commandCode("noSuchCommand"));
    }

    @Test
    void requiredRecordingFlagsMatchHookedCommands() {
        // Hook-dependent toggle commands require the category to have been enabled at startup.
        assertEquals(LiveFrames.RECORD_CPU,
                LiveFrames.requiredRecording(WireProtocol.CMD_START_CPU_SAMPLING));
        assertEquals(LiveFrames.RECORD_ALLOC,
                LiveFrames.requiredRecording(WireProtocol.CMD_STOP_ALLOC_SAMPLING));
        assertEquals(LiveFrames.RECORD_MONITORS,
                LiveFrames.requiredRecording(WireProtocol.CMD_START_MONITOR_RECORDING));
        assertEquals(LiveFrames.RECORD_PROBES,
                LiveFrames.requiredRecording(WireProtocol.CMD_START_PROBE));

        // One-shot actions do not depend on pre-installed recording hooks and are always available.
        assertEquals(0, LiveFrames.requiredRecording(WireProtocol.CMD_TAKE_HEAP_SNAPSHOT));
        assertEquals(0, LiveFrames.requiredRecording(WireProtocol.CMD_SAVE_SNAPSHOT));
        assertEquals(0, LiveFrames.requiredRecording(WireProtocol.CMD_ADD_BOOKMARK));
        assertEquals(0, LiveFrames.requiredRecording(WireProtocol.CMD_TAKE_THREAD_DUMP));
    }

    @Test
    void everyFrameTypeHasKnownName() {
        int[] types = {
                WireProtocol.FRAME_HELLO, WireProtocol.FRAME_HEARTBEAT,
                WireProtocol.FRAME_CPU_SAMPLES, WireProtocol.FRAME_ALLOC_SAMPLES,
                WireProtocol.FRAME_TELEMETRY, WireProtocol.FRAME_DICTIONARY,
                WireProtocol.FRAME_THREAD_STATES, WireProtocol.FRAME_MONITOR_EVENTS,
                WireProtocol.FRAME_GC_EVENTS, WireProtocol.FRAME_PROBE_EVENTS,
                WireProtocol.FRAME_HEAP_CHUNK, WireProtocol.FRAME_COMMAND_REPLY,
                WireProtocol.FRAME_LOG, WireProtocol.FRAME_THREAD_DUMP,
                WireProtocol.FRAME_WELCOME, WireProtocol.FRAME_COMMAND,
                WireProtocol.FRAME_DETACH,
        };
        for (int type : types) {
            assertFalse(WireProtocol.frameName(type).startsWith("UNKNOWN"),
                    "Frame type " + type + " has no known name");
        }
        assertTrue(WireProtocol.frameName(200).startsWith("UNKNOWN"));
    }

    @Test
    void independentProbeDetailsCommandsHaveStableNames() {
        String[] names = {"startProbeDetails", "stopProbeDetails", "clearProbeDetails", "configureProbeDetails"};
        for (int i = 0; i < names.length; i++) {
            assertEquals(names[i], LiveFrames.commandName(32 + i));
            assertEquals(32 + i, LiveFrames.commandCode(names[i]));
        }
    }
}
