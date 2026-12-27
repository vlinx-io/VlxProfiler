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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;

/**
 * Writes {@code .vlxsnap} snapshot files following the binary layout in {@code docs/snapshot-format.md}.
 *
 * <p>Sections are flushed sequentially to disk as they close, the section directory table is
 * appended at the end, and {@code sectionTableOffset} in the 48-byte file header is backfilled
 * upon {@link #close()}. If a target process terminates mid-write, already-flushed sections remain
 * intact on disk.
 *
 * <p>Typical usage:
 * <pre>{@code
 * try (SnapshotWriter w = new SnapshotWriter(path)) {
 *     w.putMeta("jvm.version", "21");
 *     int m = w.internMethod("com/example/Foo", "bar", "()V", "Foo.java", 0);
 *     int stack = w.internStack(new int[]{m}, new int[]{10});
 *     try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
 *         cpu.add(1_000_000L, 0, stack, VlxFormat.THREAD_STATE_RUNNABLE, 10_000_000L);
 *     }
 * }
 * }</pre>
 *
 * <p>Dictionary sections (string pool, methods, classes, threads, virtual thread ledger, and
 * stack tree) are written automatically during {@link #close()} after all events have been
 * emitted. Section order on disk is arbitrary because readers locate sections via the directory table.
 *
 * <p>Not thread-safe: callers must serialize writes on a single thread.
 */
public final class SnapshotWriter implements Closeable {

    /** Output chunk size passed to {@link Deflater}; 64 KB balances throughput and buffer footprint. */
    private static final int DEFLATE_CHUNK = 64 * 1024;

    /** Flush threshold (1 MB) for uncompressed streaming heap sections. */
    private static final int STREAM_FLUSH_THRESHOLD = 1 << 20;

    private final FileChannel channel;
    private final List<SectionEntry> sections = new ArrayList<>();
    private long writePos = VlxFormat.HEADER_SIZE;
    private boolean closed;

    /** Tracks the currently open section writer to prevent interleaved writes across two sections. */
    private Object openSection;

    private int flags;
    private long createdAtMillis = System.currentTimeMillis();
    private long baseNanos;

    private final Map<String, String> meta = new LinkedHashMap<>();

    private final List<String> strings = new ArrayList<>();
    private final Map<String, Integer> stringIndex = new HashMap<>();

    private final IntArray methodFields = new IntArray(1024);   // 5 ints per method entry
    private final Map<MethodKey, Integer> methodIndex = new HashMap<>();

    private final IntArray classNameIdx = new IntArray(256);
    private final IntArray classLoaderIdx = new IntArray(256);
    private final LongArray classInstanceSize = new LongArray(256);
    private final IntArray classSuperId = new IntArray(256);
    private final IntArray classFlags = new IntArray(256);
    private final Map<ClassKey, Integer> classIndex = new HashMap<>();

    private final IntArray threadNameIdx = new IntArray(64);
    private final IntArray threadGroupIdx = new IntArray(64);
    private final LongArray threadOsId = new LongArray(64);
    private final LongArray threadStartNanos = new LongArray(64);
    private final IntArray threadFlags = new IntArray(64);
    // Sparse virtual thread mount ledger stored as four parallel arrays for threads recorded via addVirtualThreadLedger.
    private final IntArray ledgerThreadId = new IntArray(16);
    private final LongArray ledgerMountedNanos = new LongArray(16);
    private final LongArray ledgerUnmountedNanos = new LongArray(16);
    private final IntArray ledgerMountCount = new IntArray(16);

    private final IntArray stackParent = new IntArray(4096);
    private final IntArray stackMethod = new IntArray(4096);
    private final IntArray stackLine = new IntArray(4096);
    private final IntArray stackBci = new IntArray(4096);
    private final Map<StackKey, Integer> stackIndex = new HashMap<>();

    public SnapshotWriter(Path path) throws IOException {
        this.channel = FileChannel.open(path,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.READ, StandardOpenOption.TRUNCATE_EXISTING);
        // Reserve the 48-byte file header up front; backfilled on close().
        writeRaw(new byte[VlxFormat.HEADER_SIZE], 0, VlxFormat.HEADER_SIZE, 0);
        // String pool index 0 is always the empty string so optional string fields default to 0.
        strings.add("");
        stringIndex.put("", 0);
    }

    /** Writes a self-versioned optional CPU recording section without an outer varint element-count prefix. */
    public void writeCpuRecording(int section, byte[] payload) throws IOException {
        if (section < 27 || section > 29 || payload == null || payload.length > 32 * 1024 * 1024) {
            throw new IllegalArgumentException("CPU recording section or payload size out of bounds");
        }
        if (section == VlxFormat.SECTION_CALL_TRACER) {
            io.vlinx.profiler.protocol.CallTracerData.decode(payload);
        } else if (section == VlxFormat.SECTION_COMPLEXITY) {
            io.vlinx.profiler.protocol.complexity.ComplexityPayload.validate(payload);
        } else if (section == VlxFormat.SECTION_PROBE_DETAILS) {
            io.vlinx.profiler.protocol.ProbeDetailsData.validate(payload);
        }
        if (openSection != null || closed) {
            throw new IllegalStateException("writer unavailable");
        }
        if (sections.stream().anyMatch(e -> e.type() == section)) {
            throw new IllegalArgumentException("Duplicate CPU recording section: " + section);
        }
        long offset = writePos;
        writeRaw(payload, 0, payload.length, writePos);
        writePos += payload.length;
        sections.add(new SectionEntry(section, VlxFormat.COMPRESSION_NONE, offset, payload.length, payload.length, 1));
    }

    // ---------------- Header and metadata ----------------

    /** Sets the monotonic timestamp baseline (typically {@code System.nanoTime()} at recording start). */
    public void setBaseNanos(long baseNanos) {
        this.baseNanos = baseNanos;
    }

    public void setCreatedAtMillis(long createdAtMillis) {
        this.createdAtMillis = createdAtMillis;
    }

    /** Sets the header data-loss flag indicating buffers overflowed during recording. */
    public void markDataLoss() {
        flags |= VlxHeaderFlags.DATA_LOSS;
    }

    public void putMeta(String key, String value) {
        meta.put(key, value);
    }

    public void putMeta(Map<String, String> entries) {
        meta.putAll(entries);
    }

    // ---------------- Dictionaries: strings, methods, classes, threads ----------------

    /** Interns {@code value} into the string pool and returns its index; {@code null} and {@code ""} return 0. */
    public int internString(String value) {
        if (value == null || value.isEmpty()) {
            return 0;
        }
        Integer existing = stringIndex.get(value);
        if (existing != null) {
            return existing;
        }
        int idx = strings.size();
        strings.add(value);
        stringIndex.put(value, idx);
        return idx;
    }

    public int stringCount() {
        return strings.size();
    }

    /**
     * Interns a method entry and returns its method ID, deduplicating across all five attributes.
     *
     * @param className  JVM internal class name, such as {@code java/lang/String}
     * @param signature  JVM method descriptor, such as {@code (Ljava/lang/String;)V}
     * @param sourceFile source file name, or {@code null} if unknown
     * @param flags      bit 0 = native, bit 1 = synthetic, bit 2 = JIT-inlined
     */
    public int internMethod(String className, String methodName, String signature,
                            String sourceFile, int flags) {
        MethodKey key = new MethodKey(internString(className), internString(methodName),
                internString(signature), internString(sourceFile), flags);
        Integer existing = methodIndex.get(key);
        if (existing != null) {
            return existing;
        }
        int id = methodFields.size() / 5;
        methodFields.add(key.className());
        methodFields.add(key.methodName());
        methodFields.add(key.signature());
        methodFields.add(key.sourceFile());
        methodFields.add(key.flags());
        methodIndex.put(key, id);
        return id;
    }

    public int methodCount() {
        return methodFields.size() / 5;
    }

    /**
     * Interns a class entry and returns its class ID.
     *
     * @param instanceSize instance shallow size in bytes (0 for array classes)
     * @param superClassId superclass ID, or -1 if none
     * @param flags        bit 0 = array, bit 1 = interface, bit 2 = primitive array
     */
    public int internClass(String name, String classLoader, long instanceSize,
                           int superClassId, int flags) {
        ClassKey key = new ClassKey(internString(name), internString(classLoader), flags);
        Integer existing = classIndex.get(key);
        if (existing != null) {
            return existing;
        }
        int id = classNameIdx.size();
        classNameIdx.add(key.name());
        classLoaderIdx.add(key.classLoader());
        classInstanceSize.add(instanceSize);
        classSuperId.add(superClassId);
        classFlags.add(flags);
        classIndex.put(key, id);
        return id;
    }

    public int classCount() {
        return classNameIdx.size();
    }

    /**
     * Registers a thread and returns its compact snapshot-local thread ID (distinct from JVM thread IDs).
     *
     * @param osThreadId OS native thread ID, or -1 for virtual threads
     * @param flags      bit 0 = daemon, bit 1 = virtual thread, bit 2 = pre-existing before recording start
     */
    public int addThread(String name, String group, long osThreadId, long startTimeNanos, int flags) {
        int id = threadNameIdx.size();
        threadNameIdx.add(internString(name));
        threadGroupIdx.add(internString(group));
        threadOsId.add(osThreadId);
        threadStartNanos.add(startTimeNanos);
        threadFlags.add(flags);
        return id;
    }

    public int threadCount() {
        return threadNameIdx.size();
    }

    /**
     * Appends a virtual thread mount ledger record (mounted time, unmounted time, and mount count).
     *
     * <p>Unrecorded threads read back as -1 ("not recorded"). Each virtual thread should be added
     * at most once; later entries overwrite earlier ones on read.
     */
    public void addVirtualThreadLedger(int threadId, long mountedNanos, long unmountedNanos,
                                       int mountCount) {
        ledgerThreadId.add(threadId);
        ledgerMountedNanos.add(Math.max(0, mountedNanos));
        ledgerUnmountedNanos.add(Math.max(0, unmountedNanos));
        ledgerMountCount.add(Math.max(0, mountCount));
    }

    // ---------------- Stack tree ----------------

    /**
     * Appends a frame under {@code parentNodeId} (-1 for stack root) and returns its stack node ID,
     * sharing common call-path prefixes automatically.
     */
    public int pushFrame(int parentNodeId, int methodId, int lineNumber, int bci) {
        StackKey key = new StackKey(parentNodeId, methodId, lineNumber, bci);
        Integer existing = stackIndex.get(key);
        if (existing != null) {
            return existing;
        }
        int id = stackParent.size();
        stackParent.add(parentNodeId);
        stackMethod.add(methodId);
        stackLine.add(lineNumber);
        stackBci.add(bci);
        stackIndex.put(key, id);
        return id;
    }

    /**
     * Interns a complete stack trace and returns its leaf node ID ({@code stackId}).
     *
     * <p>Frames are ordered <b>top-to-bottom</b>, matching {@link StackTree#walkStack(int)}:
     * {@code methodIds[0]} is the leaf frame currently executing and the last element is the
     * entry point (such as {@code main}). Returns -1 for null or empty arrays.
     *
     * @param lineNumbers line number array matching {@code methodIds.length}, or {@code null} if unknown
     */
    public int internStack(int[] methodIds, int[] lineNumbers) {
        return internStack(methodIds, lineNumbers, null);
    }

    public int internStack(int[] methodIds, int[] lineNumbers, int[] bcis) {
        if (methodIds == null || methodIds.length == 0) {
            return -1;
        }
        if (lineNumbers != null && lineNumbers.length != methodIds.length) {
            throw new IllegalArgumentException("Line number array length does not match method ID array length");
        }
        int node = -1;
        // Insert bottom-up so parent nodes always receive lower IDs than their children, enabling single-pass reads.
        for (int i = methodIds.length - 1; i >= 0; i--) {
            int line = lineNumbers == null ? -1 : lineNumbers[i];
            int bci = bcis == null ? 0 : bcis[i];
            node = pushFrame(node, methodIds[i], line, bci);
        }
        return node;
    }

    public int stackNodeCount() {
        return stackParent.size();
    }

    // ---------------- Generic buffered section ----------------

    /**
     * Opens a buffered custom section whose body is encoded directly by the caller and compressed on close.
     *
     * <p>Large fixed-record heap sections ({@code HEAP_OBJECTS}, {@code HEAP_REFS},
     * {@code HEAP_PRIMITIVES}) must use the streaming writers instead.
     */
    public SectionBuffer beginSection(int type) {
        if (type == VlxFormat.SECTION_HEAP_OBJECTS || type == VlxFormat.SECTION_HEAP_REFS
                || type == VlxFormat.SECTION_HEAP_PRIMITIVES) {
            throw new IllegalArgumentException(
                    "Heap sections must be written with the streaming writer, not buffered in memory");
        }
        return new SectionBuffer(type);
    }

    /** In-memory section buffer; call {@link #endRecord()} after each record and {@link #close()} to flush. */
    public final class SectionBuffer implements Closeable {
        private final int type;
        private final ByteBuf buf = new ByteBuf(64 * 1024);
        private long elements;
        private boolean done;

        SectionBuffer(int type) {
            this.type = type;
            claim(this);
        }

        public void varint(long value) {
            buf.varint(value);
        }

        public void svarint(long value) {
            buf.svarint(value);
        }

        public void utf8(String value) {
            buf.utf8(value);
        }

        /** Writes a fixed 8-byte little-endian value (more compact than varint for uniformly distributed hashes). */
        public void u64(long value) {
            buf.u64(value);
        }

        /** Appends pre-assembled bytes for nested structures whose inner entry count must precede their payload. */
        void raw(ByteBuf other) {
            buf.bytes(other.array(), 0, other.length());
        }

        /** Marks completion of one top-level record, incrementing {@code elementCount} in the section header. */
        public void endRecord() {
            elements++;
        }

        @Override
        public void close() throws IOException {
            if (done) {
                return;
            }
            done = true;
            release(this);
            writeBuffered(type, elements, buf);
        }
    }

    // ---------------- Typed event section writers ----------------

    /** Opens the CPU samples section; callers pass relative timestamps and delta encoding is applied internally. */
    public CpuSampleWriter beginCpuSamples() {
        return new CpuSampleWriter();
    }

    public final class CpuSampleWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_CPU_SAMPLES);
        private long lastTime;

        /**
         * @param timeNanos   nanoseconds relative to {@code baseNanos} (monotonically non-decreasing)
         * @param weightNanos actual CPU nanoseconds represented by this sample
         */
        public void add(long timeNanos, int threadId, int stackId, int threadState, long weightNanos) {
            section.varint(delta(timeNanos));
            section.varint(threadId);
            section.varint(stackId);
            section.varint(threadState);
            section.varint(weightNanos);
            section.endRecord();
        }

        private long delta(long timeNanos) {
            long d = timeNanos - lastTime;
            if (d < 0) {
                d = 0;   // Clamp minor clock jitter to 0 rather than emitting an undecodable negative unsigned varint
            }
            lastTime += d;
            return d;
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    public AllocSampleWriter beginAllocSamples() {
        return new AllocSampleWriter();
    }

    public final class AllocSampleWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_ALLOC_SAMPLES);
        private long lastTime;

        /**
         * @param size  allocated object size in bytes
         * @param scale estimated number of allocations represented by this sample
         * @param flags bit 0 = outside TLAB
         */
        public void add(long timeNanos, int threadId, int stackId, int classId,
                        long size, long scale, int flags) {
            long d = timeNanos - lastTime;
            if (d < 0) {
                d = 0;
            }
            lastTime += d;
            section.varint(d);
            section.varint(threadId);
            section.varint(stackId);
            section.varint(classId);
            section.varint(size);
            section.varint(scale);
            section.varint(flags);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    /**
     * Opens the Telemetries section, buffering per-channel time series in memory so timestamps
     * and values can be delta-encoded per channel on close.
     */
    public TelemetryWriter beginTelemetry() {
        return new TelemetryWriter();
    }

    public final class TelemetryWriter implements Closeable {
        private final Map<Integer, LongArray> times = new LinkedHashMap<>();
        private final Map<Integer, LongArray> values = new LinkedHashMap<>();
        private boolean done;

        TelemetryWriter() {
            claim(this);
        }

        public void add(int channelId, long timeNanos, long value) {
            times.computeIfAbsent(channelId, k -> new LongArray()).add(timeNanos);
            values.computeIfAbsent(channelId, k -> new LongArray()).add(value);
        }

        @Override
        public void close() throws IOException {
            if (done) {
                return;
            }
            done = true;
            release(this);
            ByteBuf buf = new ByteBuf(4096);
            for (Map.Entry<Integer, LongArray> e : times.entrySet()) {
                int channel = e.getKey();
                long[] ts = e.getValue().rawArray();
                long[] vs = values.get(channel).rawArray();
                int n = e.getValue().size();
                buf.varint(channel);
                buf.varint(n);
                long lastTime = 0;
                long lastValue = 0;
                for (int i = 0; i < n; i++) {
                    long dt = ts[i] - lastTime;
                    if (dt < 0) {
                        dt = 0;
                    }
                    lastTime += dt;
                    buf.varint(dt);
                    buf.svarint(vs[i] - lastValue);
                    lastValue = vs[i];
                }
            }
            // Section elementCount equals the number of telemetry channels.
            writeBuffered(VlxFormat.SECTION_TELEMETRY, times.size(), buf);
        }
    }

    public ThreadStateWriter beginThreadStates() {
        return new ThreadStateWriter();
    }

    /** Thread state transition timeline (records state transitions rather than periodic polls). */
    public final class ThreadStateWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_THREAD_STATES);
        private long lastTime;

        public void add(long timeNanos, int threadId, int newState) {
            long d = Math.max(0, timeNanos - lastTime);
            lastTime += d;
            section.varint(d);
            section.varint(threadId);
            section.varint(newState);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    public ThreadDumpWriter beginThreadDumps() {
        return new ThreadDumpWriter();
    }

    /**
     * Thread Dumps section writer used by synthetic test fixtures and importers.
     *
     * <p>Call {@link #beginDump}, emit thread entries via {@link #addEntry}, and finish each dump
     * with {@link #endDump}.
     */
    public final class ThreadDumpWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_THREAD_DUMPS);
        private final ByteBuf pending = new ByteBuf(8 * 1024);
        private final ByteBuf entries = new ByteBuf(8 * 1024);
        private long entryCount;
        private boolean open;

        public void beginDump(long timeNanos, int labelStrIdx, int flags, long liveVirtualThreads) {
            if (open) {
                throw new IllegalStateException("Previous thread dump has not been ended");
            }
            open = true;
            entryCount = 0;
            entries.reset();
            pending.reset();
            pending.varint(Math.max(0, timeNanos));
            pending.varint(labelStrIdx);
            pending.varint(flags);
            pending.varint(Math.max(0, liveVirtualThreads));
        }

        /**
         * @param threadId          thread table index, or -1 if unregistered
         * @param stackId           stack tree node ID, or -1 if no Java frames
         * @param waitObjectId      contended monitor identifier, or 0 if not waiting on a lock
         * @param waitOwnerThreadId thread ID owning the contended monitor, or -1 if unknown
         * @param heldObjectIds     monitors held by this thread (paired with {@code heldClassIds}), or {@code null}
         */
        public void addEntry(int threadId, int stackId, int state, int flags,
                             long waitObjectId, int waitClassId, int waitOwnerThreadId,
                             long[] heldObjectIds, int[] heldClassIds) {
            if (!open) {
                throw new IllegalStateException("No active thread dump; call beginDump first");
            }
            entries.varint(threadId + 1L);
            entries.varint(stackId + 1L);
            entries.varint(Math.max(0, state));
            entries.varint(flags);
            entries.varint(Math.max(0, waitObjectId));
            entries.varint(waitClassId + 1L);
            entries.varint(waitOwnerThreadId + 1L);
            int held = heldObjectIds == null ? 0 : heldObjectIds.length;
            entries.varint(held);
            for (int i = 0; i < held; i++) {
                entries.varint(heldObjectIds[i]);
                entries.varint((heldClassIds == null ? -1 : heldClassIds[i]) + 1L);
            }
            entryCount++;
        }

        public void endDump() {
            if (!open) {
                return;
            }
            open = false;
            section.raw(pending);
            section.varint(entryCount);
            section.raw(entries);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            endDump();
            section.close();
        }
    }

    public MonitorEventWriter beginMonitorEvents() {
        return new MonitorEventWriter();
    }

    public ControlObjectWriter beginControlObjects() {
        return new ControlObjectWriter();
    }

    /** Probe Control Objects section writer for test fixtures and importers. */
    public final class ControlObjectWriter implements Closeable {
        private final SectionBuffer section =
                beginSection(VlxFormat.SECTION_PROBE_CONTROL_OBJECTS);
        private long lastOpen;

        /**
         * @param closeNanos  close timestamp, or 0 if still open at recording end (leaked)
         * @param openStackId stack trace ID where the resource was opened, or -1 if unavailable
         */
        public void add(long id, int probeId, int nameStrIdx, long openNanos, long closeNanos,
                        int openStackId, int threadId) {
            long d = Math.max(0, openNanos - lastOpen);
            lastOpen += d;
            section.varint(d);
            section.varint(id);
            section.varint(probeId);
            section.varint(nameStrIdx);
            section.varint(Math.max(0, closeNanos));
            section.varint(openStackId + 1L);
            section.varint(threadId + 1L);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    public ProbeEventWriter beginProbeEvents() {
        return new ProbeEventWriter();
    }

    /** Probe Events section writer (also writes the parallel {@code SECTION_PROBE_SPLITS} section on close). */
    public final class ProbeEventWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_PROBE_EVENTS);
        private long lastTime;
        /** Split context string-pool indices buffered until {@code SECTION_PROBE_EVENTS} closes. */
        private final IntArray splits = new IntArray();

        /**
         * @param timeNanos       start timestamp of the intercepted call
         * @param flags           low 8 bits = event subtype (see {@code docs/snapshot-format.md} section 3.16)
         * @param controlObjectId associated Control Object ID, or -1 if none
         */
        public void add(long timeNanos, int probeId, int threadId, int stackId, long durationNanos,
                        int payloadStrIdx, long controlObjectId, int flags) {
            add(timeNanos, probeId, threadId, stackId, durationNanos, payloadStrIdx,
                    controlObjectId, flags, 0);
        }

        /**
         * @param splitStrIdx string-pool index of the enclosing split context, or 0 if unsplit
         */
        public void add(long timeNanos, int probeId, int threadId, int stackId, long durationNanos,
                        int payloadStrIdx, long controlObjectId, int flags, int splitStrIdx) {
            splits.add(splitStrIdx);
            long d = Math.max(0, timeNanos - lastTime);
            lastTime += d;
            section.varint(d);
            section.varint(probeId);
            section.varint(threadId);
            section.varint(Math.max(0, stackId));
            section.varint(durationNanos);
            section.varint(payloadStrIdx);
            section.varint(controlObjectId + 1L);
            section.varint(flags);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
            // Emit the parallel split-context array in SECTION_PROBE_SPLITS with identical element count.
            try (SectionBuffer splitSection = beginSection(VlxFormat.SECTION_PROBE_SPLITS)) {
                for (int i = 0; i < splits.size(); i++) {
                    splitSection.varint(splits.get(i));
                    splitSection.endRecord();
                }
            }
        }
    }

    /** Monitor contention and wait events writer. */
    public final class MonitorEventWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_MONITOR_EVENTS);
        private long lastTime;

        /**
         * @param eventType     0 = blocked entering monitor, 1 = waiting on monitor
         * @param ownerThreadId thread ID holding the monitor, or -1 if unknown
         */
        public void add(long timeNanos, int eventType, int threadId, int ownerThreadId,
                        int monitorClassId, long monitorObjectId, long durationNanos, int stackId) {
            long d = Math.max(0, timeNanos - lastTime);
            lastTime += d;
            section.varint(d);
            section.varint(eventType);
            section.varint(threadId);
            section.varint(ownerThreadId + 1L);
            section.varint(monitorClassId);
            section.varint(monitorObjectId);
            section.varint(durationNanos);
            section.varint(stackId);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    public GcEventWriter beginGcEvents() {
        return new GcEventWriter();
    }

    /** Garbage collection events writer. */
    public final class GcEventWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_GC_EVENTS);
        private long lastTime;

        public void add(long timeNanos, long durationNanos, String collectorName, String cause,
                        long heapUsedBefore, long heapUsedAfter, int flags) {
            long d = Math.max(0, timeNanos - lastTime);
            lastTime += d;
            section.varint(d);
            section.varint(durationNanos);
            section.varint(internString(collectorName));
            section.varint(internString(cause));
            section.varint(heapUsedBefore);
            section.varint(heapUsedAfter);
            section.varint(flags);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    public BookmarkWriter beginBookmarks() {
        return new BookmarkWriter();
    }

    /**
     * Timeline bookmarks writer.
     *
     * <p>Bookmark timestamps are written as absolute relative values (not delta-encoded) to match
     * {@link SnapshotReader#bookmarks()} and the native C++ writer.
     */
    public final class BookmarkWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_BOOKMARKS);

        /**
         * @param timeNanos nanoseconds relative to {@code baseNanos}
         * @param color     RGB color ({@code 0xRRGGBB})
         * @param flags     bit 0 = render dashed
         */
        public void add(long timeNanos, String name, int color, int flags) {
            section.varint(Math.max(0, timeNanos));
            section.varint(internString(name));
            section.varint(color & 0xFFFFFF);
            section.varint(flags);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    public ExceptionSiteWriter beginExceptionSites() {
        return new ExceptionSiteWriter();
    }

    /**
     * Pre-aggregated exception throw sites writer; callers should emit records sorted by descending count.
     */
    public final class ExceptionSiteWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_EXCEPTIONS);

        /**
         * @param stackId stack trace ID captured on first throw, or -1 if unavailable
         */
        public void add(int classId, int methodId, int location, int stackId, long count,
                        long firstNanos, long lastNanos, long uncaughtCount) {
            section.varint(classId);
            section.varint(methodId);
            section.varint(location);
            // Stored with +1 offset so 0 represents "no stack trace"
            section.varint(stackId + 1);
            section.varint(count);
            section.varint(Math.max(0, firstNanos));
            section.varint(Math.max(0, lastNanos));
            section.varint(uncaughtCount);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    public InstrumentCallWriter beginInstrumentCalls() {
        return new InstrumentCallWriter();
    }

    public final class InstrumentCallWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_INSTRUMENT_CALLS);

        public void add(int stackId, int threadId, long count, long totalNanos) {
            section.varint(stackId);
            section.varint(threadId + 1L);
            section.varint(count);
            section.varint(totalNanos);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    public TraceSpanWriter beginTraceSpans() {
        return new TraceSpanWriter();
    }

    /** Callers emit spans ordered by start timestamp; 64-bit trace/span IDs are written as raw unsigned bit patterns. */
    public final class TraceSpanWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_TRACE_SPANS);
        private long lastTime;

        public void add(long time, long traceHi, long traceLo, long spanId, long parentId,
                        long duration, long wait, int threadId, int nameIdx, int kind, int flags) {
            long delta = Math.max(0, time - lastTime);
            lastTime += delta;
            section.varint(delta);
            section.varint(traceHi);
            section.varint(traceLo);
            section.varint(spanId);
            section.varint(parentId);
            section.varint(duration);
            section.varint(wait);
            section.varint(threadId + 1L);
            section.varint(nameIdx);
            section.varint(kind);
            section.varint(flags);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    // ---------------- Heap snapshot sections ----------------

    public HeapRootWriter beginHeapRoots() {
        return new HeapRootWriter();
    }

    /** GC roots section writer. */
    public final class HeapRootWriter implements Closeable {
        private final SectionBuffer section = beginSection(VlxFormat.SECTION_HEAP_ROOTS);

        /**
         * @param threadId associated thread ID, or -1 if none
         * @param stackId  associated stack trace ID, or -1 if none
         */
        public void add(int objectId, int rootType, int threadId, int stackId) {
            section.varint(objectId);
            section.varint(rootType);
            section.varint(threadId + 1L);
            section.varint(stackId + 1L);
            section.endRecord();
        }

        @Override
        public void close() throws IOException {
            section.close();
        }
    }

    /**
     * Opens the uncompressed fixed-width heap objects section for streaming writes so readers can
     * memory-map multi-tens-of-GB heaps directly.
     *
     * @param objectCount exact total object count written into the 16-byte section header
     */
    public HeapObjectWriter beginHeapObjects(long objectCount) throws IOException {
        return new HeapObjectWriter(objectCount);
    }

    public final class HeapObjectWriter implements Closeable {
        private final StreamingSection out;
        private final long declared;
        private long written;

        HeapObjectWriter(long objectCount) throws IOException {
            this.declared = objectCount;
            ByteBuf head = new ByteBuf(16);
            head.u64(objectCount);
            head.u32(24);   // Fixed 24-byte object record size
            head.u32(0);    // Reserved
            this.out = new StreamingSection(VlxFormat.SECTION_HEAP_OBJECTS, objectCount, head);
            flags |= VlxHeaderFlags.HAS_HEAP;
        }

        /**
         * @param refStart starting edge index of this object's outgoing references in {@code HEAP_REFS}
         * @param refCount number of outgoing reference edges
         * @param flags    bit 0 = GC root, bit 1 = old object (pre-mark), bit 2 = Class object
         */
        public void add(int classId, long shallowSize, long refStart, int refCount, int flags)
                throws IOException {
            ByteBuf buf = out.buf;
            buf.u32(classId);
            buf.u32((int) shallowSize);
            buf.u64(refStart);
            buf.u32(refCount);
            buf.u32(flags);
            written++;
            out.maybeFlush();
        }

        @Override
        public void close() throws IOException {
            // Release the streaming section before checking counts so SnapshotWriter itself can still close cleanly.
            out.close();
            if (written != declared) {
                throw new IOException(
                        "Heap objects section declared " + declared + " objects, but wrote " + written);
            }
        }
    }

    /**
     * Opens the outgoing heap references section with a known total edge count. Edges must be
     * grouped contiguously by source object matching {@code refStart}/{@code refCount}.
     */
    public HeapRefWriter beginHeapRefs(long refCount) throws IOException {
        return new HeapRefWriter(refCount);
    }

    /**
     * Opens the outgoing heap references section when the total edge count is not known up front,
     * backfilling the 16-byte section header on {@link HeapRefWriter#close()}.
     *
     * <p>Used by external dump importers (such as HPROF) to avoid an extra full-file pass just to
     * pre-count non-null outgoing edges.
     */
    public HeapRefWriter beginHeapRefs() throws IOException {
        return new HeapRefWriter(-1);
    }

    public final class HeapRefWriter implements Closeable {
        private final StreamingSection out;
        private final long declared;
        private long written;

        HeapRefWriter(long refCount) throws IOException {
            this.declared = refCount;
            ByteBuf head = new ByteBuf(16);
            head.u64(Math.max(refCount, 0));
            head.u32(8);
            head.u32(0);
            this.out = new StreamingSection(VlxFormat.SECTION_HEAP_REFS, Math.max(refCount, 0), head);
        }

        /**
         * @param refKind    see {@code VlxFormat.REF_*}
         * @param nameStrIdx field name index in string pool (0 for array elements; max 24 bits)
         */
        public void add(int targetObjectId, int refKind, int nameStrIdx) throws IOException {
            add(targetObjectId, refKind, VlxFormat.REF_STRENGTH_STRONG, nameStrIdx);
        }

        /**
         * @param refKind     reference kind, see {@code VlxFormat.REF_*}
         * @param refStrength reference strength, see {@code VlxFormat.REF_STRENGTH_*}
         * @param nameStrIdx  field name index in string pool (0 for array elements; max 24 bits)
         */
        public void add(int targetObjectId, int refKind, int refStrength, int nameStrIdx)
                throws IOException {
            if (nameStrIdx < 0 || nameStrIdx > 0xFFFFFF) {
                throw new IllegalArgumentException("Field name index exceeds 24-bit limit: " + nameStrIdx);
            }
            if (refKind < 0 || refKind > VlxFormat.REF_KIND_MASK) {
                throw new IllegalArgumentException("Reference kind exceeds 5-bit limit: " + refKind);
            }
            if (refStrength < 0 || refStrength > 7) {
                throw new IllegalArgumentException("Reference strength exceeds 3-bit limit: " + refStrength);
            }
            ByteBuf buf = out.buf;
            buf.u32(targetObjectId);
            // Second u32 packs bits [0..4] = kind, bits [5..7] = strength, bits [8..31] = field name index.
            buf.u32(refKind | (refStrength << VlxFormat.REF_STRENGTH_SHIFT) | (nameStrIdx << 8));
            written++;
            out.maybeFlush();
        }

        /** Number of reference edges written so far (used to populate {@code refStart} during single-pass imports). */
        public long count() {
            return written;
        }

        @Override
        public void close() throws IOException {
            if (declared < 0) {
                ByteBuf head = new ByteBuf(16);
                head.u64(written);
                head.u32(8);
                head.u32(0);
                out.rewriteHead(head, written);
            }
            out.close();
            if (declared >= 0 && written != declared) {
                throw new IOException(
                        "Heap references section declared " + declared + " edges, but wrote " + written);
            }
        }
    }

    /**
     * Opens the sparse heap primitives section (array length, {@code String} hash/length, collection size).
     *
     * <p>Records must be added in strictly ascending unsigned {@code objectId} order so readers
     * can binary-search by object ID.
     *
     * @param recordCount exact number of records written into the section header
     */
    public HeapPrimitiveWriter beginHeapPrimitives(long recordCount) throws IOException {
        return new HeapPrimitiveWriter(recordCount);
    }

    public final class HeapPrimitiveWriter implements Closeable {
        private final StreamingSection out;
        private final long declared;
        private long written;
        private long previousObjectId = -1;

        HeapPrimitiveWriter(long recordCount) throws IOException {
            this.declared = recordCount;
            ByteBuf head = new ByteBuf(16);
            head.u64(recordCount);
            head.u32(16);   // Fixed 16-byte record size
            head.u32(0);    // Reserved
            this.out = new StreamingSection(VlxFormat.SECTION_HEAP_PRIMITIVES, recordCount, head);
        }

        /**
         * @param value array length, {@code String} character count, or collection size
         * @param hash  {@code String} content hash, or 0 for non-String objects
         */
        public void add(int objectId, int value, long hash) throws IOException {
            if (Integer.compareUnsigned(objectId, (int) previousObjectId) <= 0 && previousObjectId >= 0) {
                throw new IllegalArgumentException(
                        "Heap primitives must be written in ascending objectId order; previous="
                                + previousObjectId + ", current=" + objectId);
            }
            previousObjectId = objectId & 0xFFFFFFFFL;
            ByteBuf buf = out.buf;
            buf.u32(objectId);
            buf.u32(value);
            buf.u64(hash);
            written++;
            out.maybeFlush();
        }

        @Override
        public void close() throws IOException {
            out.close();
            if (written != declared) {
                throw new IOException(
                        "Heap primitives section declared " + declared + " records, but wrote " + written);
            }
        }
    }

    /**
     * Writes sampled string values keyed by content hash for duplicate-string heap inspections.
     *
     * @param samples map from 64-bit content hash to sampled string text
     */
    public void putHeapStringSamples(java.util.Map<Long, String> samples) throws IOException {
        if (samples.isEmpty()) {
            return;
        }
        // SectionBuffer automatically prepends the varint record count on close().
        try (SectionBuffer section = beginSection(VlxFormat.SECTION_HEAP_STRING_SAMPLES)) {
            for (java.util.Map.Entry<Long, String> e : samples.entrySet()) {
                section.u64(e.getKey());
                section.varint(internString(e.getValue()));
                section.endRecord();
            }
        }
    }

    /** Streaming uncompressed section writer used for memory-mappable heap sections. */
    private final class StreamingSection implements Closeable {
        private final int type;
        private long elementCount;
        private final long startOffset;
        final ByteBuf buf = new ByteBuf(STREAM_FLUSH_THRESHOLD + 64);
        private long total;
        private boolean done;

        StreamingSection(int type, long elementCount, ByteBuf head) throws IOException {
            this.type = type;
            this.elementCount = elementCount;
            claim(this);
            this.startOffset = writePos;
            writeRaw(head.array(), 0, head.length(), writePos);
            writePos += head.length();
            total += head.length();
        }

        void maybeFlush() throws IOException {
            if (buf.length() >= STREAM_FLUSH_THRESHOLD) {
                flush();
            }
        }

        /** Rewrites the fixed-size section header when elementCount was unknown at section start. */
        void rewriteHead(ByteBuf head, long realElementCount) throws IOException {
            writeRaw(head.array(), 0, head.length(), startOffset);
            this.elementCount = realElementCount;
        }

        private void flush() throws IOException {
            if (buf.length() == 0) {
                return;
            }
            writeRaw(buf.array(), 0, buf.length(), writePos);
            writePos += buf.length();
            total += buf.length();
            buf.reset();
        }

        @Override
        public void close() throws IOException {
            if (done) {
                return;
            }
            done = true;
            flush();
            release(this);
            sections.add(new SectionEntry(type, VlxFormat.COMPRESSION_NONE,
                    startOffset, total, total, elementCount));
        }
    }

    // ---------------- Close: flush dictionary sections, directory table, and file header ----------------

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        if (openSection != null) {
            throw new IOException("Cannot close SnapshotWriter while section is still open: "
                    + openSection.getClass().getSimpleName());
        }
        try {
            writeMetaSection();
            writeStringsSection();
            writeMethodsSection();
            writeClassesSection();
            writeThreadsSection();
            writeVirtualThreadLedgerSection();
            writeStacksSection();
            long tableOffset = writePos;
            writeSectionTable();
            writeHeader(tableOffset);
            channel.force(true);
        } finally {
            channel.close();
        }
    }

    private void writeMetaSection() throws IOException {
        if (meta.isEmpty()) {
            return;
        }
        ByteBuf buf = new ByteBuf(1024);
        for (Map.Entry<String, String> e : meta.entrySet()) {
            buf.utf8(e.getKey());
            buf.utf8(e.getValue() == null ? "" : e.getValue());
        }
        writeBuffered(VlxFormat.SECTION_META, meta.size(), buf);
    }

    private void writeStringsSection() throws IOException {
        ByteBuf buf = new ByteBuf(Math.max(1024, strings.size() * 24));
        for (String s : strings) {
            buf.utf8(s);
        }
        writeBuffered(VlxFormat.SECTION_STRINGS, strings.size(), buf);
    }

    private void writeMethodsSection() throws IOException {
        int count = methodCount();
        if (count == 0) {
            return;
        }
        ByteBuf buf = new ByteBuf(count * 8);
        int[] f = methodFields.rawArray();
        for (int i = 0; i < count; i++) {
            int base = i * 5;
            buf.varint(f[base]);
            buf.varint(f[base + 1]);
            buf.varint(f[base + 2]);
            buf.varint(f[base + 3]);
            buf.varint(f[base + 4]);
        }
        writeBuffered(VlxFormat.SECTION_METHODS, count, buf);
    }

    private void writeClassesSection() throws IOException {
        int count = classCount();
        if (count == 0) {
            return;
        }
        ByteBuf buf = new ByteBuf(count * 8);
        for (int i = 0; i < count; i++) {
            buf.varint(classNameIdx.get(i));
            buf.varint(classLoaderIdx.get(i));
            buf.varint(classInstanceSize.get(i));
            buf.varint(classSuperId.get(i) + 1L);   // 0 denotes no superclass
            buf.varint(classFlags.get(i));
        }
        writeBuffered(VlxFormat.SECTION_CLASSES, count, buf);
    }

    private void writeThreadsSection() throws IOException {
        int count = threadCount();
        if (count == 0) {
            return;
        }
        ByteBuf buf = new ByteBuf(count * 12);
        for (int i = 0; i < count; i++) {
            buf.varint(threadNameIdx.get(i));
            buf.varint(threadGroupIdx.get(i));
            buf.svarint(threadOsId.get(i));
            buf.varint(threadStartNanos.get(i));
            buf.varint(threadFlags.get(i));
        }
        writeBuffered(VlxFormat.SECTION_THREADS, count, buf);
    }

    private void writeVirtualThreadLedgerSection() throws IOException {
        int count = ledgerThreadId.size();
        if (count == 0) {
            return;
        }
        ByteBuf buf = new ByteBuf(count * 10);
        for (int i = 0; i < count; i++) {
            buf.varint(ledgerThreadId.get(i));
            buf.varint(ledgerMountedNanos.get(i));
            buf.varint(ledgerUnmountedNanos.get(i));
            buf.varint(ledgerMountCount.get(i));
        }
        writeBuffered(VlxFormat.SECTION_VTHREAD_LEDGER, count, buf);
    }

    private void writeStacksSection() throws IOException {
        int count = stackParent.size();
        if (count == 0) {
            return;
        }
        ByteBuf buf = new ByteBuf(count * 6);
        for (int i = 0; i < count; i++) {
            buf.varint(stackParent.get(i) + 1L);   // 0 denotes root node (-1)
            buf.varint(stackMethod.get(i));
            buf.svarint(stackLine.get(i));
            buf.varint(stackBci.get(i));
        }
        writeBuffered(VlxFormat.SECTION_STACKS, count, buf);
    }

    private void writeSectionTable() throws IOException {
        ByteBuf buf = new ByteBuf(sections.size() * VlxFormat.SECTION_ENTRY_SIZE + 16);
        for (SectionEntry e : sections) {
            buf.u32(e.type());
            buf.u32(e.compression());
            buf.u64(e.offset());
            buf.u64(e.storedLength());
            buf.u64(e.rawLength());
            buf.u64(e.elementCount());
        }
        writeRaw(buf.array(), 0, buf.length(), writePos);
        writePos += buf.length();
    }

    private void writeHeader(long tableOffset) throws IOException {
        ByteBuf head = new ByteBuf(VlxFormat.HEADER_SIZE);
        head.bytes(VlxFormat.MAGIC, 0, VlxFormat.MAGIC.length);
        head.u8(VlxFormat.FORMAT_VERSION_MAJOR & 0xFF);
        head.u8((VlxFormat.FORMAT_VERSION_MAJOR >>> 8) & 0xFF);
        head.u8(VlxFormat.FORMAT_VERSION_MINOR & 0xFF);
        head.u8((VlxFormat.FORMAT_VERSION_MINOR >>> 8) & 0xFF);
        head.u32(flags);
        head.u64(createdAtMillis);
        head.u64(baseNanos);
        head.u64(tableOffset);
        head.u32(sections.size());
        head.u32(0);
        writeRaw(head.array(), 0, VlxFormat.HEADER_SIZE, 0);
    }

    // ---------------- Low-level file I/O ----------------

    /** Flushes a buffered section (compressing if required by {@link VlxFormat#shouldCompress(int)}) and records its directory entry. */
    private void writeBuffered(int type, long elementCount, ByteBuf body) throws IOException {
        ByteBuf head = new ByteBuf(16);
        head.varint(elementCount);
        long offset = writePos;
        long rawLength = (long) head.length() + body.length();
        long stored;
        int compression;
        if (VlxFormat.shouldCompress(type)) {
            compression = VlxFormat.COMPRESSION_DEFLATE;
            stored = deflateToFile(head, body);
        } else {
            compression = VlxFormat.COMPRESSION_NONE;
            writeRaw(head.array(), 0, head.length(), writePos);
            writePos += head.length();
            writeRaw(body.array(), 0, body.length(), writePos);
            writePos += body.length();
            stored = rawLength;
        }
        sections.add(new SectionEntry(type, compression, offset, stored, rawLength, elementCount));
    }

    private long deflateToFile(ByteBuf head, ByteBuf body) throws IOException {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        byte[] out = new byte[DEFLATE_CHUNK];
        long written = 0;
        try {
            written += feed(deflater, head, out);
            written += feed(deflater, body, out);
            deflater.finish();
            while (!deflater.finished()) {
                int n = deflater.deflate(out);
                if (n > 0) {
                    writeRaw(out, 0, n, writePos);
                    writePos += n;
                    written += n;
                }
            }
        } finally {
            deflater.end();
        }
        return written;
    }

    private long feed(Deflater deflater, ByteBuf part, byte[] out) throws IOException {
        if (part.length() == 0) {
            return 0;
        }
        long written = 0;
        deflater.setInput(part.array(), 0, part.length());
        while (!deflater.needsInput()) {
            int n = deflater.deflate(out);
            if (n == 0) {
                break;
            }
            writeRaw(out, 0, n, writePos);
            writePos += n;
            written += n;
        }
        return written;
    }

    private void writeRaw(byte[] data, int offset, int length, long filePos) throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(data, offset, length).order(ByteOrder.LITTLE_ENDIAN);
        long pos = filePos;
        while (bb.hasRemaining()) {
            int n = channel.write(bb, pos);
            if (n <= 0) {
                throw new IOException("FileChannel write made no progress at offset " + pos);
            }
            pos += n;
        }
    }

    private void claim(Object section) {
        if (openSection != null) {
            throw new IllegalStateException("Previous section is still open: "
                    + openSection.getClass().getSimpleName());
        }
        openSection = section;
    }

    private void release(Object section) {
        if (openSection == section) {
            openSection = null;
        }
    }

    // ---------------- Deduplication keys ----------------

    private record MethodKey(int className, int methodName, int signature, int sourceFile, int flags) {
    }

    private record ClassKey(int name, int classLoader, int flags) {
    }

    private record StackKey(int parent, int methodId, int lineNumber, int bci) {
    }
}
