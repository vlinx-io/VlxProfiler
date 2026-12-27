package io.vlinx.profiler.protocol;

/**
 * Binary format constants for {@code .vlxsnap} snapshot files.
 *
 * <p>Shared contract across the native agent (writer), analysis engine (reader), and CLI
 * (reader/writer). Format changes must preserve forward and backward compatibility: an older
 * engine opening a newer snapshot must safely skip unrecognized sections rather than failing.
 *
 * <p>File layout:
 * <pre>
 *   +----------------------+  0
 *   | File header (48 B)   |
 *   +----------------------+  48
 *   | Section data payloads|   Sections written sequentially; individually compressible
 *   |   ...                |
 *   +----------------------+
 *   | Section index table  |   Placed at EOF because section lengths are unknown upfront
 *   +----------------------+  EOF
 * </pre>
 *
 * <p>Placing the section index table at the end allows the agent to stream sections sequentially
 * without seeking back to rewrite a header directory -- essential when writing over pipes or sockets.
 */
public final class VlxFormat {

    private VlxFormat() {
    }

    /** 8-byte file magic: {@code VLXSNAP\n}. Trailing newline keeps accidental text views cleanly separated. */
    public static final byte[] MAGIC = {'V', 'L', 'X', 'S', 'N', 'A', 'P', '\n'};

    /** Current format version. Major bumps indicate breaking changes; minor bumps indicate additive sections. */
    public static final int FORMAT_VERSION_MAJOR = 1;
    public static final int FORMAT_VERSION_MINOR = 0;

    /** Fixed file header size in bytes. */
    public static final int HEADER_SIZE = 48;

    /** Fixed byte length of each entry in the trailing section index table. */
    public static final int SECTION_ENTRY_SIZE = 40;

    // ---- Section types ----
    // Published IDs are immutable; append new section types strictly at the end.

    /** Snapshot metadata: JVM version, process info, agent options, recording start/end timestamps. */
    public static final int SECTION_META = 1;
    /** String pool. All strings in other sections reference entries by pool index. */
    public static final int SECTION_STRINGS = 2;
    /** Method table: class name, method name, descriptor, source file. */
    public static final int SECTION_METHODS = 3;
    /** Class table: class name, class loader, instance size. */
    public static final int SECTION_CLASSES = 4;
    /** Thread table: thread ID, name, thread group, virtual-thread flag. */
    public static final int SECTION_THREADS = 5;
    /** Call stack table stored as a prefix-sharing tree. */
    public static final int SECTION_STACKS = 6;
    /** CPU sampling events. */
    public static final int SECTION_CPU_SAMPLES = 7;
    /** Object allocation sampling events. */
    public static final int SECTION_ALLOC_SAMPLES = 8;
    /** Telemetries time-series data: heap usage, thread counts, loaded classes, CPU load, etc. */
    public static final int SECTION_TELEMETRY = 9;
    /** Thread state timeline. */
    public static final int SECTION_THREAD_STATES = 10;
    /** Monitor contention and wait events. */
    public static final int SECTION_MONITOR_EVENTS = 11;
    /** Heap object table. */
    public static final int SECTION_HEAP_OBJECTS = 12;
    /** Heap reference edges. */
    public static final int SECTION_HEAP_REFS = 13;
    /** GC root list. */
    public static final int SECTION_HEAP_ROOTS = 14;
    /** GC pause and activity events. */
    public static final int SECTION_GC_EVENTS = 15;
    /** Probe events. */
    public static final int SECTION_PROBE_EVENTS = 16;
    /** Timeline bookmarks. */
    public static final int SECTION_BOOKMARKS = 17;
    /** Thread Dumps. */
    public static final int SECTION_THREAD_DUMPS = 18;
    /**
     * Split contexts for probe events, stored as a parallel array matching
     * {@link #SECTION_PROBE_EVENTS} in length.
     *
     * <p>Stored in a separate section rather than adding fields to {@link #SECTION_PROBE_EVENTS}
     * so existing snapshots remain readable without positional record misalignment.
     */
    public static final int SECTION_PROBE_SPLITS = 19;
    /**
     * Control Objects: long-lived resources (database connections, sockets) that must be closed;
     * instances still open at the end of a recording indicate resource leaks.
     */
    public static final int SECTION_PROBE_CONTROL_OBJECTS = 20;
    /**
     * Primitive summary metadata for heap objects: array length, {@code String} content hash and
     * length, and collection size.
     *
     * <p>Sparse and sorted by ascending {@code objectId} for binary search: absence means
     * unrecorded (distinct from a genuine length of {@code 0}).
     *
     * <p>Disabled by default because tens of millions of arrays and strings on large heaps add
     * hundreds of megabytes and are required only for Heap Walker Inspections.
     */
    public static final int SECTION_HEAP_PRIMITIVES = 21;
    /**
     * Sampled {@code String} contents indexed by content hash.
     *
     * <p>Enables duplicate-string Inspections to display actual string values while bounding
     * snapshot size via a configurable sample cap.
     */
    public static final int SECTION_HEAP_STRING_SAMPLES = 22;
    /**
     * Exceptions aggregated by {@code (exceptionClass, throwSite)} with throw counts.
     *
     * <p>Aggregating by throw site prevents snapshot blowup when frameworks use exceptions such
     * as {@code NoSuchMethodException} or {@code ClassNotFoundException} for control flow
     * thousands of times per second.
     *
     * <p>Disabled by default; enable explicitly via agent option {@code exceptions=true}.
     */
    public static final int SECTION_EXCEPTIONS = 23;

    /**
     * Call Tree recorded in bytecode instrumentation mode: exact invocation counts and cumulative
     * elapsed time per {@code (thread, stackNode)}.
     *
     * <p>Reuses the shared {@link #SECTION_STACKS} prefix tree so the engine renders both CPU
     * sampling and instrumentation recordings through the same Call Tree view, adding an exact
     * invocation count column for instrumented data.
     *
     * <p>Kept separate from {@link #SECTION_CPU_SAMPLES} so exact counted invocations are never
     * conflated with statistical sample weights.
     */
    public static final int SECTION_INSTRUMENT_CALLS = 24;

    /**
     * Request Tracing spans representing units of work executed within this JVM for a distributed trace.
     *
     * <p>Uses W3C Trace Context identifiers (16-byte trace ID, 8-byte span ID) so traces correlate
     * directly with OpenTelemetry collectors without manual ID mapping.
     *
     * <p>Each span records both {@code durationNanos} (total wall-clock elapsed time) and
     * {@code waitNanos} (time spent suspended, blocked, or waiting on locks/I/O rather than
     * executing on CPU). A {@code waitNanos} value of {@code 0} means no wait time was measured
     * on that path (check {@link #TRACE_FLAG_WAIT_MEASURED} to distinguish zero wait from unmeasured).
     *
     * <p>Stored in a dedicated section rather than extending {@link #SECTION_PROBE_EVENTS} to
     * preserve binary compatibility and omit the section completely when tracing is disabled.
     */
    public static final int SECTION_TRACE_SPANS = 25;

    /**
     * Virtual thread mount ledger recording total mounted duration, pinned/parked unmount duration,
     * and mount count per virtual thread.
     *
     * <p>Present only when {@code vthreadmount=true} is enabled on the agent; check
     * {@code vthread.trackMounts} in {@code META} to distinguish disabled tracking from older
     * agents that predate this section.
     *
     * <p>Includes only individually tracked virtual threads and excludes the overflow aggregation
     * bucket ({@code ThreadTable.FLAG_VIRTUAL_BUCKET}), whose carrier-shared time cannot be
     * attributed back to a single virtual thread.
     */
    public static final int SECTION_VTHREAD_LEDGER = 26;

    /** Bounded per-call method entry/exit trace payload, independently versioned. */
    public static final int SECTION_CALL_TRACER = 27;
    public static final int SECTION_COMPLEXITY = 28;
    public static final int SECTION_PROBE_DETAILS = 29;

    /** Local wait-time measurement flags; W3C {@code traceparent} propagates only the low 8 bits. */
    public static final int TRACE_FLAG_WAIT_MEASURED = 0x100;
    public static final int TRACE_FLAG_WAIT_INCOMPLETE = 0x200;

    /** Inbound server span handling an external request in this process. */
    public static final int TRACE_KIND_SERVER = 1;
    /** Outbound client span calling a downstream service from this process. */
    public static final int TRACE_KIND_CLIENT = 2;

    // ---- Section compression ----

    public static final int COMPRESSION_NONE = 0;
    public static final int COMPRESSION_DEFLATE = 1;

    /**
     * Heap objects, reference edges, and primitive summaries remain uncompressed so the Heap
     * Walker can memory-map multi-gigabyte heap snapshots directly without decompressing into RAM.
     */
    public static boolean shouldCompress(int sectionType) {
        return sectionType != SECTION_HEAP_OBJECTS
                && sectionType != SECTION_HEAP_REFS
                && sectionType != SECTION_HEAP_PRIMITIVES;
    }

    // ---- Thread states ----
    // Profiler-level thread classification (not a 1:1 bitmask copy of raw JVMTI thread state flags).

    /** Executing or ready to execute bytecode on a CPU. */
    public static final int THREAD_STATE_RUNNABLE = 0;
    /** Voluntarily parked in {@code Object.wait()}, {@code Thread.sleep()}, {@code LockSupport.park()}, etc. */
    public static final int THREAD_STATE_WAITING = 1;
    /** Blocked waiting to enter a contended {@code synchronized} monitor. */
    public static final int THREAD_STATE_BLOCKED = 2;
    /**
     * Waiting on network socket I/O.
     *
     * <p>Synthesized by the profiler when a thread appears {@code RUNNABLE} to the JVM while
     * parked inside native socket read/write calls, preventing idle database/network waits from
     * polluting CPU views.
     */
    public static final int THREAD_STATE_NET_IO = 3;
    /** Waiting on file I/O, synthesized using native file I/O frame classification. */
    public static final int THREAD_STATE_FILE_IO = 4;
    /** Not yet started or already terminated. */
    public static final int THREAD_STATE_INACTIVE = 5;

    public static final int THREAD_STATE_COUNT = 6;

    public static String threadStateName(int state) {
        switch (state) {
            case THREAD_STATE_RUNNABLE: return "Runnable";
            case THREAD_STATE_WAITING: return "Waiting";
            case THREAD_STATE_BLOCKED: return "Blocked";
            case THREAD_STATE_NET_IO: return "Net I/O";
            case THREAD_STATE_FILE_IO: return "File I/O";
            case THREAD_STATE_INACTIVE: return "Inactive";
            default: return "Unknown(" + state + ")";
        }
    }

    // ---- Telemetry channels ----

    public static final int TELEMETRY_HEAP_USED = 0;
    public static final int TELEMETRY_HEAP_COMMITTED = 1;
    public static final int TELEMETRY_HEAP_MAX = 2;
    public static final int TELEMETRY_NONHEAP_USED = 3;
    public static final int TELEMETRY_NONHEAP_COMMITTED = 4;
    public static final int TELEMETRY_THREAD_COUNT = 5;
    public static final int TELEMETRY_DAEMON_THREAD_COUNT = 6;
    public static final int TELEMETRY_VIRTUAL_THREAD_COUNT = 7;
    public static final int TELEMETRY_CLASS_COUNT = 8;
    public static final int TELEMETRY_CPU_LOAD_PROCESS = 9;
    public static final int TELEMETRY_CPU_LOAD_SYSTEM = 10;
    public static final int TELEMETRY_GC_TIME_CUMULATIVE = 11;
    public static final int TELEMETRY_RECORDED_OBJECTS = 12;
    public static final int TELEMETRY_RECORDED_BYTES = 13;
    public static final int TELEMETRY_CHANNEL_COUNT = 14;

    public static String telemetryChannelName(int channel) {
        switch (channel) {
            case TELEMETRY_HEAP_USED: return "Heap Used";
            case TELEMETRY_HEAP_COMMITTED: return "Heap Committed";
            case TELEMETRY_HEAP_MAX: return "Heap Max";
            case TELEMETRY_NONHEAP_USED: return "Non-Heap Used";
            case TELEMETRY_NONHEAP_COMMITTED: return "Non-Heap Committed";
            case TELEMETRY_THREAD_COUNT: return "Threads";
            case TELEMETRY_DAEMON_THREAD_COUNT: return "Daemon Threads";
            case TELEMETRY_VIRTUAL_THREAD_COUNT: return "Virtual Threads";
            case TELEMETRY_CLASS_COUNT: return "Loaded Classes";
            case TELEMETRY_CPU_LOAD_PROCESS: return "Process CPU Load";
            case TELEMETRY_CPU_LOAD_SYSTEM: return "System CPU Load";
            case TELEMETRY_GC_TIME_CUMULATIVE: return "Cumulative GC Time";
            case TELEMETRY_RECORDED_OBJECTS: return "Recorded Objects";
            case TELEMETRY_RECORDED_BYTES: return "Recorded Bytes";
            default: return "Unknown(" + channel + ")";
        }
    }

    // ---- GC root types ----

    public static final int ROOT_UNKNOWN = 0;
    public static final int ROOT_JNI_GLOBAL = 1;
    public static final int ROOT_JNI_LOCAL = 2;
    public static final int ROOT_JAVA_FRAME = 3;
    public static final int ROOT_NATIVE_STACK = 4;
    public static final int ROOT_STICKY_CLASS = 5;
    public static final int ROOT_THREAD_BLOCK = 6;
    public static final int ROOT_MONITOR_USED = 7;
    public static final int ROOT_THREAD_OBJECT = 8;
    public static final int ROOT_CLASS_LOADER = 9;
    public static final int ROOT_CONSTANT_POOL = 10;

    public static String rootTypeName(int type) {
        switch (type) {
            case ROOT_JNI_GLOBAL: return "JNI Global";
            case ROOT_JNI_LOCAL: return "JNI Local";
            case ROOT_JAVA_FRAME: return "Java Frame";
            case ROOT_NATIVE_STACK: return "Native Stack";
            case ROOT_STICKY_CLASS: return "Sticky Class";
            case ROOT_THREAD_BLOCK: return "Thread Block";
            case ROOT_MONITOR_USED: return "Monitor Used";
            case ROOT_THREAD_OBJECT: return "Thread Object";
            case ROOT_CLASS_LOADER: return "Class Loader";
            case ROOT_CONSTANT_POOL: return "Constant Pool";
            default: return "Unknown(" + type + ")";
        }
    }

    // ---- Reference edge kinds ----

    public static final int REF_FIELD = 0;
    public static final int REF_ARRAY_ELEMENT = 1;
    public static final int REF_STATIC_FIELD = 2;
    public static final int REF_CLASS = 3;
    public static final int REF_CLASS_LOADER = 4;
    public static final int REF_SIGNERS = 5;
    public static final int REF_PROTECTION_DOMAIN = 6;
    public static final int REF_INTERFACE = 7;
    public static final int REF_SUPERCLASS = 8;
    public static final int REF_CONSTANT_POOL = 9;

    // ---- Packed reference type/strength byte ----
    //
    // Low 5 bits store the reference kind (REF_* constants above); high 3 bits store reference
    // strength. Packing both into 1 byte avoids widening the largest section in the snapshot
    // (300M edges * 4 extra bytes = 1.2 GB). Legacy snapshots leave the upper bits at 0, which
    // naturally decodes as REF_STRENGTH_STRONG.
    public static final int REF_KIND_MASK = 0x1F;
    public static final int REF_STRENGTH_SHIFT = 5;

    /** Strong reference keeping the target reachable. */
    public static final int REF_STRENGTH_STRONG = 0;
    /** Soft reference cleared under memory pressure; excluded from Retained Size by default. */
    public static final int REF_STRENGTH_SOFT = 1;
    /** Weak reference cleared on the next GC cycle once no strong/soft paths remain. */
    public static final int REF_STRENGTH_WEAK = 2;
    /** Phantom reference used solely for post-mortem cleanup notification. */
    public static final int REF_STRENGTH_PHANTOM = 3;
    /** Finalizer queue reference awaiting {@code finalize()} execution. */
    public static final int REF_STRENGTH_FINALIZER = 4;

    // ---- Monitor event kinds ----

    public static final int MONITOR_EVENT_BLOCKED = 0;
    public static final int MONITOR_EVENT_WAITED = 1;
}
