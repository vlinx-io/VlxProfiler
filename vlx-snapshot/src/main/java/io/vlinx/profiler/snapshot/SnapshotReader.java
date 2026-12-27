package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reader for {@code .vlxsnap} binary snapshot files.
 *
 * <p>Two core design rules apply:
 * <ol>
 *   <li>Heap object, reference, and primitive sections are memory-mapped rather than loaded into
 *       the JVM heap so multi-tens-of-GB heap dumps open in constant memory;</li>
 *   <li>Unrecognized section types are skipped without error so snapshots written by newer agents
 *       remain readable in older analysis engines.</li>
 * </ol>
 *
 * <p>Sections are parsed lazily and cached on first access. Opening a snapshot reads only the
 * fixed file header and section directory table.
 *
 * <p>Not thread-safe during lazy section initialization: for concurrent analysis, materialize
 * the required sections on a single thread first; the returned section data structures are
 * read-only and safe for concurrent indexed access.
 */
public final class SnapshotReader implements Closeable {

    private final FileChannel channel;
    private final List<SectionEntry> sections = new ArrayList<>();
    private final int versionMajor;
    private final int versionMinor;
    private final int headerFlags;
    private final long createdAtMillis;
    private final long baseNanos;

    private SnapshotMeta meta;
    private StringPool strings;
    private MethodTable methods;
    private ClassTable classes;
    private ThreadTable threads;
    private VirtualThreadLedger virtualThreadLedger;
    private StackTree stacks;
    private CpuSampleCursor cpuSamples;
    private AllocSampleCursor allocSamples;
    private TelemetrySeries telemetry;
    private MonitorEventCursor monitorEvents;
    private ThreadDumps threadDumps;
    private GcEventCursor gcEvents;
    private BookmarkCursor bookmarks;
    private ExceptionSiteCursor exceptionSites;
    private InstrumentCallCursor instrumentCalls;
    private TraceSpanCursor traceSpans;
    private ProbeEventCursor probeEvents;
    private ControlObjectCursor controlObjects;
    private HeapRoots heapRoots;
    private HeapGraph heapGraph;
    private HeapPrimitives heapPrimitives;

    private SnapshotReader(FileChannel channel) throws IOException {
        this.channel = channel;
        byte[] header = readAt(0, VlxFormat.HEADER_SIZE);
        for (int i = 0; i < VlxFormat.MAGIC.length; i++) {
            if (header[i] != VlxFormat.MAGIC[i]) {
                throw new SnapshotFormatException("Not a vlx snapshot file: invalid magic bytes");
            }
        }
        ByteReader r = new ByteReader(header, 8, VlxFormat.HEADER_SIZE - 8);
        this.versionMajor = r.u8() | (r.u8() << 8);
        this.versionMinor = r.u8() | (r.u8() << 8);
        this.headerFlags = r.u32();
        this.createdAtMillis = r.u64();
        this.baseNanos = r.u64();
        long tableOffset = r.u64();
        int sectionCount = r.u32();

        if (versionMajor != VlxFormat.FORMAT_VERSION_MAJOR) {
            throw new SnapshotFormatException("Unsupported snapshot major version " + versionMajor
                    + "; this engine only supports version " + VlxFormat.FORMAT_VERSION_MAJOR);
        }
        if (tableOffset <= 0 || sectionCount < 0) {
            throw new SnapshotFormatException("Invalid section table offset; snapshot file may be truncated");
        }
        byte[] table = readAt(tableOffset, sectionCount * VlxFormat.SECTION_ENTRY_SIZE);
        ByteReader tr = new ByteReader(table);
        for (int i = 0; i < sectionCount; i++) {
            int type = tr.u32();
            int compression = tr.u32();
            long offset = tr.u64();
            long stored = tr.u64();
            long raw = tr.u64();
            long elements = tr.u64();
            sections.add(new SectionEntry(type, compression, offset, stored, raw, elements));
        }
    }

    public static SnapshotReader open(Path path) throws IOException {
        FileChannel ch = FileChannel.open(path, StandardOpenOption.READ);
        try {
            return new SnapshotReader(ch);
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
    }

    // ---------------- Section directory table ----------------

    public List<SectionEntry> sections() {
        return List.copyOf(sections);
    }

    public boolean hasSection(int type) {
        return find(type) != null;
    }

    private SectionEntry find(int type) {
        for (SectionEntry e : sections) {
            if (e.type() == type) {
                return e;
            }
        }
        return null;
    }

    // ---------------- Sections ----------------

    public SnapshotMeta meta() {
        if (meta == null) {
            Map<String, String> entries = new LinkedHashMap<>();
            SectionEntry e = find(VlxFormat.SECTION_META);
            if (e != null) {
                ByteReader r = reader(e);
                int count = r.varintAsInt();
                for (int i = 0; i < count; i++) {
                    String key = r.utf8();
                    entries.put(key, r.utf8());
                }
            }
            meta = new SnapshotMeta(versionMajor, versionMinor, headerFlags,
                    createdAtMillis, baseNanos, entries);
        }
        return meta;
    }

    public StringPool strings() {
        if (strings == null) {
            SectionEntry e = find(VlxFormat.SECTION_STRINGS);
            if (e == null) {
                strings = StringPool.empty();
            } else {
                ByteReader r = reader(e);
                int count = r.varintAsInt();
                String[] values = new String[count];
                for (int i = 0; i < count; i++) {
                    values[i] = r.utf8();
                }
                strings = new StringPool(values);
            }
        }
        return strings;
    }

    public MethodTable methods() {
        if (methods == null) {
            SectionEntry e = find(VlxFormat.SECTION_METHODS);
            if (e == null) {
                methods = MethodTable.empty(strings());
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                int[] cls = new int[n];
                int[] name = new int[n];
                int[] sig = new int[n];
                int[] src = new int[n];
                int[] flags = new int[n];
                for (int i = 0; i < n; i++) {
                    cls[i] = r.varintAsInt();
                    name[i] = r.varintAsInt();
                    sig[i] = r.varintAsInt();
                    src[i] = r.varintAsInt();
                    flags[i] = r.varintAsInt();
                }
                methods = new MethodTable(strings(), cls, name, sig, src, flags);
            }
        }
        return methods;
    }

    public ClassTable classes() {
        if (classes == null) {
            SectionEntry e = find(VlxFormat.SECTION_CLASSES);
            if (e == null) {
                classes = ClassTable.empty(strings());
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                int[] name = new int[n];
                int[] loader = new int[n];
                long[] size = new long[n];
                int[] superId = new int[n];
                int[] flags = new int[n];
                for (int i = 0; i < n; i++) {
                    name[i] = r.varintAsInt();
                    loader[i] = r.varintAsInt();
                    size[i] = r.varint();
                    superId[i] = (int) (r.varint() - 1);   // Stored as id + 1 on disk; 0 denotes no superclass
                    flags[i] = r.varintAsInt();
                }
                classes = new ClassTable(strings(), name, loader, size, superId, flags);
            }
        }
        return classes;
    }

    public ThreadTable threads() {
        if (threads == null) {
            SectionEntry e = find(VlxFormat.SECTION_THREADS);
            if (e == null) {
                threads = ThreadTable.empty(strings());
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                int[] name = new int[n];
                int[] group = new int[n];
                long[] osId = new long[n];
                long[] start = new long[n];
                int[] flags = new int[n];
                for (int i = 0; i < n; i++) {
                    name[i] = r.varintAsInt();
                    group[i] = r.varintAsInt();
                    osId[i] = r.svarint();
                    start[i] = r.varint();
                    flags[i] = r.varintAsInt();
                }
                threads = new ThreadTable(strings(), name, group, osId, start, flags);
            }
        }
        return threads;
    }

    /**
     * Virtual thread mount/unmount ledger. Returns an empty ledger ({@link VirtualThreadLedger#isPresent()}
     * is false) when virtual thread mount tracking was not enabled.
     */
    public VirtualThreadLedger virtualThreadLedger() {
        if (virtualThreadLedger == null) {
            SectionEntry e = find(VlxFormat.SECTION_VTHREAD_LEDGER);
            if (e == null) {
                virtualThreadLedger = VirtualThreadLedger.empty();
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                int[] id = new int[n];
                long[] mounted = new long[n];
                long[] unmounted = new long[n];
                int[] mounts = new int[n];
                for (int i = 0; i < n; i++) {
                    id[i] = r.varintAsInt();
                    mounted[i] = r.varint();
                    unmounted[i] = r.varint();
                    mounts[i] = r.varintAsInt();
                }
                virtualThreadLedger =
                        VirtualThreadLedger.of(id, mounted, unmounted, mounts, threads().size());
            }
        }
        return virtualThreadLedger;
    }

    public StackTree stacks() {
        if (stacks == null) {
            SectionEntry e = find(VlxFormat.SECTION_STACKS);
            if (e == null) {
                stacks = StackTree.empty();
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                int[] parent = new int[n];
                int[] method = new int[n];
                int[] line = new int[n];
                int[] bci = new int[n];
                for (int i = 0; i < n; i++) {
                    parent[i] = (int) (r.varint() - 1);   // 0 denotes root node (-1)
                    method[i] = r.varintAsInt();
                    line[i] = (int) r.svarint();
                    bci[i] = r.varintAsInt();
                }
                stacks = new StackTree(parent, method, line, bci);
            }
        }
        return stacks;
    }

    public CpuSampleCursor cpuSamples() {
        if (cpuSamples == null) {
            SectionEntry e = find(VlxFormat.SECTION_CPU_SAMPLES);
            if (e == null) {
                cpuSamples = CpuSampleCursor.empty();
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                long[] time = new long[n];
                int[] thread = new int[n];
                int[] stack = new int[n];
                byte[] state = new byte[n];
                long[] weight = new long[n];
                long t = 0;
                for (int i = 0; i < n; i++) {
                    t += r.varint();      // Delta-encoded relative to previous sample
                    time[i] = t;
                    thread[i] = r.varintAsInt();
                    stack[i] = r.varintAsInt();
                    state[i] = (byte) r.varintAsInt();
                    weight[i] = r.varint();
                }
                cpuSamples = new CpuSampleCursor(time, thread, stack, state, weight);
            }
        }
        return cpuSamples;
    }

    public AllocSampleCursor allocSamples() {
        if (allocSamples == null) {
            SectionEntry e = find(VlxFormat.SECTION_ALLOC_SAMPLES);
            if (e == null) {
                allocSamples = AllocSampleCursor.empty();
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                long[] time = new long[n];
                int[] thread = new int[n];
                int[] stack = new int[n];
                int[] classId = new int[n];
                long[] size = new long[n];
                long[] scale = new long[n];
                int[] flags = new int[n];
                long t = 0;
                for (int i = 0; i < n; i++) {
                    t += r.varint();
                    time[i] = t;
                    thread[i] = r.varintAsInt();
                    stack[i] = r.varintAsInt();
                    classId[i] = r.varintAsInt();
                    size[i] = r.varint();
                    scale[i] = r.varint();
                    flags[i] = r.varintAsInt();
                }
                allocSamples = new AllocSampleCursor(time, thread, stack, classId, size, scale, flags);
            }
        }
        return allocSamples;
    }

    public TelemetrySeries telemetry() {
        if (telemetry == null) {
            SectionEntry e = find(VlxFormat.SECTION_TELEMETRY);
            if (e == null) {
                telemetry = TelemetrySeries.empty();
            } else {
                ByteReader r = reader(e);
                int channelCount = r.varintAsInt();
                int[] channels = new int[channelCount];
                long[][] times = new long[channelCount][];
                long[][] values = new long[channelCount][];
                for (int c = 0; c < channelCount; c++) {
                    channels[c] = r.varintAsInt();
                    int n = r.varintAsInt();
                    long[] ts = new long[n];
                    long[] vs = new long[n];
                    long t = 0;
                    long v = 0;
                    for (int i = 0; i < n; i++) {
                        t += r.varint();
                        v += r.svarint();   // Values are zigzag delta-encoded
                        ts[i] = t;
                        vs[i] = v;
                    }
                    times[c] = ts;
                    values[c] = vs;
                }
                telemetry = new TelemetrySeries(channels, times, values);
            }
        }
        return telemetry;
    }

    public MonitorEventCursor monitorEvents() {
        if (monitorEvents == null) {
            SectionEntry e = find(VlxFormat.SECTION_MONITOR_EVENTS);
            if (e == null) {
                monitorEvents = MonitorEventCursor.empty();
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                long[] time = new long[n];
                int[] type = new int[n];
                int[] thread = new int[n];
                int[] owner = new int[n];
                int[] monClass = new int[n];
                long[] monObject = new long[n];
                long[] duration = new long[n];
                int[] stack = new int[n];
                long t = 0;
                for (int i = 0; i < n; i++) {
                    t += r.varint();
                    time[i] = t;
                    type[i] = r.varintAsInt();
                    thread[i] = r.varintAsInt();
                    owner[i] = (int) (r.varint() - 1);
                    monClass[i] = r.varintAsInt();
                    monObject[i] = r.varint();
                    duration[i] = r.varint();
                    stack[i] = r.varintAsInt();
                }
                monitorEvents = new MonitorEventCursor(time, type, thread, owner,
                        monClass, monObject, duration, stack);
            }
        }
        return monitorEvents;
    }

    /**
     * Thread dumps captured during recording; returns an empty {@link ThreadDumps} instance when
     * no dumps were captured.
     */
    public ThreadDumps threadDumps() {
        if (threadDumps == null) {
            SectionEntry e = find(VlxFormat.SECTION_THREAD_DUMPS);
            if (e == null) {
                threadDumps = ThreadDumps.empty(strings());
            } else {
                ByteReader r = reader(e);
                int dumpCount = r.varintAsInt();
                List<ThreadDumps.Dump> dumps = new ArrayList<>(dumpCount);
                for (int d = 0; d < dumpCount; d++) {
                    long time = r.varint();
                    int label = r.varintAsInt();
                    int flags = r.varintAsInt();
                    long liveVirtual = r.varint();
                    int entryCount = r.varintAsInt();
                    List<ThreadDumps.Entry> entries = new ArrayList<>(entryCount);
                    for (int i = 0; i < entryCount; i++) {
                        // Thread ID and stack ID are stored with a +1 offset; 0 denotes absent (-1)
                        int threadId = r.varintAsInt() - 1;
                        int stackId = r.varintAsInt() - 1;
                        int state = r.varintAsInt();
                        int entryFlags = r.varintAsInt();
                        long waitObject = r.varint();
                        int waitClass = r.varintAsInt() - 1;
                        int waitOwner = r.varintAsInt() - 1;
                        int heldCount = r.varintAsInt();
                        List<ThreadDumps.HeldLock> held = heldCount == 0
                                ? List.of() : new ArrayList<>(heldCount);
                        for (int h = 0; h < heldCount; h++) {
                            long objectId = r.varint();
                            int classId = r.varintAsInt() - 1;
                            held.add(new ThreadDumps.HeldLock(objectId, classId));
                        }
                        entries.add(new ThreadDumps.Entry(threadId, stackId, state, entryFlags,
                                waitObject, waitClass, waitOwner, held));
                    }
                    dumps.add(new ThreadDumps.Dump(time, label, flags, liveVirtual, entries));
                }
                threadDumps = new ThreadDumps(strings(), List.copyOf(dumps));
            }
        }
        return threadDumps;
    }

    public ProbeEventCursor probeEvents() {
        if (probeEvents == null) {
            SectionEntry e = find(VlxFormat.SECTION_PROBE_EVENTS);
            if (e == null) {
                probeEvents = ProbeEventCursor.empty(strings());
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                long[] time = new long[n];
                int[] probe = new int[n];
                int[] thread = new int[n];
                int[] stack = new int[n];
                long[] duration = new long[n];
                int[] payload = new int[n];
                long[] control = new long[n];
                int[] flags = new int[n];
                long t = 0;
                for (int i = 0; i < n; i++) {
                    t += r.varint();
                    time[i] = t;
                    probe[i] = r.varintAsInt();
                    thread[i] = r.varintAsInt();
                    stack[i] = r.varintAsInt();
                    duration[i] = r.varint();
                    payload[i] = r.varintAsInt();
                    control[i] = r.varint() - 1;
                    flags[i] = r.varintAsInt();
                }
                // Split contexts live in parallel section SECTION_PROBE_SPLITS; missing entries default to 0.
                int[] splits = new int[n];
                SectionEntry splitEntry = find(VlxFormat.SECTION_PROBE_SPLITS);
                if (splitEntry != null) {
                    ByteReader sr = reader(splitEntry);
                    int splitCount = sr.varintAsInt();
                    for (int i = 0; i < splitCount && i < n; i++) {
                        splits[i] = sr.varintAsInt();
                    }
                }
                probeEvents = new ProbeEventCursor(strings(), time, probe, thread, stack,
                        duration, payload, control, flags, splits);
            }
        }
        return probeEvents;
    }

    public ControlObjectCursor controlObjects() {
        if (controlObjects == null) {
            SectionEntry e = find(VlxFormat.SECTION_PROBE_CONTROL_OBJECTS);
            if (e == null) {
                controlObjects = ControlObjectCursor.empty(strings());
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                long[] id = new long[n];
                int[] probe = new int[n];
                int[] name = new int[n];
                long[] open = new long[n];
                long[] close = new long[n];
                int[] stack = new int[n];
                int[] thread = new int[n];
                long t = 0;
                for (int i = 0; i < n; i++) {
                    t += r.varint();
                    open[i] = t;
                    id[i] = r.varint();
                    probe[i] = r.varintAsInt();
                    name[i] = r.varintAsInt();
                    close[i] = r.varint();
                    stack[i] = (int) (r.varint() - 1);
                    thread[i] = (int) (r.varint() - 1);
                }
                controlObjects = new ControlObjectCursor(strings(), id, probe, name, open,
                        close, stack, thread);
            }
        }
        return controlObjects;
    }

    public GcEventCursor gcEvents() {
        if (gcEvents == null) {
            SectionEntry e = find(VlxFormat.SECTION_GC_EVENTS);
            if (e == null) {
                gcEvents = GcEventCursor.empty(strings());
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                long[] time = new long[n];
                long[] duration = new long[n];
                int[] collector = new int[n];
                int[] cause = new int[n];
                long[] before = new long[n];
                long[] after = new long[n];
                int[] flags = new int[n];
                long t = 0;
                for (int i = 0; i < n; i++) {
                    t += r.varint();
                    time[i] = t;
                    duration[i] = r.varint();
                    collector[i] = r.varintAsInt();
                    cause[i] = r.varintAsInt();
                    before[i] = r.varint();
                    after[i] = r.varint();
                    flags[i] = r.varintAsInt();
                }
                gcEvents = new GcEventCursor(strings(), time, duration, collector, cause,
                        before, after, flags);
            }
        }
        return gcEvents;
    }

    /**
     * Timeline bookmarks marked during recording; returns an empty cursor when absent.
     */
    public BookmarkCursor bookmarks() {
        if (bookmarks == null) {
            SectionEntry e = find(VlxFormat.SECTION_BOOKMARKS);
            if (e == null) {
                bookmarks = BookmarkCursor.empty(strings());
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                long[] time = new long[n];
                int[] name = new int[n];
                int[] color = new int[n];
                int[] flags = new int[n];
                for (int i = 0; i < n; i++) {
                    // Bookmarks store absolute relative timestamps (not delta-encoded; see snapshot_writer.cpp)
                    time[i] = r.varint();
                    name[i] = r.varintAsInt();
                    color[i] = r.varintAsInt();
                    flags[i] = r.varintAsInt();
                }
                bookmarks = new BookmarkCursor(strings(), time, name, color, flags);
            }
        }
        return bookmarks;
    }

    /**
     * Pre-aggregated exception throw sites; returns an empty cursor when exception profiling was disabled.
     */
    public ExceptionSiteCursor exceptionSites() {
        if (exceptionSites == null) {
            SectionEntry e = find(VlxFormat.SECTION_EXCEPTIONS);
            if (e == null) {
                exceptionSites = ExceptionSiteCursor.empty(strings(), classes(), methods());
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                int[] classId = new int[n];
                int[] methodIdx = new int[n];
                int[] location = new int[n];
                int[] stackId = new int[n];
                long[] count = new long[n];
                long[] first = new long[n];
                long[] last = new long[n];
                long[] uncaught = new long[n];
                for (int i = 0; i < n; i++) {
                    classId[i] = r.varintAsInt();
                    methodIdx[i] = r.varintAsInt();
                    location[i] = r.varintAsInt();
                    // Stored with +1 offset; 0 denotes no stack trace (-1)
                    stackId[i] = r.varintAsInt() - 1;
                    count[i] = r.varint();
                    first[i] = r.varint();
                    last[i] = r.varint();
                    uncaught[i] = r.varint();
                }
                exceptionSites = new ExceptionSiteCursor(strings(), classes(), methods(),
                        classId, methodIdx, location, stackId, count, first, last, uncaught);
            }
        }
        return exceptionSites;
    }

    /**
     * Reads and validates an optional versioned CPU recording payload (Call Tracer, Complexity Analysis,
     * or Probe Details), returning {@code null} if the section is absent.
     */
    public byte[] cpuRecording(int section) {
        if (section < 27 || section > 29) {
            throw new IllegalArgumentException("Unknown CPU recording section: " + section);
        }
        SectionEntry e = find(section);
        if (e == null) {
            return null;
        }
        if (e.rawLength() < 0 || e.rawLength() > 32 * 1024 * 1024 || e.elementCount() != 1) {
            throw new IllegalArgumentException("CPU recording section length or element count out of bounds");
        }
        byte[] payload = sectionBytes(e);
        if (section == VlxFormat.SECTION_CALL_TRACER) {
            io.vlinx.profiler.protocol.CallTracerData.decode(payload);
        } else if (section == VlxFormat.SECTION_COMPLEXITY) {
            io.vlinx.profiler.protocol.complexity.ComplexityPayload.validate(payload);
        } else if (section == VlxFormat.SECTION_PROBE_DETAILS) {
            io.vlinx.profiler.protocol.ProbeDetailsData.validate(payload);
        }
        return payload;
    }

    public io.vlinx.profiler.protocol.CallTracerData callTracer() {
        byte[] payload = cpuRecording(VlxFormat.SECTION_CALL_TRACER);
        return payload == null ? null : io.vlinx.profiler.protocol.CallTracerData.decode(payload);
    }

    /**
     * Bytecode-instrumented Call Tree records; returns an empty cursor when instrumentation mode was disabled.
     */
    public InstrumentCallCursor instrumentCalls() {
        if (instrumentCalls == null) {
            SectionEntry e = find(VlxFormat.SECTION_INSTRUMENT_CALLS);
            if (e == null) {
                instrumentCalls = InstrumentCallCursor.empty();
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                int[] stackId = new int[n];
                int[] threadId = new int[n];
                long[] invocations = new long[n];
                long[] totalNanos = new long[n];
                for (int i = 0; i < n; i++) {
                    stackId[i] = r.varintAsInt();
                    // Stored with +1 offset; 0 denotes unknown thread (-1)
                    threadId[i] = r.varintAsInt() - 1;
                    invocations[i] = r.varint();
                    totalNanos[i] = r.varint();
                }
                instrumentCalls = new InstrumentCallCursor(stackId, threadId, invocations,
                        totalNanos);
            }
        }
        return instrumentCalls;
    }

    /**
     * Request Tracing spans; returns an empty cursor when tracing was not recorded.
     */
    public TraceSpanCursor traceSpans() {
        if (traceSpans == null) {
            SectionEntry e = find(VlxFormat.SECTION_TRACE_SPANS);
            if (e == null) {
                traceSpans = TraceSpanCursor.empty();
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                long[] timestamp = new long[n];
                long[] traceHi = new long[n];
                long[] traceLo = new long[n];
                long[] spanId = new long[n];
                long[] parentSpanId = new long[n];
                long[] durationNanos = new long[n];
                long[] waitNanos = new long[n];
                int[] threadId = new int[n];
                int[] nameIdx = new int[n];
                int[] kind = new int[n];
                int[] flags = new int[n];
                long last = 0;
                for (int i = 0; i < n; i++) {
                    // Timestamps are delta-encoded relative to the previous span
                    last += r.varint();
                    timestamp[i] = last;
                    traceHi[i] = r.varint();
                    traceLo[i] = r.varint();
                    spanId[i] = r.varint();
                    parentSpanId[i] = r.varint();
                    durationNanos[i] = r.varint();
                    // Wait duration within the span (clamped to [0, durationNanos] by the recorder)
                    waitNanos[i] = r.varint();
                    // Stored with +1 offset; 0 denotes unknown thread (-1)
                    threadId[i] = r.varintAsInt() - 1;
                    nameIdx[i] = r.varintAsInt();
                    kind[i] = r.varintAsInt();
                    flags[i] = r.varintAsInt();
                }
                traceSpans = new TraceSpanCursor(timestamp, traceHi, traceLo, spanId,
                        parentSpanId, durationNanos, waitNanos, threadId, nameIdx, kind, flags,
                        strings());
            }
        }
        return traceSpans;
    }

    public HeapRoots heapRoots() {
        if (heapRoots == null) {
            SectionEntry e = find(VlxFormat.SECTION_HEAP_ROOTS);
            if (e == null) {
                heapRoots = HeapRoots.empty();
            } else {
                ByteReader r = reader(e);
                int n = r.varintAsInt();
                int[] object = new int[n];
                int[] type = new int[n];
                int[] thread = new int[n];
                int[] stack = new int[n];
                for (int i = 0; i < n; i++) {
                    object[i] = r.varintAsInt();
                    type[i] = r.varintAsInt();
                    thread[i] = (int) (r.varint() - 1);
                    stack[i] = (int) (r.varint() - 1);
                }
                heapRoots = new HeapRoots(object, type, thread, stack);
            }
        }
        return heapRoots;
    }

    /**
     * Memory-mapped heap object graph, or {@code null} when this snapshot contains no heap dump.
     *
     * <p>The returned graph shares the lifecycle of this {@code SnapshotReader} and must not be
     * accessed after {@link #close()}.
     */
    public HeapGraph heapGraph() throws IOException {
        if (heapGraph == null) {
            SectionEntry objEntry = find(VlxFormat.SECTION_HEAP_OBJECTS);
            SectionEntry refEntry = find(VlxFormat.SECTION_HEAP_REFS);
            if (objEntry == null) {
                return null;
            }
            if (objEntry.isCompressed() || (refEntry != null && refEntry.isCompressed())) {
                throw new SnapshotFormatException(
                        "Heap data sections are compressed and cannot be memory-mapped; format requires uncompressed heap sections");
            }
            long[] objHead = readHeapSectionHeader(objEntry, 24);
            MappedRecordArray objects = new MappedRecordArray(channel,
                    objEntry.offset() + 16, objHead[0], (int) objHead[1]);

            MappedRecordArray refs;
            if (refEntry == null) {
                refs = new MappedRecordArray(channel, 0, 0, 8);
            } else {
                long[] refHead = readHeapSectionHeader(refEntry, 8);
                refs = new MappedRecordArray(channel, refEntry.offset() + 16,
                        refHead[0], (int) refHead[1]);
            }
            heapGraph = new HeapGraph(objects, refs, strings(), classes(), heapRoots(),
                    meta().heapMarked(), meta().heapRefFieldNames());
        }
        return heapGraph;
    }

    /**
     * Memory-mapped primitive summary data for heap objects; returns {@link HeapPrimitives#empty()}
     * (never {@code null}) when this section is absent.
     *
     * <p>Shares the lifecycle of this {@code SnapshotReader}.
     */
    public HeapPrimitives heapPrimitives() throws IOException {
        if (heapPrimitives == null) {
            SectionEntry entry = find(VlxFormat.SECTION_HEAP_PRIMITIVES);
            if (entry == null) {
                heapPrimitives = HeapPrimitives.empty();
                return heapPrimitives;
            }
            if (entry.isCompressed()) {
                throw new SnapshotFormatException(
                        "Heap primitives section is compressed and cannot be memory-mapped; format requires an uncompressed section");
            }
            long[] head = readHeapSectionHeader(entry, 16);
            MappedRecordArray records = new MappedRecordArray(channel,
                    entry.offset() + 16, head[0], (int) head[1]);
            heapPrimitives = new HeapPrimitives(records, heapStringSamples());
        }
        return heapPrimitives;
    }

    /** Content hash to sampled string value map; empty when {@code SECTION_HEAP_STRING_SAMPLES} is absent. */
    private java.util.Map<Long, String> heapStringSamples() {
        SectionEntry entry = find(VlxFormat.SECTION_HEAP_STRING_SAMPLES);
        if (entry == null) {
            return java.util.Map.of();
        }
        ByteReader r = reader(entry);
        int n = r.varintAsInt();
        java.util.Map<Long, String> samples = new java.util.HashMap<>(Math.max(16, n * 2));
        StringPool pool = strings();
        for (int i = 0; i < n; i++) {
            long hash = r.u64();
            int strIdx = r.varintAsInt();
            samples.put(hash, strIdx >= 0 && strIdx < pool.size() ? pool.get(strIdx) : "");
        }
        return samples;
    }

    /** Reads the 16-byte heap section header ({@code recordCount}, {@code recordSize}, reserved) and returns {@code {recordCount, recordSize}}. */
    private long[] readHeapSectionHeader(SectionEntry entry, int expectedRecordSize) throws IOException {
        byte[] head = readAt(entry.offset(), 16);
        ByteReader r = new ByteReader(head);
        long count = r.u64();
        int recordSize = r.u32();
        if (recordSize <= 0) {
            throw new SnapshotFormatException("Invalid heap section record size: " + recordSize);
        }
        if (recordSize != expectedRecordSize) {
            // Larger recordSize indicates a newer writer appended fields while preserving existing field offsets.
        }
        return new long[]{count, recordSize};
    }

    /** Returns raw (decompressed) bytes for {@code type}, or {@code null} if absent. */
    public byte[] rawSection(int type) {
        SectionEntry e = find(type);
        return e == null ? null : sectionBytes(e);
    }

    // ---------------- Low-level I/O ----------------

    private ByteReader reader(SectionEntry entry) {
        return new ByteReader(sectionBytes(entry));
    }

    private byte[] sectionBytes(SectionEntry entry) {
        if (entry.rawLength() > Integer.MAX_VALUE - 8) {
            throw new SnapshotFormatException("Section too large to load into memory: "
                    + entry.rawLength() + " bytes (type " + entry.type() + ")");
        }
        byte[] stored;
        try {
            stored = readAt(entry.offset(), (int) entry.storedLength());
        } catch (IOException e) {
            throw new SnapshotFormatException("Failed to read section " + entry.type(), e);
        }
        if (!entry.isCompressed()) {
            return stored;
        }
        byte[] out = new byte[(int) entry.rawLength()];
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(stored);
            int off = 0;
            while (off < out.length) {
                int n = inflater.inflate(out, off, out.length - off);
                if (n == 0) {
                    if (inflater.finished() || inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                }
                off += n;
            }
            if (off != out.length) {
                throw new SnapshotFormatException("Decompressed length mismatch in section "
                        + entry.type() + ": expected " + out.length + ", actual " + off);
            }
        } catch (DataFormatException e) {
            throw new SnapshotFormatException("Failed to decompress section " + entry.type(), e);
        } finally {
            inflater.end();
        }
        return out;
    }

    private byte[] readAt(long offset, int length) throws IOException {
        if (length < 0) {
            throw new SnapshotFormatException("Negative read length: " + length);
        }
        ByteBuffer bb = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        long pos = offset;
        while (bb.hasRemaining()) {
            int n = channel.read(bb, pos);
            if (n < 0) {
                throw new SnapshotFormatException("Unexpected end of file at offset " + pos);
            }
            pos += n;
        }
        return bb.array();
    }

    /** Sorted array of section types present in the directory table that are unrecognized by this reader. */
    public int[] unknownSectionTypes() {
        IntArray unknown = new IntArray();
        for (SectionEntry e : sections) {
            if (e.type() < VlxFormat.SECTION_META
                    || e.type() > VlxFormat.SECTION_TRACE_SPANS) {
                unknown.add(e.type());
            }
        }
        int[] result = unknown.toArray();
        Arrays.sort(result);
        return result;
    }

    @Override
    public void close() throws IOException {
        if (heapGraph != null) {
            heapGraph.close();
        }
        if (heapPrimitives != null) {
            heapPrimitives.close();
        }
        channel.close();
    }
}
