package io.vlinx.profiler.protocol;

/**
 * Live streaming wire protocol between the native agent and the profiler server.
 *
 * <p>Every frame follows a uniform envelope:
 * <pre>
 *   +---------+------------+----------------------+
 *   | type u8 | length u32 |   payload (variable) |
 *   +---------+------------+----------------------+
 * </pre>
 * {@code length} is the payload byte count excluding the 5-byte frame header. Payloads above
 * 64 MB are rejected as protocol errors; large transfers such as heap snapshots are split into
 * multiple chunk frames by the agent.
 *
 * <p>Immediately after connecting, the agent initiates the session with {@link #FRAME_HELLO}.
 * Having the agent dial out to the server avoids exposing inbound ports inside containerized
 * target JVMs.
 */
public final class WireProtocol {

    private WireProtocol() {
    }

    public static final int PROTOCOL_VERSION = 1;

    public static final int FRAME_HEADER_SIZE = 5;
    public static final int MAX_FRAME_PAYLOAD = 64 * 1024 * 1024;

    /** Default live agent data channel port (chosen outside common framework port ranges; see README). */
    public static final int DEFAULT_AGENT_PORT = 19871;

    // ---- agent -> server ----

    /** Handshake frame carrying protocol version, agent version, process metadata, and JVM info. */
    public static final int FRAME_HELLO = 1;
    /** Periodic heartbeat carrying agent collection health stats (dropped events, buffer fill level). */
    public static final int FRAME_HEARTBEAT = 2;
    /** Batch of CPU samples. */
    public static final int FRAME_CPU_SAMPLES = 3;
    /** Batch of allocation samples. */
    public static final int FRAME_ALLOC_SAMPLES = 4;
    /** Batch of telemetry data points. */
    public static final int FRAME_TELEMETRY = 5;
    /** Newly observed method, class, thread, and call-stack dictionary definitions. */
    public static final int FRAME_DICTIONARY = 6;
    /** Thread state transitions. */
    public static final int FRAME_THREAD_STATES = 7;
    /** Monitor contention and wait events. */
    public static final int FRAME_MONITOR_EVENTS = 8;
    /** GC pause events. */
    public static final int FRAME_GC_EVENTS = 9;
    /** Probe events. */
    public static final int FRAME_PROBE_EVENTS = 10;
    /**
     * One chunk of a streamed heap snapshot.
     *
     * <p>Heap snapshots can reach hundreds of megabytes across object and reference tables, so
     * they are streamed in chunks. The leading varint in the payload identifies the chunk kind;
     * see {@link HeapChunk}.
     *
     * <p><b>Partial heap transfers must never be exposed.</b> An incomplete object graph still
     * computes a seemingly valid Dominator Tree and class histogram with wrong numbers, so the
     * server commits a heap snapshot only after {@link HeapChunk#KIND_END} arrives.
     */
    public static final int FRAME_HEAP_CHUNK = 11;
    /** Reply to a server control command. */
    public static final int FRAME_COMMAND_REPLY = 12;
    /** Agent log or warning line forwarded to the UI. */
    public static final int FRAME_LOG = 13;
    /** Thread Dump capture result. */
    public static final int FRAME_THREAD_DUMP = 14;
    /**
     * Enriched GC metadata: collector name, cause, and pre/post heap bytes.
     *
     * <p>Sent separately from {@link #FRAME_GC_EVENTS} because JVMTI pause timestamps arrive
     * synchronously while JMX GC notifications arrive asynchronously from Java after the pause
     * event has already been flushed; the server pairs them by timestamp just like offline
     * snapshots (see {@code Profiler::MatchGcDetailsLocked}).
     */
    public static final int FRAME_GC_DETAILS = 15;

    /** Aggregated exception throw sites: count followed by class, method, location+1, stack+1, count, first, last, uncaught. */
    public static final int FRAME_EXCEPTION_SITES = 16;
    /** Active Control Objects snapshot: count followed by id, probe, open, close, stack+1, thread+1, text label. */
    public static final int FRAME_CONTROL_OBJECTS = 17;
    /** Instrumented call counts: count followed by stack+1, thread+1, invocations, totalNanos. */
    public static final int FRAME_INSTRUMENT_CALLS = 18;
    /** Request Tracing spans: count followed by timestamp, traceHi, traceLo, span, parent, duration, wait, thread+1, kind, flags, text operation. */
    public static final int FRAME_TRACE_SPANS = 19;
    /** Recording metadata updates: count followed by key text and value text pairs. */
    public static final int FRAME_META = 20;
    /** Timeline bookmarks: count followed by timestamp, color, flags, text label. */
    public static final int FRAME_BOOKMARKS = 21;

    public static final int FRAME_CALL_TRACER = 22;
    public static final int FRAME_COMPLEXITY = 23;
    public static final int FRAME_PROBE_DETAILS = 24;

    // ---- server -> agent ----

    /** Handshake reply carrying the server-assigned session ID (or rejection reason). */
    public static final int FRAME_WELCOME = 64;
    /** Control command toggling recordings, capturing dumps/snapshots, or updating configuration. */
    public static final int FRAME_COMMAND = 65;
    /** Requests the agent to detach and disarm active recording hooks. */
    public static final int FRAME_DETACH = 66;

    // ---- Control command IDs ----

    public static final int CMD_START_CPU_SAMPLING = 1;
    public static final int CMD_STOP_CPU_SAMPLING = 2;
    public static final int CMD_START_ALLOC_SAMPLING = 3;
    public static final int CMD_STOP_ALLOC_SAMPLING = 4;
    public static final int CMD_START_MONITOR_RECORDING = 5;
    public static final int CMD_STOP_MONITOR_RECORDING = 6;
    public static final int CMD_TAKE_HEAP_SNAPSHOT = 7;
    public static final int CMD_TAKE_THREAD_DUMP = 8;
    public static final int CMD_SAVE_SNAPSHOT = 9;
    public static final int CMD_RUN_GC = 10;
    public static final int CMD_MARK_HEAP = 11;
    public static final int CMD_SET_SAMPLING_INTERVAL = 12;
    public static final int CMD_START_PROBE = 13;
    public static final int CMD_STOP_PROBE = 14;
    public static final int CMD_ADD_BOOKMARK = 15;

    // ---- MBeans browser ----
    //
    // Multiplexed over the existing agent channel instead of opening a separate JMX port so
    // users do not need extra JVM flags or container port mappings to inspect MBeans.
    //
    // Replies carry JSON strings (see MBeanBridge): payloads are small (tens of KB) and MBean
    // attribute value types are dynamically structured.

    /** Lists registered MBean ObjectNames. */
    public static final int CMD_MBEAN_LIST = 16;
    /** Returns attribute metadata, operation metadata, and current attribute values for one MBean. */
    public static final int CMD_MBEAN_INFO = 17;
    /** Reads a single MBean attribute. */
    public static final int CMD_MBEAN_READ = 18;
    /** Writes an MBean attribute (mutates live process state; UI requires explicit confirmation). */
    public static final int CMD_MBEAN_WRITE = 19;
    /** Invokes an MBean operation (mutates live process state). */
    public static final int CMD_MBEAN_INVOKE = 20;
    /** Subscribes to notifications on an MBean. */
    public static final int CMD_MBEAN_SUBSCRIBE = 21;
    /** Unsubscribes from MBean notifications. */
    public static final int CMD_MBEAN_UNSUBSCRIBE = 22;
    /** Drains queued MBean notifications accumulated since the previous poll. */
    public static final int CMD_MBEAN_NOTIFICATIONS = 23;

    public static final int CMD_START_CALL_TRACER = 24;
    public static final int CMD_STOP_CALL_TRACER = 25;
    public static final int CMD_CLEAR_CALL_TRACER = 26;
    public static final int CMD_CONFIGURE_CALL_TRACER = 27;
    public static final int CMD_START_COMPLEXITY = 28;
    public static final int CMD_STOP_COMPLEXITY = 29;
    public static final int CMD_CLEAR_COMPLEXITY = 30;
    public static final int CMD_CONFIGURE_COMPLEXITY = 31;
    public static final int CMD_START_PROBE_DETAILS = 32;
    public static final int CMD_STOP_PROBE_DETAILS = 33;
    public static final int CMD_CLEAR_PROBE_DETAILS = 34;
    public static final int CMD_CONFIGURE_PROBE_DETAILS = 35;

    public static String frameName(int type) {
        switch (type) {
            case FRAME_CALL_TRACER: return "CALL_TRACER";
            case FRAME_COMPLEXITY: return "COMPLEXITY";
            case FRAME_PROBE_DETAILS: return "PROBE_DETAILS";
            case FRAME_HELLO: return "HELLO";
            case FRAME_HEARTBEAT: return "HEARTBEAT";
            case FRAME_CPU_SAMPLES: return "CPU_SAMPLES";
            case FRAME_ALLOC_SAMPLES: return "ALLOC_SAMPLES";
            case FRAME_TELEMETRY: return "TELEMETRY";
            case FRAME_DICTIONARY: return "DICTIONARY";
            case FRAME_THREAD_STATES: return "THREAD_STATES";
            case FRAME_MONITOR_EVENTS: return "MONITOR_EVENTS";
            case FRAME_GC_EVENTS: return "GC_EVENTS";
            case FRAME_PROBE_EVENTS: return "PROBE_EVENTS";
            case FRAME_HEAP_CHUNK: return "HEAP_CHUNK";
            case FRAME_COMMAND_REPLY: return "COMMAND_REPLY";
            case FRAME_LOG: return "LOG";
            case FRAME_THREAD_DUMP: return "THREAD_DUMP";
            case FRAME_GC_DETAILS: return "GC_DETAILS";
            case FRAME_EXCEPTION_SITES: return "EXCEPTION_SITES";
            case FRAME_CONTROL_OBJECTS: return "CONTROL_OBJECTS";
            case FRAME_INSTRUMENT_CALLS: return "INSTRUMENT_CALLS";
            case FRAME_TRACE_SPANS: return "TRACE_SPANS";
            case FRAME_META: return "META";
            case FRAME_BOOKMARKS: return "BOOKMARKS";
            case FRAME_WELCOME: return "WELCOME";
            case FRAME_COMMAND: return "COMMAND";
            case FRAME_DETACH: return "DETACH";
            default: return "UNKNOWN(" + type + ")";
        }
    }
}
