package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.FrameCodec;
import io.vlinx.profiler.protocol.LiveFrames;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.protocol.WireProtocol;
import io.vlinx.profiler.server.Log;
import io.vlinx.profiler.snapshot.SnapshotWriter;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Accumulates frames streamed from the agent and materializes them into a snapshot on demand.
 *
 * <h2>Why materialize a snapshot instead of maintaining a separate live query path</h2>
 *
 * <p>The offline analysis engine already implements all views, diagnostic inspections, and
 * snapshot comparisons on top of {@code SnapshotReader}. Building a separate query layer for live
 * buffers would duplicate every analysis pass and inevitably drift over time, leaving live numbers
 * inconsistent with saved snapshots.
 *
 * <p>Materializing accumulated buffers into a real snapshot file and opening it with the existing
 * reader lets every view work unchanged. Writing tens of megabytes periodically takes a few
 * hundred milliseconds on the analysis server without touching the profiled JVM.
 *
 * <h2>Bounded buffers and drop accounting</h2>
 *
 * <p>A live session runs indefinitely, so each event stream is kept in a fixed-capacity ring
 * buffer that evicts the oldest entries when full. Dropped events are tracked in two separate
 * counters: {@code agentDropped} counts events dropped by the agent when its own send buffer fills
 * up, and {@code serverDropped} counts events evicted by server-side ring buffers. Both counters
 * are surfaced in the UI because truncated data otherwise looks indistinguishable from a complete
 * recording.
 */
public final class LiveAccumulator {

    /** Ring buffer capacities per event stream. At 10 ms CPU sampling, 200k samples cover ~30 minutes. */
    private static final int CAP_CPU = 200_000;
    private static final int CAP_ALLOC = 200_000;
    private static final int CAP_TELEMETRY = 120_000;
    private static final int CAP_GC = 20_000;
    private static final int CAP_MONITOR = 100_000;
    private static final int CAP_PROBE = 100_000;
    private static final int CAP_THREAD_STATE = 100_000;
    private static final int CAP_BOOKMARK = 2_000;
    private static final int CAP_LOG = 2_000;
    /** Each thread dump holds hundreds of threads; keeping 200 dumps is plenty for interactive inspection. */
    private static final int CAP_THREAD_DUMP = 200;

    private static final class Extra {
        final long[] values;
        final String text;
        Extra(long[] values, String text) { this.values = values; this.text = text; }
    }
    private final Map<String, Extra> exceptions = new LinkedHashMap<>();
    private final Map<String, Extra> controls = new LinkedHashMap<>();
    private final Map<String, Extra> instrument = new LinkedHashMap<>();
    private final RingBuffer<Extra> traces = new RingBuffer<>(CAP_PROBE);
    private final Map<Integer, Long> invalidCpuFrames = new LinkedHashMap<>();
    private final Map<Integer, byte[]> cpuRecordings = new LinkedHashMap<>();
    private long extraDropped;

    public synchronized byte[] cpuRecording(int section) {
        byte[] bytes = cpuRecordings.get(section);
        return bytes == null ? null : bytes.clone();
    }

    public synchronized long cpuRecordingInvalidFrames(int section) {return invalidCpuFrames.getOrDefault(section,0L);}

    private void acceptCpuRecording(int type, byte[] payload) {
        int section=27 + type - WireProtocol.FRAME_CALL_TRACER;
        try {
            if (payload.length > 32 * 1024 * 1024) throw new IllegalArgumentException("CPU recording payload out of bounds");
            if (type == WireProtocol.FRAME_CALL_TRACER) {
                io.vlinx.profiler.protocol.CallTracerData next = io.vlinx.profiler.protocol.CallTracerData.decode(payload);
                byte[] previous = cpuRecordings.get(section);
                if (previous != null) {
                    io.vlinx.profiler.protocol.CallTracerData old = io.vlinx.profiler.protocol.CallTracerData.decode(previous);
                    if (next.generation < old.generation || (next.generation == old.generation && next.lastSequence < old.lastSequence)) return;
                }
            } else if(type==WireProtocol.FRAME_COMPLEXITY) {
                io.vlinx.profiler.protocol.complexity.ComplexityPayload.validate(payload);
                var next=io.vlinx.profiler.protocol.complexity.ComplexityPayload.decode(payload);
                byte[] previous=cpuRecordings.get(section);
                if(previous!=null) {
                    var old=io.vlinx.profiler.protocol.complexity.ComplexityPayload.decode(previous);
                    if(next.generation<old.generation || next.generation==old.generation && next.sequence<old.sequence)return;
                }
            } else if(type==WireProtocol.FRAME_PROBE_DETAILS) {
                io.vlinx.profiler.protocol.ProbeDetailsData.validate(payload);
                var next=io.vlinx.profiler.protocol.ProbeDetailsData.decode(payload);byte[] previous=cpuRecordings.get(section);
                if(previous!=null) {
                    var old=io.vlinx.profiler.protocol.ProbeDetailsData.decode(previous);
                    if(next.classGeneration<old.classGeneration || next.grpcGeneration<old.grpcGeneration
                        || next.classGeneration==old.classGeneration && next.classLastSequence<old.classLastSequence
                        || next.grpcGeneration==old.grpcGeneration && next.grpcLastSequence<old.grpcLastSequence)return;
                }
            }
        } catch(IllegalArgumentException failure) {
            invalidCpuFrames.merge(section,1L,Long::sum);dirty=true;throw failure;
        }
        cpuRecordings.put(section, payload.clone());dirty = true;
    }

    private void upsert(Map<String, Extra> target, String key, Extra value) {
        if (!target.containsKey(key) && target.size() >= CAP_CPU) {
            extraDropped++;
            return;
        }
        target.put(key, value);
    }

    private void acceptExtras(int type, byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        int count = c.varintAsInt();
        if (count < 0 || count > 1024) throw new IllegalArgumentException("Extra data frame entry count out of bounds");
        for (int i = 0; i < count; i++) {
            if (type == WireProtocol.FRAME_META) {
                String key = c.text();
                String value = c.text();
                if (key.startsWith("instrument.") || key.startsWith("trace.")
                        || key.startsWith("exceptions.") || key.startsWith("probe.")
                        || key.startsWith("sampling.")) meta.put(key, value);
                continue;
            }
            int width = type == WireProtocol.FRAME_EXCEPTION_SITES ? 8
                    : type == WireProtocol.FRAME_CONTROL_OBJECTS ? 6
                    : type == WireProtocol.FRAME_INSTRUMENT_CALLS ? 4
                    : type == WireProtocol.FRAME_TRACE_SPANS ? 10 : 3;
            long[] v = new long[width];
            for (int j = 0; j < width; j++) v[j] = c.varint();
            String text = type == WireProtocol.FRAME_CONTROL_OBJECTS
                    || type == WireProtocol.FRAME_TRACE_SPANS
                    || type == WireProtocol.FRAME_BOOKMARKS ? c.text() : "";
            Extra e = new Extra(v, text);
            switch (type) {
                case WireProtocol.FRAME_EXCEPTION_SITES:
                    upsert(exceptions, v[0] + ":" + v[1] + ":" + v[2], e);
                    bumpTime(v[6]); break;
                case WireProtocol.FRAME_CONTROL_OBJECTS:
                    upsert(controls, Long.toString(v[0]), e);
                    bumpTime(Math.max(v[2], v[3])); break;
                case WireProtocol.FRAME_INSTRUMENT_CALLS:
                    upsert(instrument, v[0] + ":" + v[1], e); break;
                case WireProtocol.FRAME_TRACE_SPANS:
                    traces.add(e); bumpTime(v[0] + v[5]); break;
                case WireProtocol.FRAME_BOOKMARKS:
                    addBookmark(v[0], text, (int) v[1], (int) v[2]); break;
                default: break;
            }
        }
        dirty = true;
    }

    private void writeExtras(SnapshotWriter w, int[] remap) throws IOException {
        if (!exceptions.isEmpty()) {
            java.util.ArrayList<Extra> sorted = new java.util.ArrayList<>(exceptions.values());
            sorted.sort((a, b) -> Long.compare(b.values[4], a.values[4]));
            try (SnapshotWriter.ExceptionSiteWriter out = w.beginExceptionSites()) {
                for (Extra e : sorted) {
                    long[] v = e.values;
                    out.add((int) v[0], (int) v[1], (int) v[2] - 1,
                            mapStack(remap, (int) v[3] - 1), v[4], v[5], v[6], v[7]);
                }
            }
        }
        if (!controls.isEmpty()) {
            java.util.ArrayList<Extra> sorted = new java.util.ArrayList<>(controls.values());
            sorted.sort(java.util.Comparator.comparingLong(e -> e.values[2]));
            try (SnapshotWriter.ControlObjectWriter out = w.beginControlObjects()) {
                for (Extra e : sorted) {
                    long[] v = e.values;
                    out.add(v[0], (int) v[1], w.internString(e.text), v[2], v[3],
                            mapStack(remap, (int) v[4] - 1), (int) v[5] - 1);
                }
            }
        }
        if (!instrument.isEmpty()) {
            try (SnapshotWriter.InstrumentCallWriter out = w.beginInstrumentCalls()) {
                for (Extra e : instrument.values()) {
                    long[] v = e.values;
                    int stack = mapStack(remap, (int) v[0] - 1);
                    if (stack >= 0) out.add(stack, (int) v[1] - 1, v[2], v[3]);
                }
            }
        }
        Extra[] spans = traces.toArray(new Extra[0]);
        if (spans.length > 0) {
            java.util.Arrays.sort(spans, java.util.Comparator.comparingLong(e -> e.values[0]));
            w.putMeta("trace.spans", Integer.toString(spans.length));
            try (SnapshotWriter.TraceSpanWriter out = w.beginTraceSpans()) {
                for (Extra e : spans) {
                    long[] v = e.values;
                    out.add(v[0], v[1], v[2], v[3], v[4], v[5], v[6], (int) v[7] - 1,
                            w.internString(e.text), (int) v[8], (int) v[9]);
                }
            }
        }
    }

    private final LiveDictionary dictionary = new LiveDictionary();
    /**
     * Staged heap dump. Unlike event streams, a heap dump can span tens of millions of objects
     * and hundreds of megabytes of object/reference tables, so it is transferred in chunks,
     * staged on disk, and exposed only after a complete commit; see {@link LiveHeapStaging}.
     */
    private volatile LiveHeapStaging heap;
    private final RingBuffer<LiveEvents.CpuSample> cpuSamples = new RingBuffer<>(CAP_CPU);
    private final RingBuffer<LiveEvents.AllocSample> allocSamples = new RingBuffer<>(CAP_ALLOC);
    private final RingBuffer<LiveEvents.Telemetry> telemetry = new RingBuffer<>(CAP_TELEMETRY);
    private final RingBuffer<LiveEvents.GcEvent> gcEvents = new RingBuffer<>(CAP_GC);
    private final RingBuffer<LiveEvents.GcDetail> gcDetails = new RingBuffer<>(CAP_GC);
    private final RingBuffer<LiveEvents.MonitorEvent> monitorEvents = new RingBuffer<>(CAP_MONITOR);
    private final RingBuffer<LiveEvents.ProbeEvent> probeEvents = new RingBuffer<>(CAP_PROBE);
    private final RingBuffer<LiveEvents.ThreadStateChange> threadStates =
            new RingBuffer<>(CAP_THREAD_STATE);
    private final RingBuffer<LiveEvents.Bookmark> bookmarks = new RingBuffer<>(CAP_BOOKMARK);
    private final RingBuffer<LiveEvents.LogLine> logs = new RingBuffer<>(CAP_LOG);
    private final RingBuffer<LiveEvents.ThreadDump> threadDumps =
            new RingBuffer<>(CAP_THREAD_DUMP);

    /** Handshake metadata copied verbatim into the snapshot META section. */
    private final Map<String, String> meta = new LinkedHashMap<>();
    private volatile long startMillis;
    private volatile int enabledRecordings;

    /** Cumulative count of events dropped on the agent side, overwritten on each heartbeat. */
    private final AtomicLong agentDropped = new AtomicLong();
    private final AtomicLong latestTimeNanos = new AtomicLong();
    /** Whether new snapshot-relevant data arrived since the last materialization. */
    private volatile boolean dirty;

    /** Injects disk-backed heap staging once the session working directory is initialized. */
    public void heapStaging(LiveHeapStaging staging) {
        this.heap = staging;
    }

    public LiveHeapStaging heapStaging() {
        return heap;
    }

    public void hello(LiveFrames.Hello hello) {
        meta.putAll(hello.toMeta());
        startMillis = hello.startMillis;
        enabledRecordings = hello.enabledRecordings;
        dirty = true;
    }

    public int enabledRecordings() {
        return enabledRecordings;
    }

    public long startMillis() {
        return startMillis;
    }

    /**
     * Accepts a single wire frame. Unrecognized frame types are ignored for forward compatibility
     * when a newer agent connects to an older server.
     */
    public synchronized void accept(FrameCodec.Frame frame) {
        switch (frame.type()) {
            case WireProtocol.FRAME_CALL_TRACER:
            case WireProtocol.FRAME_COMPLEXITY:
            case WireProtocol.FRAME_PROBE_DETAILS:
                acceptCpuRecording(frame.type(), frame.payload());
                break;
            case WireProtocol.FRAME_EXCEPTION_SITES:
            case WireProtocol.FRAME_CONTROL_OBJECTS:
            case WireProtocol.FRAME_INSTRUMENT_CALLS:
            case WireProtocol.FRAME_TRACE_SPANS:
            case WireProtocol.FRAME_META:
            case WireProtocol.FRAME_BOOKMARKS:
                acceptExtras(frame.type(), frame.payload());
                break;
            case WireProtocol.FRAME_DICTIONARY:
                dictionary.accept(frame.payload());
                dirty = true;
                break;
            case WireProtocol.FRAME_TELEMETRY:
                for (LiveFrames.TelemetryPoint p : LiveFrames.decodeTelemetry(frame.payload())) {
                    telemetry.add(new LiveEvents.Telemetry(p.channel, p.timeNanos, p.value));
                    bumpTime(p.timeNanos);
                }
                dirty = true;
                break;
            case WireProtocol.FRAME_CPU_SAMPLES:
                acceptCpuSamples(frame.payload());
                dirty = true;
                break;
            case WireProtocol.FRAME_ALLOC_SAMPLES:
                acceptAllocSamples(frame.payload());
                dirty = true;
                break;
            case WireProtocol.FRAME_GC_EVENTS:
                acceptGcEvents(frame.payload());
                dirty = true;
                break;
            case WireProtocol.FRAME_GC_DETAILS:
                acceptGcDetails(frame.payload());
                dirty = true;
                break;
            case WireProtocol.FRAME_MONITOR_EVENTS:
                acceptMonitorEvents(frame.payload());
                dirty = true;
                break;
            case WireProtocol.FRAME_PROBE_EVENTS:
                acceptProbeEvents(frame.payload());
                dirty = true;
                break;
            case WireProtocol.FRAME_THREAD_STATES:
                acceptThreadStates(frame.payload());
                dirty = true;
                break;
            case WireProtocol.FRAME_THREAD_DUMP:
                acceptThreadDump(frame.payload());
                dirty = true;
                break;
            case WireProtocol.FRAME_HEAP_CHUNK: {
                LiveHeapStaging staging = heap;
                if (staging != null) {
                    LiveHeapStaging.Committed before = staging.committed();
                    staging.accept(frame.payload());
                    // Mark dirty only when a complete new heap dump commits; rewriting hundreds of
                    // megabytes on intermediate chunks would stall UI queries.
                    if (staging.committed() != before) {
                        dirty = true;
                    }
                }
                break;
            }
            case WireProtocol.FRAME_HEARTBEAT: {
                LiveFrames.Heartbeat hb = LiveFrames.Heartbeat.decode(frame.payload());
                agentDropped.set(hb.droppedEvents);
                bumpTime(hb.timeNanos);
                break;      // Heartbeats do not alter snapshot data, so do not mark dirty.
            }
            case WireProtocol.FRAME_LOG: {
                LiveFrames.LogLine line = LiveFrames.LogLine.decode(frame.payload());
                logs.add(new LiveEvents.LogLine(line.level, line.timeNanos, line.text));
                bumpTime(line.timeNanos);
                break;      // Agent logs are not persisted in snapshots, so do not mark dirty.
            }
            default:
                Log.debug("Ignoring unrecognized frame: {}", frame.typeName());
        }
    }

    private void acceptCpuSamples(byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        int n = c.varintAsInt();
        long time = 0;
        for (int i = 0; i < n; i++) {
            time += c.varint();     // Delta-encoded timestamp, matching the snapshot section layout.
            int threadId = c.varintAsInt();
            int stackId = c.varintAsInt() - 1;      // Encoded as stackId + 1; 0 means no stack captured.
            int state = c.varintAsInt();
            long weight = c.varint();
            cpuSamples.add(new LiveEvents.CpuSample(time, threadId, stackId, state, weight));
            bumpTime(time);
        }
    }

    private void acceptAllocSamples(byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        int n = c.varintAsInt();
        long time = 0;
        for (int i = 0; i < n; i++) {
            time += c.varint();
            int threadId = c.varintAsInt();
            int stackId = c.varintAsInt() - 1;
            int classId = c.varintAsInt();
            long bytes = c.varint();
            long scale = c.varint();
            int flags = c.varintAsInt();
            allocSamples.add(new LiveEvents.AllocSample(time, threadId, stackId,
                    classId, bytes, scale, flags));
            bumpTime(time);
        }
    }

    private void acceptGcEvents(byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        int n = c.varintAsInt();
        long time = 0;
        for (int i = 0; i < n; i++) {
            time += c.varint();
            long duration = c.varint();
            String collector = c.text();
            String cause = c.text();
            long before = c.varint();
            long after = c.varint();
            int flags = c.varintAsInt();
            gcEvents.add(new LiveEvents.GcEvent(time, duration, collector, cause,
                    before, after, flags));
            bumpTime(time);
        }
    }

    private void acceptMonitorEvents(byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        int n = c.varintAsInt();
        long time = 0;
        for (int i = 0; i < n; i++) {
            time += c.varint();
            int eventType = c.varintAsInt();
            int threadId = c.varintAsInt();
            // Owner thread ID is encoded + 1; 0 means unknown.
            int owner = c.varintAsInt() - 1;
            int classId = c.varintAsInt();
            long objectId = c.varint();
            long duration = c.varint();
            int stackId = c.varintAsInt() - 1;
            monitorEvents.add(new LiveEvents.MonitorEvent(time, eventType, threadId, owner,
                    classId, objectId, duration, stackId));
            bumpTime(time);
        }
    }

    private void acceptProbeEvents(byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        int n = c.varintAsInt();
        long time = 0;
        for (int i = 0; i < n; i++) {
            time += c.varint();
            int probeId = c.varintAsInt();
            int threadId = c.varintAsInt();
            int stackId = c.varintAsInt() - 1;
            long duration = c.varint();
            // Payload text is sent inline rather than as a string-pool index because agent and
            // server maintain independent string pools.
            String payloadText = c.text();
            String split = c.text();
            long controlObjectId = c.varint() - 1;
            int flags = c.varintAsInt();
            probeEvents.add(new LiveEvents.ProbeEvent(time, probeId, threadId, stackId,
                    duration, payloadText, split, controlObjectId, flags));
            bumpTime(time);
        }
    }

    private void acceptThreadStates(byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        int n = c.varintAsInt();
        long time = 0;
        for (int i = 0; i < n; i++) {
            time += c.varint();
            int threadId = c.varintAsInt();
            int newState = c.varintAsInt();
            threadStates.add(new LiveEvents.ThreadStateChange(time, threadId, newState));
            bumpTime(time);
        }
    }

    /**
     * Accepts a single thread dump. Unlike batched event frames, each frame carries one complete
     * thread dump because dumps are infrequent and have nested per-thread lock structures.
     */
    private void acceptThreadDump(byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        long time = c.varint();
        String label = c.text();
        int flags = c.varintAsInt();
        long liveVirtual = c.varint();
        int entryCount = c.varintAsInt();

        java.util.List<LiveEvents.ThreadDumpEntry> entries =
                new java.util.ArrayList<>(Math.min(entryCount, 4096));
        for (int i = 0; i < entryCount; i++) {
            int threadId = c.varintAsInt() - 1;
            int stackId = c.varintAsInt() - 1;
            int state = c.varintAsInt();
            int entryFlags = c.varintAsInt();
            long waitObject = c.varint();
            int waitClass = c.varintAsInt() - 1;
            int waitOwner = c.varintAsInt() - 1;
            int heldCount = c.varintAsInt();
            long[] heldObjects = new long[heldCount];
            int[] heldClasses = new int[heldCount];
            for (int h = 0; h < heldCount; h++) {
                heldObjects[h] = c.varint();
                heldClasses[h] = c.varintAsInt() - 1;
            }
            entries.add(new LiveEvents.ThreadDumpEntry(threadId, stackId, state, entryFlags,
                    waitObject, waitClass, waitOwner, heldObjects, heldClasses));
        }
        threadDumps.add(new LiveEvents.ThreadDump(time, label, flags, liveVirtual, entries));
        bumpTime(time);
    }

    private void acceptGcDetails(byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        int n = c.varintAsInt();
        for (int i = 0; i < n; i++) {
            long start = c.varint();
            long duration = c.varint();
            String collector = c.text();
            String cause = c.text();
            long before = c.varint();
            long after = c.varint();
            boolean full = c.bool();
            gcDetails.add(new LiveEvents.GcDetail(start, duration, collector, cause,
                    before, after, full));
            bumpTime(start);
        }
    }

    /** Records a bookmark added manually from the UI or reported by the agent. */
    public void addBookmark(long timeNanos, String name, int color, int flags) {
        bookmarks.add(new LiveEvents.Bookmark(timeNanos, name, color, flags));
        bumpTime(timeNanos);
        dirty = true;
    }

    private void bumpTime(long timeNanos) {
        latestTimeNanos.accumulateAndGet(timeNanos, Math::max);
    }

    /** Latest event timestamp seen so far, representing the recording duration up to now. */
    public long durationNanos() {
        return latestTimeNanos.get();
    }

    public boolean isDirty() {
        return dirty;
    }

    public RingBuffer<LiveEvents.LogLine> logs() {
        return logs;
    }

    public RingBuffer<LiveEvents.Telemetry> telemetryBuffer() {
        return telemetry;
    }

    // ---------------- Drop accounting ----------------

    /** Number of events dropped by the agent side. */
    public long agentDropped() {
        return agentDropped.get();
    }

    /** Number of events evicted on the server side due to ring buffer capacity limits. */
    public long serverDropped() {
        return cpuSamples.dropped() + allocSamples.dropped() + telemetry.dropped()
                + gcEvents.dropped() + bookmarks.dropped() + monitorEvents.dropped()
                + probeEvents.dropped() + threadStates.dropped() + threadDumps.dropped()
                + traces.dropped() + extraDropped;
    }

    /** Highest buffer fill ratio across event streams, in permyriad (parts per 10,000). */
    public int peakFillPermyriad() {
        int peak = Math.max(cpuSamples.fillPermyriad(), allocSamples.fillPermyriad());
        peak = Math.max(peak, Math.max(telemetry.fillPermyriad(), gcEvents.fillPermyriad()));
        peak = Math.max(peak, Math.max(monitorEvents.fillPermyriad(),
                probeEvents.fillPermyriad()));
        return Math.max(peak, threadStates.fillPermyriad());
    }

    // ---------------- Snapshot materialization ----------------

    /**
     * Materializes accumulated live data into a snapshot file.
     *
     * <p>Clears {@code dirty} so repeated view queries do not rewrite the file when no new data
     * has arrived.
     *
     * @param file destination snapshot path
     * @return number of CPU samples written to the snapshot, for diagnostic logging
     */
    public synchronized long materialize(Path file) throws IOException {
        // Clear dirty before writing so any concurrent updates mark it dirty again for the next pass.
        dirty = false;

        List<LiveDictionary.Method> methods = dictionary.methods();
        List<LiveDictionary.ClassInfo> classes = dictionary.classes();
        List<LiveDictionary.ThreadInfo> threads = dictionary.threads();
        List<LiveDictionary.StackNode> nodes = dictionary.stackNodes();

        LiveEvents.CpuSample[] cpu = cpuSamples.toArray(new LiveEvents.CpuSample[0]);
        LiveEvents.AllocSample[] alloc = allocSamples.toArray(new LiveEvents.AllocSample[0]);
        LiveEvents.Telemetry[] tele = telemetry.toArray(new LiveEvents.Telemetry[0]);
        LiveEvents.GcEvent[] gc = matchGcDetails(gcEvents.toArray(new LiveEvents.GcEvent[0]),
                gcDetails.toArray(new LiveEvents.GcDetail[0]));
        LiveEvents.Bookmark[] marks = bookmarks.toArray(new LiveEvents.Bookmark[0]);
        LiveEvents.MonitorEvent[] monitors =
                monitorEvents.toArray(new LiveEvents.MonitorEvent[0]);
        LiveEvents.ProbeEvent[] probes = probeEvents.toArray(new LiveEvents.ProbeEvent[0]);
        LiveEvents.ThreadStateChange[] states =
                threadStates.toArray(new LiveEvents.ThreadStateChange[0]);
        LiveEvents.ThreadDump[] dumps = threadDumps.toArray(new LiveEvents.ThreadDump[0]);
        List<LiveDictionary.ProbeInfo> probeInfos = dictionary.probes();

        try (SnapshotWriter w = new SnapshotWriter(file)) {
            for (Map.Entry<Integer, byte[]> entry : cpuRecordings.entrySet()) w.writeCpuRecording(entry.getKey(), entry.getValue());
            for(var entry:invalidCpuFrames.entrySet())w.putMeta("cpuRecording.section"+entry.getKey()+".invalidFrames",Long.toString(entry.getValue()));
            w.setBaseNanos(0);
            w.setCreatedAtMillis(startMillis > 0 ? startMillis : System.currentTimeMillis());
            for (Map.Entry<String, String> e : meta.entrySet()) {
                w.putMeta(e.getKey(), e.getValue());
            }
            w.putMeta("recording.durationNanos", Long.toString(durationNanos()));
            w.putMeta("session.kind", "live");
            // Persist drop counts in snapshot metadata so standalone offline inspection knows
            // whether the recording was truncated by ring buffer limits.
            w.putMeta("live.agentDropped", Long.toString(agentDropped()));
            w.putMeta("live.serverDropped", Long.toString(serverDropped()));
            w.putMeta("live.cpuCapacity", Integer.toString(CAP_CPU));
            // Write probe names into META using the same keys as offline snapshots so probe views
            // can render human-readable names such as "JDBC" without special-casing live sessions.
            for (int i = 0; i < probeInfos.size(); i++) {
                LiveDictionary.ProbeInfo probe = probeInfos.get(i);
                if (probe.name.isEmpty()) {
                    continue;
                }
                w.putMeta("probe." + i + ".name", probe.name);
                w.putMeta("probe." + i + ".displayName", probe.displayName);
                if (probe.split) {
                    w.putMeta("probe." + i + ".split", "true");
                }
            }

            for (LiveDictionary.Method m : methods) {
                w.internMethod(m.className, m.methodName, m.signature, m.sourceFile, m.lineNumber);
            }
            for (LiveDictionary.ClassInfo k : classes) {
                w.internClass(k.name, k.classLoader, k.instanceSize, k.superClassId, k.flags);
            }
            for (LiveDictionary.ThreadInfo t : threads) {
                w.addThread(t.name, t.group, t.osThreadId, t.startTimeNanos, t.flags);
            }

            // Rebuild the stack tree and remap agent node IDs to writer node IDs. SnapshotWriter
            // deduplicates identical (parent, method, line, bci) tuples, so node IDs would shift
            // whenever the agent emits non-deduplicated nodes.
            int[] remap = new int[nodes.size()];
            for (int i = 0; i < nodes.size(); i++) {
                LiveDictionary.StackNode n = nodes.get(i);
                int parent = n.parent < 0 ? -1
                        : (n.parent < i ? remap[n.parent] : -1);
                if (n.methodId < 0 || n.methodId >= methods.size()) {
                    // Method entry has not arrived yet; map to -1 rather than writing an out-of-bounds method ID.
                    remap[i] = -1;
                    continue;
                }
                remap[i] = w.pushFrame(parent, n.methodId, n.lineNumber, n.bci);
            }

            writeExtras(w, remap);

            // Samples whose stack cannot be resolved must be skipped because snapshot sample
            // sections require a valid STACKS node index; record the skipped count in META.
            long cpuWritten = 0;
            long droppedNoStack = 0;
            if (cpu.length > 0) {
                try (SnapshotWriter.CpuSampleWriter cw = w.beginCpuSamples()) {
                    for (LiveEvents.CpuSample s : cpu) {
                        int stack = mapStack(remap, s.stackId);
                        if (stack < 0) {
                            droppedNoStack++;
                            continue;
                        }
                        cw.add(s.timeNanos, s.threadId, stack, s.threadState, s.weightNanos);
                        cpuWritten++;
                    }
                }
            }
            if (alloc.length > 0) {
                try (SnapshotWriter.AllocSampleWriter aw = w.beginAllocSamples()) {
                    for (LiveEvents.AllocSample s : alloc) {
                        int stack = mapStack(remap, s.stackId);
                        if (stack < 0) {
                            droppedNoStack++;
                            continue;
                        }
                        aw.add(s.timeNanos, s.threadId, stack, s.classId,
                                s.bytes, s.scale, s.flags);
                    }
                }
            }
            w.putMeta("live.droppedNoStack", Long.toString(droppedNoStack));
            if (tele.length > 0) {
                try (SnapshotWriter.TelemetryWriter tw = w.beginTelemetry()) {
                    for (LiveEvents.Telemetry t : tele) {
                        tw.add(t.channel, t.timeNanos, t.value);
                    }
                }
            }
            if (gc.length > 0) {
                try (SnapshotWriter.GcEventWriter gw = w.beginGcEvents()) {
                    for (LiveEvents.GcEvent e : gc) {
                        gw.add(e.timeNanos, e.durationNanos, e.collectorName, e.cause,
                                e.heapUsedBefore, e.heapUsedAfter, e.flags);
                    }
                }
            }
            if (marks.length > 0) {
                try (SnapshotWriter.BookmarkWriter bw = w.beginBookmarks()) {
                    for (LiveEvents.Bookmark b : marks) {
                        bw.add(b.timeNanos, b.name, b.color, b.flags);
                    }
                }
            }
            if (monitors.length > 0) {
                try (SnapshotWriter.MonitorEventWriter mw = w.beginMonitorEvents()) {
                    for (LiveEvents.MonitorEvent e : monitors) {
                        // Fall back to 0 when a monitor event has no resolved stack (stack capture
                        // may be throttled on hot contention paths, and the section has no null sentinel).
                        int stack = mapStack(remap, e.stackId);
                        mw.add(e.timeNanos, e.eventType, e.threadId, e.ownerThreadId,
                                e.monitorClassId, e.monitorObjectId, e.durationNanos,
                                Math.max(0, stack));
                    }
                }
            }
            if (probes.length > 0) {
                try (SnapshotWriter.ProbeEventWriter pw = w.beginProbeEvents()) {
                    for (LiveEvents.ProbeEvent e : probes) {
                        // Intern payload strings into the snapshot string pool now; over the live
                        // wire they are sent inline because agent and server string pools differ.
                        int payloadIdx = e.payload.isEmpty() ? 0 : w.internString(e.payload);
                        int splitIdx = e.split.isEmpty() ? 0 : w.internString(e.split);
                        pw.add(e.timeNanos, e.probeId, e.threadId,
                                Math.max(0, mapStack(remap, e.stackId)), e.durationNanos,
                                payloadIdx, e.controlObjectId, e.flags, splitIdx);
                    }
                }
            }
            if (states.length > 0) {
                try (SnapshotWriter.ThreadStateWriter sw = w.beginThreadStates()) {
                    for (LiveEvents.ThreadStateChange c : states) {
                        sw.add(c.timeNanos, c.threadId, c.newState);
                    }
                }
            }
            // Heap dump: staged separately outside ring buffers and written only once committed; see LiveHeapStaging.
            LiveHeapStaging staging = heap;
            LiveHeapStaging.Committed heapData = staging == null ? null : staging.committed();
            if (heapData != null) {
                writeHeap(w, heapData, remap);
            }

            if (dumps.length > 0) {
                try (SnapshotWriter.ThreadDumpWriter dw = w.beginThreadDumps()) {
                    for (LiveEvents.ThreadDump d : dumps) {
                        dw.beginDump(d.timeNanos, w.internString(d.label), d.flags,
                                d.liveVirtualThreads);
                        for (LiveEvents.ThreadDumpEntry e : d.entries) {
                            dw.addEntry(e.threadId, mapStack(remap, e.stackId), e.state, e.flags,
                                    e.waitObjectId, e.waitClassId, e.waitOwnerThreadId,
                                    e.heldObjectIds, e.heldClassIds);
                        }
                        dw.endDump();
                    }
                }
            }
            return cpuWritten;
        }
    }

    /**
     * Streams the committed heap dump from staging files into the snapshot without loading
     * hundreds of megabytes into heap memory at once.
     */
    private static void writeHeap(SnapshotWriter w, LiveHeapStaging.Committed heap, int[] remap)
            throws IOException {
        w.putHeapStringSamples(heap.stringSamples);
        w.putMeta("heap.refFieldNames", Boolean.toString(heap.refFieldNames));
        int[] names = new int[heap.fieldNames.size()];
        for (int i = 0; i < names.length; i++) names[i] = w.internString(heap.fieldNames.get(i));
        w.putMeta("heap.objects", Long.toString(heap.objectCount));
        w.putMeta("heap.refs", Long.toString(heap.refCount));
        if (heap.marked) {
            // Enables the "new objects since mark" filter in the Heap Walker UI.
            w.putMeta("heap.marked", "true");
            w.putMeta("heap.newSinceMark", Long.toString(heap.newSinceMark));
        }

        try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(heap.objectCount)) {
            LiveHeapStaging.readObjects(heap,
                    (classId, shallowSize, refStart, refCount, flags) ->
                            ow.add(classId, shallowSize, refStart, refCount, flags));
        }
        try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(heap.refCount)) {
            LiveHeapStaging.readRefs(heap,
                    (targetId, refKind, nameStrIdx) -> rw.add(targetId, refKind & 31,
                            (refKind >>> 5) & 7,
                            heap.refFieldNames && nameStrIdx < names.length ? names[nameStrIdx] : 0));
        }
        if (heap.rootObjectIds.length > 0) {
            try (SnapshotWriter.HeapRootWriter rw = w.beginHeapRoots()) {
                for (int i = 0; i < heap.rootObjectIds.length; i++) {
                    rw.add(heap.rootObjectIds[i], heap.rootTypes[i],
                            heap.rootThreadIds[i], mapStack(remap, heap.rootStackIds[i]));
                }
            }
        }
        if (heap.primitiveObjectIds.length > 0) {
            try (SnapshotWriter.HeapPrimitiveWriter pw =
                         w.beginHeapPrimitives(heap.primitiveObjectIds.length)) {
                for (int i = 0; i < heap.primitiveObjectIds.length; i++) {
                    pw.add(heap.primitiveObjectIds[i], heap.primitiveValues[i],
                            heap.primitiveHashes[i]);
                }
            }
        }
    }

    /**
     * Maximum timestamp skew allowed when matching a GC detail notification to a GC pause event.
     *
     * <p>Set to 50 ms to match the window used by the native agent when writing snapshots
     * ({@code Profiler::MatchGcDetailsLocked}), since Java GC notification timestamps have
     * millisecond resolution relative to JVM start.
     */
    private static final long GC_MATCH_WINDOW_NANOS = 50L * 1000 * 1000;

    /**
     * Pairs asynchronous Java GC notifications with JVMTI GC pause events to populate collector
     * names, causes, and before/after heap sizes.
     *
     * <p>In live mode, JVMTI pause events arrive before the asynchronous Java-side GC notifications.
     * Unmatched details are normal because JVMTI only reports stop-the-world pauses whereas Java
     * GC notifications also fire for concurrent collections.
     */
    private static LiveEvents.GcEvent[] matchGcDetails(LiveEvents.GcEvent[] events,
                                                       LiveEvents.GcDetail[] details) {
        if (events.length == 0 || details.length == 0) {
            return events;
        }
        LiveEvents.GcDetail[] sorted = details.clone();
        java.util.Arrays.sort(sorted, java.util.Comparator.comparingLong(d -> d.startNanos));

        LiveEvents.GcEvent[] out = events.clone();
        int d = 0;
        for (int i = 0; i < events.length; i++) {
            LiveEvents.GcEvent event = events[i];
            out[i] = event;
            if (!event.collectorName.isEmpty()) {
                continue;       // Collector name already populated.
            }
            while (d < sorted.length
                    && sorted[d].startNanos < event.timeNanos - GC_MATCH_WINDOW_NANOS) {
                d++;
            }
            if (d >= sorted.length) {
                break;
            }
            if (sorted[d].startNanos > event.timeNanos + GC_MATCH_WINDOW_NANOS) {
                // No matching detail for this pause; advance to the next pause without advancing d.
                continue;
            }
            LiveEvents.GcDetail detail = sorted[d];
            out[i] = new LiveEvents.GcEvent(event.timeNanos, event.durationNanos,
                    detail.collectorName, detail.cause,
                    detail.heapUsedBefore, detail.heapUsedAfter,
                    detail.full ? (event.flags | 1) : event.flags);
            d++;
        }
        return out;
    }

    /** Maps an agent stack ID to a writer stack ID, returning -1 if absent or out of range. */
    private static int mapStack(int[] remap, int agentStackId) {
        if (agentStackId < 0 || agentStackId >= remap.length) {
            return -1;
        }
        return remap[agentStackId];
    }

    /**
     * Encodes a batch of CPU samples into wire format (shared by tests and matching the native agent).
     *
     * <p>Stack IDs are encoded as {@code stackId + 1} so {@code 0} represents a missing stack.
     */
    public static byte[] encodeCpuSamples(List<LiveEvents.CpuSample> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder(16 + batch.size() * 16);
        b.varint(batch.size());
        long last = 0;
        for (LiveEvents.CpuSample s : batch) {
            b.varint(Math.max(0, s.timeNanos - last));
            last = Math.max(last, s.timeNanos);
            b.varint(s.threadId);
            b.varint(s.stackId + 1);
            b.varint(s.threadState);
            b.varint(s.weightNanos);
        }
        return b.toByteArray();
    }

    public static byte[] encodeAllocSamples(List<LiveEvents.AllocSample> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder(16 + batch.size() * 20);
        b.varint(batch.size());
        long last = 0;
        for (LiveEvents.AllocSample s : batch) {
            b.varint(Math.max(0, s.timeNanos - last));
            last = Math.max(last, s.timeNanos);
            b.varint(s.threadId).varint(s.stackId + 1).varint(s.classId)
                    .varint(s.bytes).varint(s.scale).varint(s.flags);
        }
        return b.toByteArray();
    }

    public static byte[] encodeMonitorEvents(List<LiveEvents.MonitorEvent> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder(16 + batch.size() * 24);
        b.varint(batch.size());
        long last = 0;
        for (LiveEvents.MonitorEvent e : batch) {
            b.varint(Math.max(0, e.timeNanos - last));
            last = Math.max(last, e.timeNanos);
            b.varint(e.eventType).varint(e.threadId)
                    .varint(e.ownerThreadId + 1)      // Encoded + 1; 0 means unknown owner.
                    .varint(e.monitorClassId).varint(e.monitorObjectId)
                    .varint(e.durationNanos)
                    .varint(e.stackId + 1);           // Encoded + 1; 0 means no stack captured.
        }
        return b.toByteArray();
    }

    public static byte[] encodeProbeEvents(List<LiveEvents.ProbeEvent> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder(32 + batch.size() * 48);
        b.varint(batch.size());
        long last = 0;
        for (LiveEvents.ProbeEvent e : batch) {
            b.varint(Math.max(0, e.timeNanos - last));
            last = Math.max(last, e.timeNanos);
            b.varint(e.probeId).varint(e.threadId).varint(e.stackId + 1)
                    .varint(e.durationNanos)
                    .text(e.payload).text(e.split)
                    .varint(e.controlObjectId + 1)    // Encoded + 1; 0 means no associated control object.
                    .varint(e.flags);
        }
        return b.toByteArray();
    }

    public static byte[] encodeThreadStates(List<LiveEvents.ThreadStateChange> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder(16 + batch.size() * 8);
        b.varint(batch.size());
        long last = 0;
        for (LiveEvents.ThreadStateChange c : batch) {
            b.varint(Math.max(0, c.timeNanos - last));
            last = Math.max(last, c.timeNanos);
            b.varint(c.threadId).varint(c.newState);
        }
        return b.toByteArray();
    }

    /** Encodes a single thread dump into one wire frame. */
    public static byte[] encodeThreadDump(LiveEvents.ThreadDump dump) {
        FrameCodec.Builder b = new FrameCodec.Builder(1024 + dump.entries.size() * 32);
        b.varint(Math.max(0, dump.timeNanos)).text(dump.label).varint(dump.flags)
                .varint(Math.max(0, dump.liveVirtualThreads))
                .varint(dump.entries.size());
        for (LiveEvents.ThreadDumpEntry e : dump.entries) {
            // Optional IDs are encoded + 1 so 0 means absent or unknown.
            b.varint(e.threadId + 1).varint(e.stackId + 1).varint(Math.max(0, e.state))
                    .varint(e.flags).varint(Math.max(0, e.waitObjectId))
                    .varint(e.waitClassId + 1).varint(e.waitOwnerThreadId + 1);
            int held = e.heldObjectIds == null ? 0 : e.heldObjectIds.length;
            b.varint(held);
            for (int i = 0; i < held; i++) {
                b.varint(e.heldObjectIds[i])
                        .varint((e.heldClassIds == null ? -1 : e.heldClassIds[i]) + 1);
            }
        }
        return b.toByteArray();
    }

    public static byte[] encodeGcDetails(List<LiveEvents.GcDetail> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(batch.size());
        for (LiveEvents.GcDetail d : batch) {
            b.varint(Math.max(0, d.startNanos)).varint(Math.max(0, d.durationNanos))
                    .text(d.collectorName).text(d.cause)
                    .varint(Math.max(0, d.heapUsedBefore)).varint(Math.max(0, d.heapUsedAfter))
                    .bool(d.full);
        }
        return b.toByteArray();
    }

    public static byte[] encodeGcEvents(List<LiveEvents.GcEvent> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(batch.size());
        long last = 0;
        for (LiveEvents.GcEvent e : batch) {
            b.varint(Math.max(0, e.timeNanos - last));
            last = Math.max(last, e.timeNanos);
            b.varint(e.durationNanos).text(e.collectorName).text(e.cause)
                    .varint(e.heapUsedBefore).varint(e.heapUsedAfter).varint(e.flags);
        }
        return b.toByteArray();
    }

    /** Encodes a telemetry frame. */
    public static byte[] encodeTelemetry(List<LiveEvents.Telemetry> batch) {
        java.util.List<LiveFrames.TelemetryPoint> points = new java.util.ArrayList<>(batch.size());
        for (LiveEvents.Telemetry t : batch) {
            points.add(new LiveFrames.TelemetryPoint(t.channel, t.timeNanos, t.value));
        }
        return LiveFrames.encodeTelemetry(points);
    }

    /** Returns the heap-used telemetry channel ID shared across agent and tests. */
    public static int heapUsedChannel() {
        return VlxFormat.TELEMETRY_HEAP_USED;
    }
}
