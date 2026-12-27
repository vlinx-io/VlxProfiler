package io.vlinx.profiler.snapshot.jfr;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.IntArray;
import io.vlinx.profiler.snapshot.LongArray;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedClassLoader;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedObject;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Converts a JDK Flight Recorder ({@code .jfr}) file into a {@code .vlxsnap} snapshot.
 *
 * <p><b>Explicit event mapping and transparent drop reporting.</b> A standard {@code profile} JFR
 * recording contains over a hundred event types, many of which (internal G1 phase timings, module
 * graphs, OS process lists) have no corresponding section in a VLX snapshot. Recognized events are
 * mapped according to their exact semantics, while unrecognized event types are dropped and tallied
 * explicitly in {@link Result#droppedTypes}.
 *
 * <p><b>Supported JFR events.</b> CPU samples come from {@code jdk.ExecutionSample} and
 * {@code jdk.NativeMethodSample}; allocation samples from {@code jdk.ObjectAllocationSample} and
 * the two TLAB allocation events; GC pauses and heap before/after occupancy from
 * {@code jdk.GarbageCollection} paired with {@code jdk.GCHeapSummary}; monitor contention and wait
 * events from {@code jdk.JavaMonitorEnter} and {@code jdk.JavaMonitorWait}; partial thread state
 * timelines from park, sleep, monitor, socket, and file I/O duration events; and telemetries from
 * {@code jdk.CPULoad} and periodic statistics events. See {@link #HANDLED} for the complete table.
 *
 * <p><b>Timestamp ordering.</b> {@link RecordingFile} does not yield events in global timestamp
 * order because each event type flushes its own chunk buffer independently, whereas VLX sections
 * use monotonic delta-encoded timestamps. Events are therefore collected into primitive arrays and
 * stably sorted by timestamp before writing sections.
 *
 * <p>Usage:
 * <pre>{@code
 * JfrImporter.Result r = JfrImporter.convert(Path.of("x.jfr"), Path.of("x.vlxsnap"),
 *         new JfrImporter.Options(), System.out::println);
 * }</pre>
 */
public final class JfrImporter {

    /** 4-byte JFR file magic header ({@code FLR\0}). */
    private static final byte[] MAGIC = {'F', 'L', 'R', 0};

    /**
     * Fallback CPU sampling period when {@code jdk.ActiveSetting} is absent from the recording.
     *
     * <p>10 ms matches the default {@code jdk.ExecutionSample} period in JDK's {@code profile.jfc}
     * configuration. Because all execution samples share a uniform weight, this fallback affects
     * absolute nanosecond totals without changing relative method percentages.
     */
    private static final long DEFAULT_SAMPLE_PERIOD_NANOS = 10_000_000L;

    /** JVM {@code ACC_NATIVE} modifier bit extracted from {@link RecordedMethod#getModifiers()}. */
    private static final int ACC_NATIVE = 0x0100;

    /** Target snapshot section for a recognized JFR event type, used for CLI summary grouping. */
    public enum Destination {
        CPU("CPU Samples"),
        ALLOC("Allocation Samples"),
        GC("GC Events"),
        MONITOR("Monitor Events"),
        THREAD_STATE("Thread States"),
        TELEMETRY("Telemetries"),
        META("Metadata");

        private final String label;

        Destination(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** Mapping from JFR event type name to target section; unlisted event types are dropped. */
    private static final Map<String, Destination> HANDLED = buildHandledTable();

    private static Map<String, Destination> buildHandledTable() {
        Map<String, Destination> m = new LinkedHashMap<>();
        m.put("jdk.ExecutionSample", Destination.CPU);
        m.put("jdk.NativeMethodSample", Destination.CPU);

        m.put("jdk.ObjectAllocationSample", Destination.ALLOC);
        m.put("jdk.ObjectAllocationInNewTLAB", Destination.ALLOC);
        m.put("jdk.ObjectAllocationOutsideTLAB", Destination.ALLOC);

        m.put("jdk.GarbageCollection", Destination.GC);
        m.put("jdk.GCHeapSummary", Destination.GC);
        m.put("jdk.YoungGarbageCollection", Destination.GC);

        m.put("jdk.JavaMonitorEnter", Destination.MONITOR);
        m.put("jdk.JavaMonitorWait", Destination.MONITOR);

        m.put("jdk.ThreadStart", Destination.THREAD_STATE);
        m.put("jdk.ThreadEnd", Destination.THREAD_STATE);
        m.put("jdk.ThreadPark", Destination.THREAD_STATE);
        m.put("jdk.ThreadSleep", Destination.THREAD_STATE);
        m.put("jdk.SocketRead", Destination.THREAD_STATE);
        m.put("jdk.SocketWrite", Destination.THREAD_STATE);
        m.put("jdk.FileRead", Destination.THREAD_STATE);
        m.put("jdk.FileWrite", Destination.THREAD_STATE);
        m.put("jdk.FileForce", Destination.THREAD_STATE);

        m.put("jdk.CPULoad", Destination.TELEMETRY);
        m.put("jdk.JavaThreadStatistics", Destination.TELEMETRY);
        m.put("jdk.ClassLoadingStatistics", Destination.TELEMETRY);
        m.put("jdk.GCHeapConfiguration", Destination.TELEMETRY);

        m.put("jdk.JVMInformation", Destination.META);
        m.put("jdk.OSInformation", Destination.META);
        m.put("jdk.CPUInformation", Destination.META);
        m.put("jdk.InitialSystemProperty", Destination.META);
        m.put("jdk.ActiveSetting", Destination.META);
        m.put("jdk.ActiveRecording", Destination.META);
        return m;
    }

    /** Conversion options. */
    public static final class Options {
        /**
         * Explicit CPU sample weight in nanoseconds, or 0 to read the period from
         * {@code jdk.ActiveSetting} in the recording.
         */
        public long samplePeriodNanos;
    }

    /** Event count per JFR event type; {@code destination == null} indicates the type was dropped. */
    public record TypeCount(String name, long count, Destination destination) {
    }

    /** Conversion summary statistics reported by the CLI. */
    public static final class Result {
        public long eventsRead;
        public long eventsImported;
        public long eventsDropped;
        /** Imported event types sorted by descending count. */
        public final List<TypeCount> importedTypes = new ArrayList<>();
        /** Dropped event types sorted by descending count. */
        public final List<TypeCount> droppedTypes = new ArrayList<>();

        public long cpuSamples;
        public long allocSamples;
        public long allocBytes;
        public long gcEvents;
        public long monitorEvents;
        public long threadStateChanges;
        public long telemetryPoints;

        public int threadCount;
        public int methodCount;
        public int classCount;
        public int stackNodeCount;

        /** Effective CPU sample period in nanoseconds. */
        public long samplePeriodNanos;
        /** True if {@link #samplePeriodNanos} was read from {@code jdk.ActiveSetting} in the recording. */
        public boolean samplePeriodFromRecording;
        /** True if {@link #samplePeriodNanos} was explicitly overridden via {@link Options}. */
        public boolean samplePeriodOverridden;

        /** CPU sample events dropped because they carried no stack trace. */
        public long cpuSamplesWithoutStack;
        /** Allocation sample events attached to a placeholder frame because they carried no stack trace. */
        public long allocSamplesWithoutStack;
        /** Stack traces already marked truncated by JFR. */
        public long truncatedStacks;
        /** GC events missing paired before/after {@code jdk.GCHeapSummary} heap occupancy. */
        public long gcWithoutHeapUsage;
        /** Duplicate allocation events dropped when both {@code ObjectAllocationSample} and TLAB events were active. */
        public long allocOverlapDropped;

        /** Total time span covered by the recording, in nanoseconds. */
        public long recordingNanos;
        public long elapsedMillis;
        public long outputBytes;
    }

    // ---------------- State accumulated during single-pass event scan ----------------

    private final Path source;
    private final Options options;
    private final Consumer<String> log;
    private final Result result = new Result();

    /** Per-type event counts across the entire recording. */
    private final Map<String, Long> typeCounts = new HashMap<>();

    private SnapshotWriter writer;

    /** Recording start origin: earliest event timestamp in nanoseconds. */
    private long originNanos = Long.MAX_VALUE;
    private long lastNanos = Long.MIN_VALUE;

    // CPU samples; weights are resolved after scanning all ActiveSetting events.
    private static final int KIND_EXECUTION = 0;
    private static final int KIND_NATIVE = 1;

    private final LongArray cpuTime = new LongArray(4096);
    private final IntArray cpuThread = new IntArray(4096);
    private final IntArray cpuStack = new IntArray(4096);
    private final IntArray cpuState = new IntArray(4096);
    private final IntArray cpuKind = new IntArray(4096);

    // Allocation samples; JFR offers two distinct allocation sampling mechanisms (see SCHEME_*).
    private static final int SCHEME_SAMPLE = 0;
    private static final int SCHEME_TLAB = 1;

    private final LongArray allocTime = new LongArray(1024);
    private final IntArray allocThread = new IntArray(1024);
    private final IntArray allocStack = new IntArray(1024);
    private final IntArray allocClass = new IntArray(1024);
    private final LongArray allocSize = new LongArray(1024);
    private final LongArray allocScale = new LongArray(1024);
    private final IntArray allocFlags = new IntArray(1024);
    private final IntArray allocScheme = new IntArray(1024);

    // Monitor events
    private final LongArray monTime = new LongArray(64);
    private final IntArray monType = new IntArray(64);
    private final IntArray monThread = new IntArray(64);
    private final IntArray monOwner = new IntArray(64);
    private final IntArray monClass = new IntArray(64);
    private final LongArray monObject = new LongArray(64);
    private final LongArray monDuration = new LongArray(64);
    private final IntArray monStack = new IntArray(64);

    // Thread state transitions
    private final LongArray stateTime = new LongArray(64);
    private final IntArray stateThread = new IntArray(64);
    private final IntArray stateValue = new IntArray(64);

    // Telemetries: channel ID -> timestamps and values
    private final Map<Integer, LongArray> telemetryTime = new LinkedHashMap<>();
    private final Map<Integer, LongArray> telemetryValue = new LinkedHashMap<>();

    /** GC records keyed by {@code gcId} to pair {@code GarbageCollection} with {@code GCHeapSummary}. */
    private final Map<Integer, GcRecord> gcById = new LinkedHashMap<>();
    /** {@code gcId}s explicitly tagged by {@code jdk.YoungGarbageCollection}. */
    private final Set<Integer> youngGcIds = new HashSet<>();

    private static final class GcRecord {
        int gcId;
        long timeNanos;
        long durationNanos;
        String collector = "";
        String cause = "";
        long heapBefore = -1;
        long heapAfter = -1;
        boolean hasCollection;
    }

    /** Thread identity key -> snapshot thread ID; see {@link #internThread}. */
    private final Map<String, Integer> threadIds = new HashMap<>();
    /** Method signature key -> snapshot method ID. */
    private final Map<String, Integer> methodIds = new HashMap<>();
    /** Class + loader key -> snapshot class ID. */
    private final Map<String, Integer> classIds = new HashMap<>();

    /** Metadata key-value pairs populated during the scan. */
    private final Map<String, String> meta = new LinkedHashMap<>();

    /** Numeric JFR event type ID -> configured period in nanoseconds from {@code jdk.ActiveSetting}. */
    private final Map<Long, Long> periodByTypeId = new HashMap<>();
    /**
     * Numeric type IDs observed for the two CPU sample event types.
     *
     * <p>Stored as sets because multi-chunk JFR recordings assign type IDs per chunk, so the same
     * event name can carry different numeric IDs across concatenated chunks.
     */
    private final Set<Long> executionSampleTypeIds = new HashSet<>();
    private final Set<Long> nativeSampleTypeIds = new HashSet<>();

    /** Lazily created placeholder stack node for stackless allocation/monitor events. */
    private int noStackNodeId = -1;
    /** Lazily created placeholder thread entry for events without a recorded thread. */
    private int unknownThreadId = -1;

    private JfrImporter(Path source, Options options, Consumer<String> log) {
        this.source = source;
        this.options = options == null ? new Options() : options;
        this.log = log == null ? s -> {
        } : log;
    }

    /** Returns true if {@code file} starts with the 4-byte {@code FLR\0} JFR magic header. */
    public static boolean looksLikeJfr(Path file) {
        byte[] head = new byte[MAGIC.length];
        try (InputStream in = Files.newInputStream(file)) {
            if (in.readNBytes(head, 0, head.length) < head.length) {
                return false;
            }
        } catch (IOException e) {
            return false;
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (head[i] != MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    public static Result convert(Path source, Path out) throws IOException {
        return convert(source, out, new Options(), null);
    }

    public static Result convert(Path source, Path out, Options options, Consumer<String> log)
            throws IOException {
        return new JfrImporter(source, options, log).run(out);
    }

    private Result run(Path out) throws IOException {
        long started = System.currentTimeMillis();
        try (SnapshotWriter w = new SnapshotWriter(out)) {
            this.writer = w;
            try {
                scan();
            } catch (RuntimeException | IOException e) {
                // If scanning aborts midway, try-with-resources still closes SnapshotWriter and
                // writes a structurally valid header; flag DATA_LOSS so readers know it is truncated.
                w.markDataLoss();
                throw e;
            }
            writeSections();
            writeMeta();
            // Capture dictionary counts before SnapshotWriter closes.
            result.threadCount = w.threadCount();
            result.methodCount = w.methodCount();
            result.classCount = w.classCount();
            result.stackNodeCount = w.stackNodeCount();
        }
        result.elapsedMillis = System.currentTimeMillis() - started;
        result.outputBytes = Files.size(out);
        finishTypeReport();
        return result;
    }

    // ---------------- Event Scanning ----------------

    private void scan() throws IOException {
        long lastReport = System.currentTimeMillis();
        try (RecordingFile file = new RecordingFile(source)) {
            while (file.hasMoreEvents()) {
                RecordedEvent e = file.readEvent();
                result.eventsRead++;
                String type = e.getEventType().getName();
                typeCounts.merge(type, 1L, Long::sum);
                rememberSamplerTypeId(type, e.getEventType().getId());

                Destination dest = HANDLED.get(type);
                if (dest == null) {
                    result.eventsDropped++;
                    continue;
                }
                result.eventsImported++;
                dispatch(dest, type, e);

                if (System.currentTimeMillis() - lastReport > 3000) {
                    lastReport = System.currentTimeMillis();
                    log.accept(String.format("  Read %,d events", result.eventsRead));
                }
            }
        }
        if (originNanos == Long.MAX_VALUE) {
            originNanos = 0;
            lastNanos = 0;
        }
        result.recordingNanos = Math.max(0, lastNanos - originNanos);
        resolveSamplePeriod();
    }

    /**
     * Records numeric JFR event type IDs for CPU sampling events so they can be matched against
     * {@code jdk.ActiveSetting.id} entries (which carry numeric type IDs without event names).
     */
    private void rememberSamplerTypeId(String type, long id) {
        if (type.equals("jdk.ExecutionSample")) {
            executionSampleTypeIds.add(id);
        } else if (type.equals("jdk.NativeMethodSample")) {
            nativeSampleTypeIds.add(id);
        }
    }

    /** Returns the first configured period found for any type ID in {@code typeIds}, or null. */
    private Long periodOfAny(Set<Long> typeIds) {
        for (Long id : typeIds) {
            Long period = periodByTypeId.get(id);
            if (period != null) {
                return period;
            }
        }
        return null;
    }

    private void dispatch(Destination dest, String type, RecordedEvent e) {
        switch (dest) {
            case CPU -> readCpuSample(type, e);
            case ALLOC -> readAllocSample(type, e);
            case GC -> readGc(type, e);
            case MONITOR -> readMonitor(type, e);
            case THREAD_STATE -> readThreadState(type, e);
            case TELEMETRY -> readTelemetry(type, e);
            case META -> readMeta(type, e);
            default -> {
            }
        }
    }

    private void resolveSamplePeriod() {
        if (options.samplePeriodNanos > 0) {
            result.samplePeriodNanos = options.samplePeriodNanos;
            result.samplePeriodOverridden = true;
            return;
        }
        Long fromFile = periodOfAny(executionSampleTypeIds);
        result.samplePeriodFromRecording = fromFile != null;
        result.samplePeriodNanos = fromFile != null ? fromFile : DEFAULT_SAMPLE_PERIOD_NANOS;
    }

    /**
     * Effective nanosecond weight of a CPU sample of {@code kind}. Native method samples may have a
     * distinct period unless explicitly overridden by {@link Options#samplePeriodNanos}.
     */
    private long weightOf(int kind) {
        if (kind == KIND_NATIVE && !result.samplePeriodOverridden) {
            Long p = periodOfAny(nativeSampleTypeIds);
            if (p != null) {
                return p;
            }
        }
        return result.samplePeriodNanos;
    }

    private void readActiveSetting(RecordedEvent e) {
        if (!e.hasField("name") || !e.hasField("value") || !e.hasField("id")) {
            return;
        }
        if (!"period".equals(e.getString("name"))) {
            return;
        }
        long nanos = parseDuration(e.getString("value"));
        if (nanos > 0) {
            periodByTypeId.put(e.getLong("id"), nanos);
        }
    }

    /**
     * Parses a JFR duration setting string such as {@code "10 ms"} into nanoseconds, or returns -1
     * for non-duration values such as {@code "everyChunk"}.
     */
    static long parseDuration(String value) {
        if (value == null) {
            return -1;
        }
        String v = value.trim();
        int split = 0;
        while (split < v.length() && (Character.isDigit(v.charAt(split)) || v.charAt(split) == '.')) {
            split++;
        }
        if (split == 0) {
            return -1;
        }
        double amount;
        try {
            amount = Double.parseDouble(v.substring(0, split));
        } catch (NumberFormatException ex) {
            return -1;
        }
        return switch (v.substring(split).trim()) {
            case "ns" -> (long) amount;
            case "us" -> (long) (amount * 1_000L);
            case "ms" -> (long) (amount * 1_000_000L);
            case "s" -> (long) (amount * 1_000_000_000L);
            case "m" -> (long) (amount * 60_000_000_000L);
            default -> -1;
        };
    }

    // ---------------- CPU Samples ----------------

    private void readCpuSample(String type, RecordedEvent e) {
        long time = timeOf(e);
        int stackId = internStack(e.getStackTrace());
        if (stackId < 0) {
            // A CPU sample without a stack trace carries no actionable call-tree data.
            result.cpuSamplesWithoutStack++;
            return;
        }
        RecordedThread t = e.hasField("sampledThread") ? e.getThread("sampledThread") : e.getThread();
        cpuTime.add(time);
        cpuThread.add(internThread(t));
        cpuStack.add(stackId);
        cpuState.add(mapThreadState(e.hasField("state") ? e.getString("state") : null));
        cpuKind.add(type.equals("jdk.NativeMethodSample") ? KIND_NATIVE : KIND_EXECUTION);
        result.cpuSamples++;
    }

    /**
     * Maps a JFR thread state string to the corresponding VLX thread state constant.
     *
     * <p>Unrecognized values default to {@code THREAD_STATE_RUNNABLE}; JFR's execution sampler only
     * samples threads actively executing bytecode or native code rather than parked/blocked threads.
     */
    static int mapThreadState(String state) {
        if (state == null) {
            return VlxFormat.THREAD_STATE_RUNNABLE;
        }
        return switch (state) {
            case "STATE_SLEEPING", "STATE_IN_OBJECT_WAIT", "STATE_IN_OBJECT_WAIT_TIMED",
                 "STATE_PARKED", "STATE_PARKED_TIMED" -> VlxFormat.THREAD_STATE_WAITING;
            case "STATE_BLOCKED_ON_MONITOR_ENTER" -> VlxFormat.THREAD_STATE_BLOCKED;
            case "STATE_NEW", "STATE_TERMINATED" -> VlxFormat.THREAD_STATE_INACTIVE;
            default -> VlxFormat.THREAD_STATE_RUNNABLE;
        };
    }

    // ---------------- Allocation Samples ----------------

    private void readAllocSample(String type, RecordedEvent e) {
        long size;
        long scale = 1;
        int flags = 0;
        int scheme;
        if (type.equals("jdk.ObjectAllocationSample")) {
            // weight is JFR's estimated bytes allocated since the previous sample, not single-object
            // shallow size; storing size=weight and scale=1 preserves JFR's exact byte estimate.
            size = e.hasField("weight") ? e.getLong("weight") : 0;
            scheme = SCHEME_SAMPLE;
        } else {
            size = e.hasField("allocationSize") ? e.getLong("allocationSize") : 0;
            scheme = SCHEME_TLAB;
            if (type.equals("jdk.ObjectAllocationOutsideTLAB")) {
                // Direct outside-TLAB allocation: each event represents one exact allocation.
                flags = 1;
            } else if (size > 0 && e.hasField("tlabSize")) {
                // ObjectAllocationInNewTLAB fires once per TLAB refill; scale estimates how many
                // objects of this size fit in the TLAB so size * scale reconstructs TLAB bytes.
                long tlabSize = e.getLong("tlabSize");
                if (tlabSize > size) {
                    scale = Math.max(1, Math.round(tlabSize / (double) size));
                }
            }
        }
        if (size <= 0) {
            return;
        }
        long time = timeOf(e);
        int stackId = internStack(e.getStackTrace());
        if (stackId < 0) {
            // Keep stackless allocation samples attached to an explicit placeholder frame so their
            // class and byte volume are still accounted for.
            stackId = noStackNode();
            result.allocSamplesWithoutStack++;
        }
        allocTime.add(time);
        allocThread.add(internThread(e.getThread()));
        allocStack.add(stackId);
        allocClass.add(internClass(e.hasField("objectClass") ? e.getClass("objectClass") : null));
        allocSize.add(size);
        allocScale.add(scale);
        allocFlags.add(flags);
        allocScheme.add(scheme);
    }

    // ---------------- GC ----------------

    private void readGc(String type, RecordedEvent e) {
        if (!e.hasField("gcId")) {
            return;
        }
        long time = timeOf(e);
        int gcId = e.getInt("gcId");
        switch (type) {
            case "jdk.GarbageCollection" -> {
                GcRecord rec = gcRecord(gcId);
                rec.hasCollection = true;
                rec.timeNanos = time;
                rec.durationNanos = e.hasField("duration") ? e.getDuration().toNanos() : 0;
                rec.collector = e.hasField("name") ? nullToEmpty(e.getString("name")) : "";
                rec.cause = e.hasField("cause") ? nullToEmpty(e.getString("cause")) : "";
            }
            case "jdk.YoungGarbageCollection" -> youngGcIds.add(gcId);
            case "jdk.GCHeapSummary" -> {
                GcRecord rec = gcRecord(gcId);
                long used = e.hasField("heapUsed") ? e.getLong("heapUsed") : -1;
                String when = e.hasField("when") ? e.getString("when") : "";
                if (used >= 0) {
                    if ("Before GC".equals(when)) {
                        rec.heapBefore = used;
                    } else if ("After GC".equals(when)) {
                        rec.heapAfter = used;
                    }
                    // Also feed Before/After GC heap occupancy into the Heap Used telemetry channel.
                    addTelemetry(VlxFormat.TELEMETRY_HEAP_USED, time, used);
                }
                long committed = heapCommitted(e);
                if (committed > 0) {
                    addTelemetry(VlxFormat.TELEMETRY_HEAP_COMMITTED, time, committed);
                }
            }
            default -> {
            }
        }
    }

    private GcRecord gcRecord(int gcId) {
        return gcById.computeIfAbsent(gcId, k -> {
            GcRecord r = new GcRecord();
            r.gcId = k;
            return r;
        });
    }

    private static long heapCommitted(RecordedEvent e) {
        if (!e.hasField("heapSpace")) {
            return -1;
        }
        Object value = e.getValue("heapSpace");
        if (value instanceof RecordedObject space && space.hasField("committedSize")) {
            return space.getLong("committedSize");
        }
        return -1;
    }

    // ---------------- Monitor Events & Thread States ----------------

    private void readMonitor(String type, RecordedEvent e) {
        long time = timeOf(e);
        long duration = e.hasField("duration") ? e.getDuration().toNanos() : 0;
        int threadId = internThread(e.getThread());
        boolean blocked = type.equals("jdk.JavaMonitorEnter");
        int stackId = internStack(e.getStackTrace());

        monTime.add(time);
        monType.add(blocked ? 0 : 1);
        monThread.add(threadId);
        // Only JavaMonitorEnter.previousOwner identifies the contending lock holder (JavaMonitorWait's
        // notifier is the waking thread, not a blocker). Check the field value for null rather than
        // hasField so unknown owners remain -1 instead of interning a synthetic placeholder blocker.
        RecordedThread owner = blocked ? e.getThread("previousOwner") : null;
        monOwner.add(owner == null ? -1 : internThread(owner));
        monClass.add(internClass(e.hasField("monitorClass") ? e.getClass("monitorClass") : null));
        monObject.add(e.hasField("address") ? e.getLong("address") : 0);
        monDuration.add(duration);
        monStack.add(stackId < 0 ? noStackNode() : stackId);
        result.monitorEvents++;

        // Record the blocked/waiting interval on the thread state timeline as well.
        addStateSpan(threadId, time, duration,
                blocked ? VlxFormat.THREAD_STATE_BLOCKED : VlxFormat.THREAD_STATE_WAITING);
    }

    private void readThreadState(String type, RecordedEvent e) {
        long time = timeOf(e);
        switch (type) {
            case "jdk.ThreadStart" -> {
                RecordedThread t = e.hasField("thread") ? e.getThread("thread") : e.getThread();
                addState(internThread(t), time, VlxFormat.THREAD_STATE_RUNNABLE);
            }
            case "jdk.ThreadEnd" -> {
                RecordedThread t = e.hasField("thread") ? e.getThread("thread") : e.getThread();
                addState(internThread(t), time, VlxFormat.THREAD_STATE_INACTIVE);
            }
            default -> {
                long duration = e.hasField("duration") ? e.getDuration().toNanos() : 0;
                addStateSpan(internThread(e.getThread()), time, duration, stateForType(type));
            }
        }
    }

    static int stateForType(String type) {
        return switch (type) {
            case "jdk.SocketRead", "jdk.SocketWrite" -> VlxFormat.THREAD_STATE_NET_IO;
            case "jdk.FileRead", "jdk.FileWrite", "jdk.FileForce" -> VlxFormat.THREAD_STATE_FILE_IO;
            default -> VlxFormat.THREAD_STATE_WAITING;
        };
    }

    /** Records a bounded non-runnable interval followed by a transition back to Runnable. */
    private void addStateSpan(int threadId, long startNanos, long durationNanos, int state) {
        addState(threadId, startNanos, state);
        if (durationNanos > 0) {
            addState(threadId, startNanos + durationNanos, VlxFormat.THREAD_STATE_RUNNABLE);
        }
    }

    private void addState(int threadId, long timeNanos, int state) {
        stateTime.add(timeNanos);
        stateThread.add(threadId);
        stateValue.add(state);
        if (timeNanos > lastNanos) {
            lastNanos = timeNanos;
        }
        result.threadStateChanges++;
    }

    // ---------------- Telemetries & Metadata ----------------

    private void readTelemetry(String type, RecordedEvent e) {
        long time = timeOf(e);
        switch (type) {
            case "jdk.CPULoad" -> {
                // Snapshot CPU load channels store basis points (0..10000).
                if (e.hasField("jvmUser") && e.hasField("jvmSystem")) {
                    double load = e.getDouble("jvmUser") + e.getDouble("jvmSystem");
                    addTelemetry(VlxFormat.TELEMETRY_CPU_LOAD_PROCESS, time,
                            Math.round(load * 10000));
                }
                if (e.hasField("machineTotal")) {
                    addTelemetry(VlxFormat.TELEMETRY_CPU_LOAD_SYSTEM, time,
                            Math.round(e.getDouble("machineTotal") * 10000));
                }
            }
            case "jdk.JavaThreadStatistics" -> {
                if (e.hasField("activeCount")) {
                    addTelemetry(VlxFormat.TELEMETRY_THREAD_COUNT, time, e.getLong("activeCount"));
                }
                if (e.hasField("daemonCount")) {
                    addTelemetry(VlxFormat.TELEMETRY_DAEMON_THREAD_COUNT, time,
                            e.getLong("daemonCount"));
                }
            }
            case "jdk.ClassLoadingStatistics" -> {
                if (e.hasField("loadedClassCount") && e.hasField("unloadedClassCount")) {
                    addTelemetry(VlxFormat.TELEMETRY_CLASS_COUNT, time,
                            e.getLong("loadedClassCount") - e.getLong("unloadedClassCount"));
                }
            }
            case "jdk.GCHeapConfiguration" -> {
                if (e.hasField("maxSize")) {
                    addTelemetry(VlxFormat.TELEMETRY_HEAP_MAX, time, e.getLong("maxSize"));
                }
            }
            default -> {
            }
        }
    }

    private void addTelemetry(int channel, long timeNanos, long value) {
        telemetryTime.computeIfAbsent(channel, k -> new LongArray()).add(timeNanos);
        telemetryValue.computeIfAbsent(channel, k -> new LongArray()).add(value);
        result.telemetryPoints++;
    }

    private void readMeta(String type, RecordedEvent e) {
        // Include metadata event timestamps in origin calculation so early samples stay non-negative.
        timeOf(e);
        switch (type) {
            case "jdk.ActiveSetting" -> readActiveSetting(e);
            case "jdk.JVMInformation" -> {
                // Store verbose banner under jvm.versionFull; concise version comes from java.vm.version.
                putIfPresent(e, "jvmVersion", "jvm.versionFull");
                putIfPresent(e, "jvmArguments", "jvm.arguments");
            }
            case "jdk.OSInformation" -> {
                if (e.hasField("osVersion")) {
                    meta.put("os.version", oneLine(e.getString("osVersion")));
                }
            }
            case "jdk.CPUInformation" -> {
                putIfPresent(e, "cpu", "cpu.model");
                if (e.hasField("hwThreads")) {
                    meta.put("cpu.hwThreads", Integer.toString(e.getInt("hwThreads")));
                }
            }
            case "jdk.InitialSystemProperty" -> {
                // JFR records only VM-defined initial properties; leave absent properties blank.
                String key = e.hasField("key") ? e.getString("key") : null;
                String value = e.hasField("value") ? e.getString("value") : null;
                if (key == null || value == null) {
                    return;
                }
                switch (key) {
                    case "java.vm.version" -> meta.put("jvm.version", value);
                    case "java.vm.vendor" -> meta.put("jvm.vendor", value);
                    case "java.vm.name" -> meta.put("jvm.name", value);
                    case "sun.java.command" -> meta.put("process.command", value);
                    default -> {
                    }
                }
            }
            case "jdk.ActiveRecording" -> putIfPresent(e, "name", "jfr.recordingName");
            default -> {
            }
        }
    }

    private void putIfPresent(RecordedEvent e, String field, String metaKey) {
        if (e.hasField(field)) {
            String v = e.getString(field);
            if (v != null && !v.isEmpty()) {
                meta.put(metaKey, v);
            }
        }
    }

    // ---------------- Dictionaries: Threads, Methods, Classes, Stacks ----------------

    private int internThread(RecordedThread t) {
        if (t == null) {
            return unknownThread();
        }
        // Key by Java thread ID when > 0, falling back to OS thread ID (for internal VM threads)
        // or thread names, with distinct prefixes so ID namespaces never collide.
        long javaId = t.getJavaThreadId();
        long osId = t.getOSThreadId();
        String key;
        if (javaId > 0) {
            key = "j" + javaId;
        } else if (osId > 0) {
            key = "o" + osId;
        } else {
            key = "n" + t.getJavaName() + '/' + t.getOSName();
        }
        Integer existing = threadIds.get(key);
        if (existing != null) {
            return existing;
        }
        String name = t.getJavaName() != null ? t.getJavaName() : t.getOSName();
        String group = t.getThreadGroup() != null ? t.getThreadGroup().getName() : null;
        // JFR does not record daemon status on RecordedThread; virtual thread flag is recorded.
        int flags = t.isVirtual() ? 2 : 0;
        int id = writer.addThread(name == null ? "Unnamed Thread" : name, group,
                t.isVirtual() ? -1 : osId, 0, flags);
        threadIds.put(key, id);
        return id;
    }

    private int unknownThread() {
        if (unknownThreadId < 0) {
            unknownThreadId = writer.addThread("(thread not recorded by JFR)", null, -1, 0, 0);
        }
        return unknownThreadId;
    }

    private int internClass(RecordedClass c) {
        if (c == null) {
            return internNamedClass("UnknownClass", "");
        }
        String name = internalName(c.getName());
        int flags = 0;
        if (name.startsWith("[")) {
            flags |= 1;
            int dims = 0;
            while (dims < name.length() && name.charAt(dims) == '[') {
                dims++;
            }
            if (dims < name.length() && "BCDFIJSZ".indexOf(name.charAt(dims)) >= 0) {
                flags |= 4;
            }
        }
        RecordedClassLoader loader = c.getClassLoader();
        return internNamedClass(name, loader == null ? "" : nullToEmpty(loader.getName()), flags);
    }

    private int internNamedClass(String name, String loader) {
        return internNamedClass(name, loader, 0);
    }

    private int internNamedClass(String name, String loader, int flags) {
        // Include class loader name in the interning key to match SnapshotWriter and keep classes
        // with identical names from distinct class loaders separate.
        String key = name + '\0' + loader;
        Integer existing = classIds.get(key);
        if (existing != null) {
            return existing;
        }
        // JFR does not record instance shallow size or superclass IDs on RecordedClass.
        int id = writer.internClass(name, loader, 0, -1, flags);
        classIds.put(key, id);
        return id;
    }

    /** Converts {@code java.lang.String} or {@code [Ljava.lang.String;} to JVM internal slash notation. */
    static String internalName(String name) {
        if (name == null || name.isEmpty()) {
            return "UnknownClass";
        }
        return name.replace('.', '/');
    }

    /**
     * Interns a JFR stack trace into {@link SnapshotWriter}'s stack tree and returns the leaf node ID,
     * or -1 if the stack trace is absent or empty.
     *
     * <p>JFR orders frames top-of-stack first, so we iterate in reverse to build bottom-up from root.
     */
    private int internStack(RecordedStackTrace trace) {
        if (trace == null) {
            return -1;
        }
        List<RecordedFrame> frames = trace.getFrames();
        int depth = frames.size();
        if (depth == 0) {
            return -1;
        }
        if (trace.isTruncated()) {
            result.truncatedStacks++;
        }
        int node = -1;
        for (int i = depth - 1; i >= 0; i--) {
            RecordedFrame f = frames.get(i);
            node = writer.pushFrame(node, internMethod(f.getMethod()),
                    f.getLineNumber(), Math.max(0, f.getBytecodeIndex()));
        }
        return node;
    }

    /** Placeholder stack node attached to allocation/monitor events that carry no stack trace. */
    private int noStackNode() {
        if (noStackNodeId < 0) {
            int m = writer.internMethod("(stack trace not recorded by JFR)", "unknown", "()V", null, 0);
            noStackNodeId = writer.pushFrame(-1, m, -1, 0);
        }
        return noStackNodeId;
    }

    private int internMethod(RecordedMethod m) {
        if (m == null) {
            return internMethodByName("(unknown class)", "unknown", "()V", 0);
        }
        String className = m.getType() != null ? internalName(m.getType().getName()) : "(unknown class)";
        String name = m.getName() != null ? m.getName() : "unknown";
        String descriptor = m.getDescriptor() != null ? m.getDescriptor() : "";
        // Store only ACC_NATIVE on method flags; inlining is a per-frame property rather than a
        // per-method property and would split a single method across two IDs in Hot Spots.
        int flags = (m.getModifiers() & ACC_NATIVE) != 0 ? 1 : 0;
        return internMethodByName(className, name, descriptor, flags);
    }

    private int internMethodByName(String className, String name, String descriptor, int flags) {
        String key = className + ' ' + name + ' ' + descriptor + ' ' + flags;
        Integer existing = methodIds.get(key);
        if (existing != null) {
            return existing;
        }
        // JFR RecordedMethod does not provide source file names.
        int id = writer.internMethod(className, name, descriptor, null, flags);
        methodIds.put(key, id);
        return id;
    }

    private long timeOf(RecordedEvent e) {
        Instant t = e.getStartTime();
        long nanos = t.getEpochSecond() * 1_000_000_000L + t.getNano();
        if (nanos < originNanos) {
            originNanos = nanos;
        }
        if (nanos > lastNanos) {
            lastNanos = nanos;
        }
        return nanos;
    }

    // ---------------- Section Writing ----------------

    private void writeSections() throws IOException {
        writeCpuSamples();
        writeAllocSamples();
        writeThreadStates();
        writeMonitorEvents();
        writeGcEvents();
        writeTelemetry();
    }

    private void writeCpuSamples() throws IOException {
        int n = cpuTime.size();
        if (n == 0) {
            return;
        }
        int[] order = sortedOrder(cpuTime, n);
        try (SnapshotWriter.CpuSampleWriter out = writer.beginCpuSamples()) {
            for (int i = 0; i < n; i++) {
                int k = order[i];
                out.add(cpuTime.get(k) - originNanos, cpuThread.get(k), cpuStack.get(k),
                        cpuState.get(k), weightOf(cpuKind.get(k)));
            }
        }
    }

    private void writeAllocSamples() throws IOException {
        int n = allocTime.size();
        if (n == 0) {
            return;
        }
        // If both ObjectAllocationSample and legacy TLAB allocation events were enabled in the same
        // recording, keep only ObjectAllocationSample to avoid double-counting allocation volume.
        boolean hasSample = false;
        boolean hasTlab = false;
        for (int i = 0; i < n; i++) {
            if (allocScheme.get(i) == SCHEME_SAMPLE) {
                hasSample = true;
            } else {
                hasTlab = true;
            }
        }
        int keep = hasSample && hasTlab ? SCHEME_SAMPLE : -1;

        int[] order = sortedOrder(allocTime, n);
        try (SnapshotWriter.AllocSampleWriter out = writer.beginAllocSamples()) {
            for (int i = 0; i < n; i++) {
                int k = order[i];
                if (keep >= 0 && allocScheme.get(k) != keep) {
                    result.allocOverlapDropped++;
                    continue;
                }
                out.add(allocTime.get(k) - originNanos, allocThread.get(k), allocStack.get(k),
                        allocClass.get(k), allocSize.get(k), allocScale.get(k), allocFlags.get(k));
                result.allocSamples++;
                result.allocBytes += allocSize.get(k) * allocScale.get(k);
            }
        }
    }

    private void writeThreadStates() throws IOException {
        int n = stateTime.size();
        if (n == 0) {
            return;
        }
        int[] order = sortedOrder(stateTime, n);
        try (SnapshotWriter.ThreadStateWriter out = writer.beginThreadStates()) {
            for (int i = 0; i < n; i++) {
                int k = order[i];
                out.add(stateTime.get(k) - originNanos, stateThread.get(k), stateValue.get(k));
            }
        }
    }

    private void writeMonitorEvents() throws IOException {
        int n = monTime.size();
        if (n == 0) {
            return;
        }
        int[] order = sortedOrder(monTime, n);
        try (SnapshotWriter.MonitorEventWriter out = writer.beginMonitorEvents()) {
            for (int i = 0; i < n; i++) {
                int k = order[i];
                out.add(monTime.get(k) - originNanos, monType.get(k), monThread.get(k),
                        monOwner.get(k), monClass.get(k), monObject.get(k),
                        monDuration.get(k), monStack.get(k));
            }
        }
    }

    private void writeGcEvents() throws IOException {
        List<GcRecord> records = new ArrayList<>();
        for (GcRecord r : gcById.values()) {
            // Skip gcIds that had only GCHeapSummary without a GarbageCollection pause event.
            if (r.hasCollection) {
                records.add(r);
            }
        }
        if (records.isEmpty()) {
            return;
        }
        records.sort(Comparator.comparingLong(r -> r.timeNanos));
        try (SnapshotWriter.GcEventWriter out = writer.beginGcEvents()) {
            for (GcRecord r : records) {
                // Emit heapBefore/heapAfter only when both endpoints are present so reclaimed-bytes
                // deltas are never skewed by a recording boundary landing mid-GC.
                boolean paired = r.heapBefore >= 0 && r.heapAfter >= 0;
                if (!paired) {
                    result.gcWithoutHeapUsage++;
                }
                out.add(r.timeNanos - originNanos, r.durationNanos, r.collector, r.cause,
                        paired ? r.heapBefore : 0, paired ? r.heapAfter : 0, fullFlag(r));
                result.gcEvents++;
            }
        }
    }

    /**
     * Determines whether {@code r} should carry the full-GC flag.
     *
     * <p>Uses {@code jdk.YoungGarbageCollection} tags emitted by generational collectors. If no
     * {@code YoungGarbageCollection} events appear anywhere in the recording (e.g. ZGC, Shenandoah,
     * or custom {@code .jfc} profiles), returns 0 rather than mislabeling every collection as full.
     */
    private int fullFlag(GcRecord r) {
        if (youngGcIds.isEmpty()) {
            return 0;
        }
        return youngGcIds.contains(r.gcId) ? 0 : 1;
    }

    private void writeTelemetry() throws IOException {
        if (telemetryTime.isEmpty()) {
            return;
        }
        try (SnapshotWriter.TelemetryWriter out = writer.beginTelemetry()) {
            for (Map.Entry<Integer, LongArray> entry : telemetryTime.entrySet()) {
                int channel = entry.getKey();
                LongArray times = entry.getValue();
                LongArray values = telemetryValue.get(channel);
                int n = times.size();
                int[] order = sortedOrder(times, n);
                for (int i = 0; i < n; i++) {
                    int k = order[i];
                    out.add(channel, times.get(k) - originNanos, values.get(k));
                }
            }
        }
    }

    private void writeMeta() {
        meta.put("import.source", "jfr");
        meta.put("import.file", source.getFileName().toString());
        meta.put("import.eventsRead", Long.toString(result.eventsRead));
        meta.put("import.eventsImported", Long.toString(result.eventsImported));
        meta.put("import.eventsDropped", Long.toString(result.eventsDropped));
        meta.put("import.cpuSamplesWithoutStack", Long.toString(result.cpuSamplesWithoutStack));
        meta.put("import.allocSamplesWithoutStack", Long.toString(result.allocSamplesWithoutStack));
        meta.put("import.truncatedStacks", Long.toString(result.truncatedStacks));
        meta.put("sampling.intervalNanos", Long.toString(result.samplePeriodNanos));
        meta.put("sampling.safepointBias", "possible");
        meta.put("recording.durationNanos", Long.toString(result.recordingNanos));
        // Populate GC metadata counters consumed by GC telemetry views.
        meta.put("gc.named", Long.toString(result.gcEvents));
        meta.put("gc.detailUnmatched", Long.toString(result.gcWithoutHeapUsage));
        meta.put("sampler.kind", "JFR import (jdk.ExecutionSample, period "
                + humanPeriod(result.samplePeriodNanos) + ")");
        // JFR thread blocking/I/O events are filtered by duration thresholds (typically 10-20 ms),
        // so mark the reconstructed thread state timeline as partial coverage.
        meta.put("threadStates.coverage", "partial");
        meta.put("threadStates.note",
                "Inferred from thresholded JFR park, sleep, monitor, wait, socket, and file events; not a full timeline");
        if (originNanos > 0 && originNanos != Long.MAX_VALUE) {
            writer.setCreatedAtMillis(originNanos / 1_000_000L);
        }
        writer.setBaseNanos(0);
        writer.putMeta(meta);
    }

    private void finishTypeReport() {
        for (Map.Entry<String, Long> e : typeCounts.entrySet()) {
            Destination dest = HANDLED.get(e.getKey());
            TypeCount tc = new TypeCount(e.getKey(), e.getValue(), dest);
            if (dest == null) {
                result.droppedTypes.add(tc);
            } else {
                result.importedTypes.add(tc);
            }
        }
        Comparator<TypeCount> byCount = Comparator
                .comparingLong(TypeCount::count).reversed()
                .thenComparing(TypeCount::name);
        result.importedTypes.sort(byCount);
        result.droppedTypes.sort(byCount);
    }

    /**
     * Formats a sampling period in nanoseconds as a human-readable unit string without truncating
     * sub-millisecond periods to {@code 0 ms}.
     */
    public static String humanPeriod(long nanos) {
        if (nanos >= 1_000_000 && nanos % 1_000_000 == 0) {
            return nanos / 1_000_000 + " ms";
        }
        if (nanos >= 1_000_000) {
            return String.format("%.2f ms", nanos / 1e6);
        }
        if (nanos >= 1_000) {
            return String.format("%.3g us", nanos / 1e3);
        }
        return nanos + " ns";
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    /** Collapses multi-line strings onto a single line for single-row metadata display. */
    private static String oneLine(String s) {
        return s == null ? "" : s.replace('\n', ' ').replace('\r', ' ').trim();
    }

    /**
     * Computes a stable timestamp-sorted index permutation over {@code keys[0..n)} without mutating
     * the input array or boxing millions of {@code Integer} objects.
     */
    static int[] sortedOrder(LongArray keys, int n) {
        int[] a = new int[n];
        for (int i = 0; i < n; i++) {
            a[i] = i;
        }
        if (n < 2) {
            return a;
        }
        int[] buf = new int[n];
        for (int width = 1; width < n; width <<= 1) {
            for (int lo = 0; lo < n; lo += width << 1) {
                int mid = Math.min(lo + width, n);
                int hi = Math.min(lo + (width << 1), n);
                int i = lo;
                int j = mid;
                int k = lo;
                while (i < mid && j < hi) {
                    buf[k++] = keys.get(a[j]) < keys.get(a[i]) ? a[j++] : a[i++];
                }
                while (i < mid) {
                    buf[k++] = a[i++];
                }
                while (j < hi) {
                    buf[k++] = a[j++];
                }
            }
            System.arraycopy(buf, 0, a, 0, n);
        }
        return a;
    }
}
