package io.vlinx.profiler.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Payload layouts and codecs for live wire frames.
 *
 * <p>{@link WireProtocol} defines frame type IDs, while this class defines the binary payload
 * following each frame header. Keeping them separate isolates evolving payload fields here
 * while the framing layer remains stable.
 *
 * <h2>Schema Evolution Rules</h2>
 *
 * <p><b>New fields may only be appended to the end of a record; never insert fields in the
 * middle or change existing field types.</b> Positional decoding means inserting a field shifts
 * every subsequent value into plausible-looking garbage rather than throwing an exception.
 * Breaking layout changes must bump {@link WireProtocol#PROTOCOL_VERSION} so incompatible peers
 * are rejected during the handshake.
 *
 * <p>Decoders ignore trailing unknown fields (checked via {@link FrameCodec.Cursor#hasMore()}),
 * allowing an older server to read known fields from a newer agent.
 *
 * <h2>Time Base</h2>
 *
 * <p>All {@code timeNanos} fields are <b>nanoseconds elapsed since recording start</b>, matching
 * snapshot sections. Relative timestamps keep varints compact and avoid clock-skew issues
 * between agent and server hosts; the wall-clock anchor ({@link Hello#startMillis}) sent once
 * during the handshake converts relative nanoseconds back to wall time on the server.
 */
public final class LiveFrames {

    private LiveFrames() {
    }

    // ================= Handshake =================

    /** Initial handshake frame sent by the agent upon connecting. */
    public static final class Hello {
        public int protocolVersion;
        public String agentVersion = "";
        /** One-time authentication token written by the server to an owner-only file; never placed in URLs or command lines. */
        public String token = "";
        public long pid;
        public String processName = "";
        public String jvmVersion = "";
        public String jvmVendor = "";
        public String osName = "";
        public String osArch = "";
        public int cpuCount;
        /** Wall-clock epoch milliseconds at recording start, used to anchor relative nanosecond timestamps. */
        public long startMillis;
        /** Bitmask of recording categories armed at startup; see {@link #RECORD_CPU} and siblings. */
        public int enabledRecordings;

        public byte[] encode() {
            return new FrameCodec.Builder(256)
                    .varint(protocolVersion)
                    .text(agentVersion)
                    .text(token)
                    .varint(pid)
                    .text(processName)
                    .text(jvmVersion)
                    .text(jvmVendor)
                    .text(osName)
                    .text(osArch)
                    .varint(cpuCount)
                    .varint(startMillis)
                    .varint(enabledRecordings)
                    .toByteArray();
        }

        public static Hello decode(byte[] payload) {
            FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
            Hello h = new Hello();
            h.protocolVersion = c.varintAsInt();
            h.agentVersion = c.text();
            h.token = c.text();
            h.pid = c.varint();
            h.processName = c.text();
            h.jvmVersion = c.text();
            h.jvmVendor = c.text();
            h.osName = c.text();
            h.osArch = c.text();
            h.cpuCount = c.varintAsInt();
            h.startMillis = c.varint();
            h.enabledRecordings = c.varintAsInt();
            return h;
        }

        /** Converts handshake fields to the key-value map used in snapshot {@code META} sections. */
        public Map<String, String> toMeta() {
            Map<String, String> meta = new LinkedHashMap<>();
            meta.put("agent.version", agentVersion);
            meta.put("process.pid", Long.toString(pid));
            meta.put("process.name", processName);
            meta.put("jvm.version", jvmVersion);
            meta.put("jvm.vendor", jvmVendor);
            meta.put("os.name", osName);
            meta.put("os.arch", osArch);
            meta.put("cpu.count", Integer.toString(cpuCount));
            return meta;
        }
    }

    /** Recording categories armed at startup; unarmed categories cannot be toggled on at runtime and are disabled in the UI. */
    public static final int RECORD_CPU = 1;
    public static final int RECORD_ALLOC = 1 << 1;
    public static final int RECORD_MONITORS = 1 << 2;
    public static final int RECORD_PROBES = 1 << 3;
    public static final int RECORD_TELEMETRY = 1 << 4;

    /** Handshake response sent by the server. */
    public static final class Welcome {
        public boolean accepted;
        /** Assigned session ID when {@code accepted} is true, or rejection reason when false. */
        public String sessionIdOrReason = "";
        /** Requested agent heartbeat interval in milliseconds. */
        public int heartbeatMillis = 2000;

        public static Welcome accept(String sessionId, int heartbeatMillis) {
            Welcome w = new Welcome();
            w.accepted = true;
            w.sessionIdOrReason = sessionId;
            w.heartbeatMillis = heartbeatMillis;
            return w;
        }

        public static Welcome reject(String reason) {
            Welcome w = new Welcome();
            w.accepted = false;
            w.sessionIdOrReason = reason;
            return w;
        }

        public byte[] encode() {
            return new FrameCodec.Builder(64)
                    .bool(accepted)
                    .text(sessionIdOrReason)
                    .varint(heartbeatMillis)
                    .toByteArray();
        }

        public static Welcome decode(byte[] payload) {
            FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
            Welcome w = new Welcome();
            w.accepted = c.bool();
            w.sessionIdOrReason = c.text();
            w.heartbeatMillis = c.varintAsInt();
            return w;
        }
    }

    // ================= Heartbeat =================

    /**
     * Periodic agent heartbeat carrying collection health counters.
     *
     * <p>{@code droppedEvents} must always surface in the UI because a clipped trace otherwise
     * looks indistinguishable from a lossless recording.
     */
    public static final class Heartbeat {
        public long timeNanos;
        public long droppedEvents;
        /** Agent ring-buffer fill level in permyriad (parts per 10,000). */
        public int bufferFillPermyriad;
        public long cpuSamplesTotal;
        public long allocSamplesTotal;

        public byte[] encode() {
            return new FrameCodec.Builder(48)
                    .varint(timeNanos)
                    .varint(droppedEvents)
                    .varint(bufferFillPermyriad)
                    .varint(cpuSamplesTotal)
                    .varint(allocSamplesTotal)
                    .toByteArray();
        }

        public static Heartbeat decode(byte[] payload) {
            FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
            Heartbeat h = new Heartbeat();
            h.timeNanos = c.varint();
            h.droppedEvents = c.varint();
            h.bufferFillPermyriad = c.varintAsInt();
            h.cpuSamplesTotal = c.varint();
            h.allocSamplesTotal = c.varint();
            return h;
        }
    }

    // ================= Telemetries =================

    /** A single telemetry time-series sample point. */
    public static final class TelemetryPoint {
        public final int channel;
        public final long timeNanos;
        public final long value;

        public TelemetryPoint(int channel, long timeNanos, long value) {
            this.channel = channel;
            this.timeNanos = timeNanos;
            this.value = value;
        }
    }

    /**
     * Encodes a batch of telemetry sample points.
     *
     * <p>Values use signed zigzag varints so future delta-based channels can carry negative
     * values without breaking the wire format.
     */
    public static byte[] encodeTelemetry(List<TelemetryPoint> points) {
        FrameCodec.Builder b = new FrameCodec.Builder(16 + points.size() * 12);
        b.varint(points.size());
        for (TelemetryPoint p : points) {
            b.varint(p.channel);
            b.varint(p.timeNanos);
            b.svarint(p.value);
        }
        return b.toByteArray();
    }

    public static List<TelemetryPoint> decodeTelemetry(byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        int n = c.varintAsInt();
        List<TelemetryPoint> points = new ArrayList<>(Math.min(n, 4096));
        for (int i = 0; i < n; i++) {
            int channel = c.varintAsInt();
            long time = c.varint();
            long value = c.svarint();
            points.add(new TelemetryPoint(channel, time, value));
        }
        return points;
    }

    // ================= Logs =================

    public static final int LOG_DEBUG = 0;
    public static final int LOG_INFO = 1;
    public static final int LOG_WARN = 2;
    public static final int LOG_ERROR = 3;

    /** Log message emitted by the agent and forwarded to the UI. */
    public static final class LogLine {
        public int level;
        public long timeNanos;
        public String text = "";

        public static LogLine of(int level, long timeNanos, String text) {
            LogLine l = new LogLine();
            l.level = level;
            l.timeNanos = timeNanos;
            l.text = text;
            return l;
        }

        public byte[] encode() {
            return new FrameCodec.Builder(64)
                    .varint(level).varint(timeNanos).text(text).toByteArray();
        }

        public static LogLine decode(byte[] payload) {
            FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
            LogLine l = new LogLine();
            l.level = c.varintAsInt();
            l.timeNanos = c.varint();
            l.text = c.text();
            return l;
        }

        public String levelName() {
            switch (level) {
                case LOG_DEBUG: return "debug";
                case LOG_INFO: return "info";
                case LOG_WARN: return "warn";
                case LOG_ERROR: return "error";
                default: return "info";
            }
        }
    }

    // ================= Control Commands =================

    /**
     * Downlink control command sent from server to agent.
     *
     * <p>Each command carries a correlation {@code id} so concurrent actions (such as taking a
     * heap snapshot while saving a snapshot file) match their respective {@link CommandReply}s.
     */
    public static final class Command {
        public long id;
        public int cmd;
        /** Command argument (file path for saving snapshots, label for bookmarks, nanosecond period for sampling interval, or empty string). */
        public String arg = "";

        public static Command of(long id, int cmd, String arg) {
            Command c = new Command();
            c.id = id;
            c.cmd = cmd;
            c.arg = arg == null ? "" : arg;
            return c;
        }

        public byte[] encode() {
            return new FrameCodec.Builder(48)
                    .varint(id).varint(cmd).text(arg).toByteArray();
        }

        public static Command decode(byte[] payload) {
            FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
            Command cmd = new Command();
            cmd.id = c.varint();
            cmd.cmd = c.varintAsInt();
            cmd.arg = c.text();
            return cmd;
        }
    }

    /** Agent reply to a {@link Command}. */
    public static final class CommandReply {
        public long id;
        public boolean ok;
        /** Result payload or status message on success (e.g. saved snapshot path), or error reason on failure. */
        public String text = "";

        public static CommandReply of(long id, boolean ok, String text) {
            CommandReply r = new CommandReply();
            r.id = id;
            r.ok = ok;
            r.text = text == null ? "" : text;
            return r;
        }

        public byte[] encode() {
            return new FrameCodec.Builder(64)
                    .varint(id).bool(ok).text(text).toByteArray();
        }

        public static CommandReply decode(byte[] payload) {
            FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
            CommandReply r = new CommandReply();
            r.id = c.varint();
            r.ok = c.bool();
            r.text = c.text();
            return r;
        }
    }

    /**
     * Human-readable short command name used over HTTP / WebSocket instead of numeric wire codes.
     *
     * <p>Numeric codes appear only on the binary agent stream so frontend traffic such as
     * {@code {"cmd":"startCpuSampling"}} remains self-explanatory when inspecting requests.
     */
    public static String commandName(int cmd) {
        switch (cmd) {
            case WireProtocol.CMD_START_CALL_TRACER: return "startCallTracer";
            case WireProtocol.CMD_STOP_CALL_TRACER: return "stopCallTracer";
            case WireProtocol.CMD_CLEAR_CALL_TRACER: return "clearCallTracer";
            case WireProtocol.CMD_CONFIGURE_CALL_TRACER: return "configureCallTracer";
            case WireProtocol.CMD_START_COMPLEXITY: return "startComplexity";
            case WireProtocol.CMD_STOP_COMPLEXITY: return "stopComplexity";
            case WireProtocol.CMD_CLEAR_COMPLEXITY: return "clearComplexity";
            case WireProtocol.CMD_CONFIGURE_COMPLEXITY: return "configureComplexity";
            case WireProtocol.CMD_START_PROBE_DETAILS: return "startProbeDetails";
            case WireProtocol.CMD_STOP_PROBE_DETAILS: return "stopProbeDetails";
            case WireProtocol.CMD_CLEAR_PROBE_DETAILS: return "clearProbeDetails";
            case WireProtocol.CMD_CONFIGURE_PROBE_DETAILS: return "configureProbeDetails";
            case WireProtocol.CMD_START_CPU_SAMPLING: return "startCpuSampling";
            case WireProtocol.CMD_STOP_CPU_SAMPLING: return "stopCpuSampling";
            case WireProtocol.CMD_START_ALLOC_SAMPLING: return "startAllocSampling";
            case WireProtocol.CMD_STOP_ALLOC_SAMPLING: return "stopAllocSampling";
            case WireProtocol.CMD_START_MONITOR_RECORDING: return "startMonitorRecording";
            case WireProtocol.CMD_STOP_MONITOR_RECORDING: return "stopMonitorRecording";
            case WireProtocol.CMD_TAKE_HEAP_SNAPSHOT: return "takeHeapSnapshot";
            case WireProtocol.CMD_TAKE_THREAD_DUMP: return "takeThreadDump";
            case WireProtocol.CMD_SAVE_SNAPSHOT: return "saveSnapshot";
            case WireProtocol.CMD_RUN_GC: return "runGc";
            case WireProtocol.CMD_MARK_HEAP: return "markHeap";
            case WireProtocol.CMD_SET_SAMPLING_INTERVAL: return "setSamplingInterval";
            case WireProtocol.CMD_START_PROBE: return "startProbe";
            case WireProtocol.CMD_STOP_PROBE: return "stopProbe";
            case WireProtocol.CMD_ADD_BOOKMARK: return "addBookmark";
            case WireProtocol.CMD_MBEAN_LIST: return "mbeanList";
            case WireProtocol.CMD_MBEAN_INFO: return "mbeanInfo";
            case WireProtocol.CMD_MBEAN_READ: return "mbeanRead";
            case WireProtocol.CMD_MBEAN_WRITE: return "mbeanWrite";
            case WireProtocol.CMD_MBEAN_INVOKE: return "mbeanInvoke";
            case WireProtocol.CMD_MBEAN_SUBSCRIBE: return "mbeanSubscribe";
            case WireProtocol.CMD_MBEAN_UNSUBSCRIBE: return "mbeanUnsubscribe";
            case WireProtocol.CMD_MBEAN_NOTIFICATIONS: return "mbeanNotifications";
            default: return "unknown";
        }
    }

    /** Resolves a short command name to its numeric wire code, or {@code -1} if unknown. */
    public static int commandCode(String name) {
        for (int cmd = 1; cmd <= WireProtocol.CMD_CONFIGURE_PROBE_DETAILS; cmd++) {
            if (commandName(cmd).equals(name)) {
                return cmd;
            }
        }
        return -1;
    }

    /**
     * Returns the startup recording capability flag required by {@code cmd}, or {@code 0} if none.
     *
     * <p>{@code Profiler::SetRecording} on the agent can only toggle categories whose JVMTI or
     * bytecode hooks were installed at startup (see {@code SetRecording} in {@code profiler.cpp}).
     * The UI uses this mask to disable unavailable controls with an explanation.
     *
     * @return required {@code RECORD_*} bit, or {@code 0} when no startup hook is required
     */
    public static int requiredRecording(int cmd) {
        switch (cmd) {
            case WireProtocol.CMD_START_CPU_SAMPLING:
            case WireProtocol.CMD_STOP_CPU_SAMPLING:
            case WireProtocol.CMD_SET_SAMPLING_INTERVAL:
                return RECORD_CPU;
            case WireProtocol.CMD_START_ALLOC_SAMPLING:
            case WireProtocol.CMD_STOP_ALLOC_SAMPLING:
                return RECORD_ALLOC;
            case WireProtocol.CMD_START_MONITOR_RECORDING:
            case WireProtocol.CMD_STOP_MONITOR_RECORDING:
                return RECORD_MONITORS;
            case WireProtocol.CMD_START_PROBE:
            case WireProtocol.CMD_STOP_PROBE:
                return RECORD_PROBES;
            default:
                // Heap snapshots, thread dumps, snapshot saves, bookmarks, GC triggers, heap marks,
                // and MBean operations are one-shot actions that do not depend on pre-installed hooks.
                return 0;
        }
    }
}
