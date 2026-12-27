package io.vlinx.profiler.cli;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.SnapshotMeta;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.ThreadTable;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Exports CPU samples from a snapshot as an OpenTelemetry profiles signal.
 *
 * <p>OTLP is OpenTelemetry's wire protocol, accepted by backends such as Grafana and Pyroscope.
 * Profiles is the fourth OTLP signal alongside traces, metrics, and logs, designed specifically
 * for continuous and snapshot profiling data.
 *
 * <h2>Target Specification Versions</h2>
 * <ul>
 *   <li>Message definitions: {@code opentelemetry-proto} tag <b>v1.11.0</b>,
 *       {@code opentelemetry/proto/profiles/v1development/profiles.proto}
 *       (https://github.com/open-telemetry/opentelemetry-proto/blob/v1.11.0/opentelemetry/proto/profiles/v1development/profiles.proto).</li>
 *   <li>Data model specification: {@code opentelemetry-specification} tag <b>v1.60.0</b>,
 *       {@code specification/profiles/data-format.md} (status: Alpha).</li>
 *   <li>Semantic conventions: {@code semantic-conventions} tag <b>v1.44.0</b>,
 *       {@code docs/general/profiles.md} and {@code docs/registry/attributes/thread.md}.</li>
 * </ul>
 *
 * <p><b>The {@code v1development} package path indicates that this signal is not yet stable</b>:
 * field names and numbers may still change. Exported payloads are intended for ingestion by
 * compatible consumers rather than long-term archival storage.
 *
 * <h2>Dictionary Layout</h2>
 *
 * <p>Derived from pprof, OTLP profiles stores strings, functions, locations, stacks, and
 * attributes in shared lookup tables so repeated symbols are stored once and referenced by index.
 * Index 0 of every dictionary table must be that element type's zero value so index 0 represents
 * "absent" ({@code The element at index 0 MUST be the zero value for the dictionary's element type}).
 *
 * <p>Tables populated by this exporter:
 * <ul>
 *   <li>{@code function_table} — methods appearing on sampled stacks. {@code name} uses the
 *       standard vlx display name ({@code com.example.Service.handle()}), {@code system_name}
 *       holds the internal JVM class/method name plus descriptor, and {@code filename} holds
 *       the source file name.</li>
 *   <li>{@code location_table} — distinct {@code (method, line)} pairs on stacks. Every location
 *       carries {@code profile.frame.type=jvm} per the semantic conventions for JVM frames.</li>
 *   <li>{@code stack_table} — distinct call stacks with {@code location_indices} ordered
 *       <b>leaf (top-of-stack) first</b> as required by {@code Stack.location_indices}.</li>
 *   <li>{@code attribute_table} — the frame-type attribute above plus {@code thread.name} for
 *       each named thread.</li>
 *   <li>{@code mapping_table}, {@code link_table} — contain only element 0 (see "Dropped Data").</li>
 * </ul>
 *
 * <h2>Dropped Data</h2>
 *
 * <p>Snapshot data with no faithful representation in OTLP profiles is omitted and itemized on
 * {@code stderr} rather than forced into semantically mismatched fields:
 * <ul>
 *   <li><b>Bytecode offset ({@code bci})</b> — {@code Location.address} represents a native
 *       instruction address within a {@code Mapping} load range, not a JVM bytecode offset.</li>
 *   <li><b>Thread state</b> — OTLP profiles has no thread-state field, and encoding it as a custom
 *       attribute would fragment identical stacks across states for consumers unaware of the key.</li>
 *   <li><b>Method native / synthetic / inlined flags</b> — no corresponding fields.</li>
 *   <li><b>Managed thread ID, OS thread ID, thread group, daemon and virtual flags</b> — semantic
 *       convention {@code thread.id} refers to {@code Thread.threadId()}, whereas snapshots store
 *       internal vlx thread indices and OS thread IDs; only {@code thread.name} is exported.</li>
 *   <li><b>Native library mappings</b> — {@code Mapping} requires properties such as a build ID
 *       ({@code specification/profiles/mappings.md}), which do not exist for Java method frames.</li>
 *   <li><b>Non-CPU snapshot sections</b> — heap, monitors, allocations, GC, telemetries, traces,
 *       and other sections are out of scope for this view.</li>
 * </ul>
 */
final class OtlpProfileExporter {

    /** Target .proto release reported on stderr so consumers can verify compatibility. */
    static final String PROTO_TAG = "opentelemetry-proto v1.11.0";
    /** Current package of the OTLP profiles signal; 'development' reflects its pre-stable status. */
    static final String PROTO_PACKAGE = "opentelemetry.proto.profiles.v1development";
    /** Fully qualified root message name for {@code protoc --decode}. */
    static final String ROOT_MESSAGE = PROTO_PACKAGE + ".ProfilesData";

    private OtlpProfileExporter() {
    }

    // ================= Field Numbers =================
    // Transcribed directly from profiles.proto v1.11.0. Verify against the upstream .proto before
    // changing any constant: wrong field numbers do not fail decoding—protoc silently skips them
    // as unknown fields, producing an apparently valid message with missing content.

    private static final int PROFILES_DATA_RESOURCE_PROFILES = 1;
    private static final int PROFILES_DATA_DICTIONARY = 2;

    private static final int DICT_MAPPING_TABLE = 1;
    private static final int DICT_LOCATION_TABLE = 2;
    private static final int DICT_FUNCTION_TABLE = 3;
    private static final int DICT_LINK_TABLE = 4;
    private static final int DICT_STRING_TABLE = 5;
    private static final int DICT_ATTRIBUTE_TABLE = 6;
    private static final int DICT_STACK_TABLE = 7;

    private static final int RESOURCE_PROFILES_RESOURCE = 1;
    private static final int RESOURCE_PROFILES_SCOPE_PROFILES = 2;

    private static final int SCOPE_PROFILES_SCOPE = 1;
    private static final int SCOPE_PROFILES_PROFILES = 2;

    private static final int PROFILE_SAMPLE_TYPE = 1;
    private static final int PROFILE_SAMPLES = 2;
    private static final int PROFILE_TIME_UNIX_NANO = 3;
    private static final int PROFILE_DURATION_NANO = 4;
    private static final int PROFILE_PERIOD_TYPE = 5;
    private static final int PROFILE_PERIOD = 6;

    private static final int VALUE_TYPE_TYPE_STRINDEX = 1;
    private static final int VALUE_TYPE_UNIT_STRINDEX = 2;

    private static final int SAMPLE_STACK_INDEX = 1;
    private static final int SAMPLE_ATTRIBUTE_INDICES = 2;
    private static final int SAMPLE_VALUES = 4;
    private static final int SAMPLE_TIMESTAMPS = 5;

    private static final int STACK_LOCATION_INDICES = 1;

    private static final int LOCATION_LINES = 3;
    private static final int LOCATION_ATTRIBUTE_INDICES = 4;

    private static final int LINE_FUNCTION_INDEX = 1;
    private static final int LINE_LINE = 2;

    private static final int FUNCTION_NAME_STRINDEX = 1;
    private static final int FUNCTION_SYSTEM_NAME_STRINDEX = 2;
    private static final int FUNCTION_FILENAME_STRINDEX = 3;

    private static final int KVU_KEY_STRINDEX = 1;
    private static final int KVU_VALUE = 2;

    private static final int LINK_TRACE_ID = 1;
    private static final int LINK_SPAN_ID = 2;

    private static final int RESOURCE_ATTRIBUTES = 1;

    private static final int KEY_VALUE_KEY = 1;
    private static final int KEY_VALUE_VALUE = 2;

    private static final int ANY_VALUE_STRING = 1;
    private static final int ANY_VALUE_INT = 3;

    private static final int SCOPE_NAME = 1;

    /** 16-byte trace_id and 8-byte span_id zero-filled in link_table[0]; see writeLinkTable. */
    private static final int TRACE_ID_BYTES = 16;
    private static final int SPAN_ID_BYTES = 8;

    // ================= Data Model =================

    /**
     * Entry in {@code attribute_table}: the key is a {@code string_table} index while the value
     * is stored inline as a plain {@code string_value}.
     *
     * <p>Although {@code AnyValue} defines {@code string_value_strindex} (field 8), it is marked
     * {@code Status: [Alpha]} and used exclusively by profiles, whereas standard {@code string_value}
     * (field 1) is universally supported by all {@code AnyValue} readers. Because attribute counts
     * are small, universal compatibility outweighs saving a few bytes.
     *
     * <p>Attribute values are therefore not interned into {@code string_table}, avoiding orphaned
     * dictionary entries ({@code There SHOULD NOT be orphaned (unreferenced) items}).
     */
    private record Attr(int keyStrindex, String value) {
    }

    /** Resource attribute with a literal key and either a string or integer value. */
    private record ResourceAttr(String key, String stringValue, long intValue, boolean isInt) {
        static ResourceAttr of(String key, String value) {
            return new ResourceAttr(key, value, 0, false);
        }

        static ResourceAttr of(String key, long value) {
            return new ResourceAttr(key, null, value, true);
        }
    }

    /** Aggregated OTLP Sample: unique (stack, attributes) pair with summed weight and all timestamps. */
    private static final class Sample {
        final int stackIndex;
        final int[] attributeIndices;
        long value;
        long[] timestamps = new long[4];
        int timestampCount;

        Sample(int stackIndex, int[] attributeIndices) {
            this.stackIndex = stackIndex;
            this.attributeIndices = attributeIndices;
        }

        void add(long weight, long unixNanos) {
            value += weight;
            if (timestampCount == timestamps.length) {
                timestamps = Arrays.copyOf(timestamps, timestamps.length * 2);
            }
            timestamps[timestampCount++] = unixNanos;
        }
    }

    /** Assembled profile model shared by both the binary protobuf and OTLP/JSON encoders. */
    static final class Model {
        final List<String> strings = new ArrayList<>();
        private final Map<String, Integer> stringIndex = new HashMap<>();
        /** Element 0 is null, representing the spec-mandated zero-value Function{}. */
        final List<int[]> functions = new ArrayList<>();
        /** Element 0 is null. Each non-null entry is {functionIndex, line, attributeIndex}. */
        final List<int[]> locations = new ArrayList<>();
        /** Element 0 is null. Each non-null entry is an array of location indices, leaf first. */
        final List<int[]> stacks = new ArrayList<>();
        /** Element 0 is null, representing the zero-value KeyValueAndUnit{}. */
        final List<Attr> attributes = new ArrayList<>();
        final List<Sample> samples = new ArrayList<>();
        final List<ResourceAttr> resourceAttrs = new ArrayList<>();

        String scopeName = "";
        /** Placeholder function index used if a stack references an unknown method ID (-1 if unused). */
        int unknownFunction = -1;
        int sampleTypeStrindex;
        int sampleUnitStrindex;
        int periodTypeStrindex;
        int periodUnitStrindex;
        long period;
        long timeUnixNano;
        long durationNano;

        Model() {
            strings.add("");
            stringIndex.put("", 0);
            functions.add(null);
            locations.add(null);
            stacks.add(null);
            attributes.add(null);
        }

        int intern(String s) {
            if (s == null || s.isEmpty()) {
                return 0;
            }
            Integer at = stringIndex.get(s);
            if (at != null) {
                return at;
            }
            int index = strings.size();
            strings.add(s);
            stringIndex.put(s, index);
            return index;
        }

        long totalValue() {
            long sum = 0;
            for (Sample s : samples) {
                sum += s.value;
            }
            return sum;
        }

        int sampleCount() {
            int n = 0;
            for (Sample s : samples) {
                n += s.timestampCount;
            }
            return n;
        }
    }

    /** Tracks omitted or estimated items during model construction for itemized reporting on stderr. */
    static final class Notes {
        long framesWithBci;
        long samplesWithoutStack;
        long methodsWithFlags;
        int threadCount;
        int threadsWithoutName;
        final Map<String, Long> samplesByThreadState = new LinkedHashMap<>();
        final List<String> otherSections = new ArrayList<>();
        boolean startTimeExact;
        boolean periodKnown;
    }

    // ================= Model Construction =================

    /**
     * Builds an OTLP profiles model from a snapshot.
     *
     * @return the populated model, or {@code null} if the snapshot has no usable CPU samples
     */
    static Model build(SnapshotReader reader, Notes notes) {
        CpuSampleCursor cpu = reader.cpuSamples();
        StackTree stacks = reader.stacks();
        MethodTable methods = reader.methods();
        ThreadTable threads = reader.threads();
        SnapshotMeta meta = reader.meta();

        Model model = new Model();
        notes.threadCount = threads.size();
        collectOtherSections(reader, notes.otherSections);

        // Time base: snapshot event timestamps are nanosecond offsets relative to recording start,
        // whereas OTLP expects UNIX epoch nanoseconds. The native agent captures base_nanos_ and
        // start_wall_millis_ together in profiler.cpp, so when recording.startMillis is present
        // the conversion is exact up to millisecond rounding.
        long startMillis = meta.getLong("recording.startMillis", 0);
        notes.startTimeExact = startMillis > 0;
        if (startMillis <= 0) {
            // Fall back to (snapshot creation time - duration) when missing (e.g. converted JFRs)
            // and note the estimate on stderr.
            long durationMillis = meta.durationNanos() / 1_000_000L;
            startMillis = Math.max(0, meta.createdAtMillis() - durationMillis);
        }
        long startUnixNanos = startMillis * 1_000_000L;

        long samplingInterval = meta.samplingIntervalNanos();
        notes.periodKnown = samplingInterval > 0;

        model.scopeName = "io.vlinx.profiler";
        model.sampleTypeStrindex = model.intern("cpu");
        model.sampleUnitStrindex = model.intern("nanoseconds");
        model.periodTypeStrindex = model.sampleTypeStrindex;
        model.periodUnitStrindex = model.sampleUnitStrindex;
        model.period = samplingInterval;
        model.timeUnixNano = startUnixNanos;

        buildResourceAttrs(meta, model);

        // Frame type attribute: semantic-conventions v1.44.0 docs/general/profiles.md defines "jvm".
        int frameTypeAttr = addAttr(model, "profile.frame.type", "jvm");
        int[] frameAttrs = {frameTypeAttr};

        // One thread.name attribute per named thread. Skip empty names rather than claiming the
        // thread is literally named "".
        int[] threadAttrOfThread = new int[Math.max(1, threads.size())];
        Arrays.fill(threadAttrOfThread, -1);
        for (int t = 0; t < threads.size(); t++) {
            String name = threads.name(t);
            if (name == null || name.isEmpty()) {
                notes.threadsWithoutName++;
                continue;
            }
            threadAttrOfThread[t] = addAttr(model, "thread.name", name);
        }

        // Location table: deduplicated by (method, line), following pprof semantics.
        Map<Long, Integer> locationOf = new HashMap<>();
        int[] functionOfMethod = new int[Math.max(1, methods.size())];
        Arrays.fill(functionOfMethod, -1);

        // Stack table: deduplicated by snapshot stackId (StackTree already interns identical paths).
        Map<Integer, Integer> stackOf = new HashMap<>();

        int maxDepth = Math.max(1, stacks.maxDepth());
        int[] nodes = new int[maxDepth];
        int[] locationBuf = new int[maxDepth];

        // Group samples by (stack, thread). In OTLP profiles, a Sample's identity is defined by
        // stack_index, attributes, and link; weights and timestamps accumulate per observation.
        Map<Long, Sample> grouped = new LinkedHashMap<>();

        int n = cpu.size();
        for (int i = 0; i < n; i++) {
            int stackId = cpu.stackIdAt(i);
            int depth = stacks.walkNodesInto(stackId, nodes);
            if (depth <= 0) {
                notes.samplesWithoutStack++;
                continue;
            }
            if (depth > nodes.length) {
                depth = nodes.length;
            }
            int threadId = cpu.threadIdAt(i);
            notes.samplesByThreadState.merge(stateName(cpu.threadStateAt(i)), 1L, Long::sum);

            Integer stackIndex = stackOf.get(stackId);
            if (stackIndex == null) {
                for (int f = 0; f < depth; f++) {
                    int node = nodes[f];
                    int method = stacks.methodOf(node);
                    int line = Math.max(0, stacks.lineOf(node));
                    if (stacks.bciOf(node) >= 0) {
                        notes.framesWithBci++;
                    }
                    locationBuf[f] = locationIndex(model, methods, functionOfMethod,
                            locationOf, frameAttrs, method, line);
                }
                stackIndex = model.stacks.size();
                model.stacks.add(Arrays.copyOf(locationBuf, depth));
                stackOf.put(stackId, stackIndex);
            }

            int threadAttr = threadId >= 0 && threadId < threadAttrOfThread.length
                    ? threadAttrOfThread[threadId] : -1;
            long key = ((long) stackIndex << 32) | (threadAttr & 0xFFFFFFFFL);
            Sample sample = grouped.get(key);
            if (sample == null) {
                sample = new Sample(stackIndex, threadAttr < 0 ? new int[0] : new int[]{threadAttr});
                grouped.put(key, sample);
            }
            sample.add(cpu.weightAt(i), startUnixNanos + cpu.timeAt(i));
        }

        for (int m = 0; m < methods.size(); m++) {
            if (functionOfMethod[m] >= 0 && methods.flags(m) != 0) {
                notes.methodsWithFlags++;
            }
        }

        if (grouped.isEmpty()) {
            return null;
        }

        // Sort deterministically so repeated exports of the same snapshot are byte-identical
        // for diff-based CI checks (same rationale as folded flame graph export).
        List<Sample> sorted = new ArrayList<>(grouped.values());
        sorted.sort((a, b) -> {
            int cmp = Integer.compare(a.stackIndex, b.stackIndex);
            if (cmp != 0) {
                return cmp;
            }
            int ka = a.attributeIndices.length == 0 ? -1 : a.attributeIndices[0];
            int kb = b.attributeIndices.length == 0 ? -1 : b.attributeIndices[0];
            return Integer.compare(ka, kb);
        });
        model.samples.addAll(sorted);

        long duration = meta.durationNanos();
        if (duration <= 0) {
            // Fall back to the observed sample span when metadata lacks recording duration;
            // Profile.duration_nano is informational and does not affect sample weight semantics.
            long min = Long.MAX_VALUE;
            long max = Long.MIN_VALUE;
            for (int i = 0; i < n; i++) {
                long t = cpu.timeAt(i);
                min = Math.min(min, t);
                max = Math.max(max, t);
            }
            duration = max > min ? max - min : 0;
        }
        model.durationNano = duration;
        return model;
    }

    /** Looks up or interns a (method, line) entry in {@code location_table}. */
    private static int locationIndex(Model model, MethodTable methods, int[] functionOfMethod,
                                     Map<Long, Integer> locationOf, int[] frameAttrs,
                                     int method, int line) {
        long key = ((long) method << 32) | (line & 0xFFFFFFFFL);
        Integer at = locationOf.get(key);
        if (at != null) {
            return at;
        }
        int function = functionIndex(model, methods, functionOfMethod, method);
        int index = model.locations.size();
        // Every location currently shares the single JVM frame-type attribute from frameAttrs[0].
        model.locations.add(new int[]{function, line, frameAttrs[0]});
        locationOf.put(key, index);
        return index;
    }

    /** Looks up or interns a method entry in {@code function_table}. */
    private static int functionIndex(Model model, MethodTable methods, int[] functionOfMethod,
                                     int method) {
        if (method < 0 || method >= functionOfMethod.length) {
            // Corrupted stack referencing an out-of-range method ID: use an explicit placeholder
            // function rather than silently emitting index 0 (which means "absent" in OTLP).
            if (model.unknownFunction < 0) {
                model.unknownFunction = model.functions.size();
                model.functions.add(new int[]{model.intern("(unknown method id)"), 0, 0});
            }
            return model.unknownFunction;
        }
        if (functionOfMethod[method] >= 0) {
            return functionOfMethod[method];
        }
        int name = model.intern(methods.displayName(method));
        // system_name holds the runtime-level identifier (analogous to mangled C++ symbols):
        // internal JVM class name + method name + descriptor, uniquely identifying an overload.
        String systemName = methods.className(method) + "." + methods.methodName(method)
                + nullToEmpty(methods.signature(method));
        int system = model.intern(systemName);
        int file = model.intern(methods.sourceFile(method));
        int index = model.functions.size();
        model.functions.add(new int[]{name, system, file});
        functionOfMethod[method] = index;
        return index;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static int addAttr(Model model, String key, String value) {
        int index = model.attributes.size();
        model.attributes.add(new Attr(model.intern(key), value));
        return index;
    }

    private static void buildResourceAttrs(SnapshotMeta meta, Model model) {
        // Use the main class as service.name. process.name comes from sun.java.command
        // ("MainClass arg1 arg2"), so take only the first token to exclude CLI arguments.
        String command = meta.processName();
        String service = "";
        if (command != null && !command.isBlank()) {
            int space = command.indexOf(' ');
            service = space > 0 ? command.substring(0, space) : command.trim();
        }
        if (service.isEmpty()) {
            // Per semantic-conventions v1.44.0 docs/registry/attributes/service.md, fall back
            // to unknown_service:<executable> when no service name is available.
            service = "unknown_service:java";
        }
        model.resourceAttrs.add(ResourceAttr.of("service.name", service));
        long pid = meta.pid();
        if (pid >= 0) {
            model.resourceAttrs.add(ResourceAttr.of("process.pid", pid));
        }
        String jvm = meta.jvmVersion();
        if (jvm != null && !jvm.isEmpty()) {
            model.resourceAttrs.add(ResourceAttr.of("process.runtime.version", jvm));
        }
        model.resourceAttrs.add(ResourceAttr.of("telemetry.sdk.name", "vlx-profiler"));
        model.resourceAttrs.add(ResourceAttr.of("telemetry.sdk.language", "java"));
    }

    private static String stateName(int state) {
        return VlxFormat.threadStateName(state);
    }

    /** Collects non-CPU sections present in the snapshot so stderr explicitly notes their omission. */
    private static void collectOtherSections(SnapshotReader reader, List<String> out) {
        addSection(reader, out, VlxFormat.SECTION_HEAP_OBJECTS, "heap objects");
        addSection(reader, out, VlxFormat.SECTION_ALLOC_SAMPLES, "allocation samples");
        addSection(reader, out, VlxFormat.SECTION_MONITOR_EVENTS, "monitor events");
        addSection(reader, out, VlxFormat.SECTION_GC_EVENTS, "GC events");
        addSection(reader, out, VlxFormat.SECTION_TELEMETRY, "telemetries");
        addSection(reader, out, VlxFormat.SECTION_PROBE_EVENTS, "probe events");
        addSection(reader, out, VlxFormat.SECTION_TRACE_SPANS, "trace spans");
        addSection(reader, out, VlxFormat.SECTION_THREAD_DUMPS, "thread dumps");
        addSection(reader, out, VlxFormat.SECTION_EXCEPTIONS, "exceptions");
        addSection(reader, out, VlxFormat.SECTION_INSTRUMENT_CALLS, "instrumented calls");
    }

    private static void addSection(SnapshotReader reader, List<String> out, int section, String label) {
        if (reader.hasSection(section)) {
            out.add(label);
        }
    }

    // ================= Protobuf Binary Encoding =================

    /** Encodes the model into OTLP binary protobuf format ({@code ProfilesData}). */
    static byte[] toProtobuf(Model model) {
        ProtoWriter w = new ProtoWriter(1 << 16);

        int rp = w.beginMessage(PROFILES_DATA_RESOURCE_PROFILES);
        writeResource(w, model);
        int sp = w.beginMessage(RESOURCE_PROFILES_SCOPE_PROFILES);
        int scope = w.beginMessage(SCOPE_PROFILES_SCOPE);
        w.string(SCOPE_NAME, model.scopeName);
        w.endMessage(scope);
        int profile = w.beginMessage(SCOPE_PROFILES_PROFILES);
        writeProfile(w, model);
        w.endMessage(profile);
        w.endMessage(sp);
        w.endMessage(rp);

        int dict = w.beginMessage(PROFILES_DATA_DICTIONARY);
        writeDictionary(w, model);
        w.endMessage(dict);
        return w.toByteArray();
    }

    private static void writeResource(ProtoWriter w, Model model) {
        int res = w.beginMessage(RESOURCE_PROFILES_RESOURCE);
        for (ResourceAttr attr : model.resourceAttrs) {
            int kv = w.beginMessage(RESOURCE_ATTRIBUTES);
            w.string(KEY_VALUE_KEY, attr.key());
            int value = w.beginMessage(KEY_VALUE_VALUE);
            if (attr.isInt()) {
                w.varint(ANY_VALUE_INT, attr.intValue());
            } else {
                w.string(ANY_VALUE_STRING, attr.stringValue());
            }
            w.endMessage(value);
            w.endMessage(kv);
        }
        w.endMessage(res);
    }

    private static void writeProfile(ProtoWriter w, Model model) {
        int st = w.beginMessage(PROFILE_SAMPLE_TYPE);
        w.varint(VALUE_TYPE_TYPE_STRINDEX, model.sampleTypeStrindex);
        w.varint(VALUE_TYPE_UNIT_STRINDEX, model.sampleUnitStrindex);
        w.endMessage(st);

        long[] one = new long[1];
        for (Sample s : model.samples) {
            int mark = w.beginMessage(PROFILE_SAMPLES);
            w.varint(SAMPLE_STACK_INDEX, s.stackIndex);
            w.packedVarint(SAMPLE_ATTRIBUTE_INDICES, s.attributeIndices, s.attributeIndices.length);
            one[0] = s.value;
            w.packedVarint(SAMPLE_VALUES, one, 1);
            w.packedFixed64(SAMPLE_TIMESTAMPS, s.timestamps, s.timestampCount);
            w.endMessage(mark);
        }

        w.fixed64(PROFILE_TIME_UNIX_NANO, model.timeUnixNano);
        w.varint(PROFILE_DURATION_NANO, model.durationNano);
        int pt = w.beginMessage(PROFILE_PERIOD_TYPE);
        w.varint(VALUE_TYPE_TYPE_STRINDEX, model.periodTypeStrindex);
        w.varint(VALUE_TYPE_UNIT_STRINDEX, model.periodUnitStrindex);
        w.endMessage(pt);
        w.varint(PROFILE_PERIOD, model.period);
    }

    private static void writeDictionary(ProtoWriter w, Model model) {
        // mapping_table contains only the zero element at index 0. Java method frames have
        // neither load addresses nor build IDs, while specification/profiles/mappings.md
        // requires at least one build ID attribute per Mapping.
        w.endMessage(w.beginMessage(DICT_MAPPING_TABLE));

        int[] oneIndex = new int[1];
        for (int[] loc : model.locations) {
            int mark = w.beginMessage(DICT_LOCATION_TABLE);
            if (loc != null) {
                int line = w.beginMessage(LOCATION_LINES);
                w.varint(LINE_FUNCTION_INDEX, loc[0]);
                w.varint(LINE_LINE, loc[1]);
                w.endMessage(line);
                oneIndex[0] = loc[2];
                w.packedVarint(LOCATION_ATTRIBUTE_INDICES, oneIndex, 1);
            }
            w.endMessage(mark);
        }

        for (int[] fn : model.functions) {
            int mark = w.beginMessage(DICT_FUNCTION_TABLE);
            if (fn != null) {
                w.varint(FUNCTION_NAME_STRINDEX, fn[0]);
                w.varint(FUNCTION_SYSTEM_NAME_STRINDEX, fn[1]);
                w.varint(FUNCTION_FILENAME_STRINDEX, fn[2]);
            }
            w.endMessage(mark);
        }

        writeLinkTable(w);

        for (String s : model.strings) {
            // Element 0 is "", which string() normally omits as a proto3 default. Write an
            // explicit zero-length entry here so string_table indices are not shifted by one.
            if (s.isEmpty()) {
                w.zeroBytes(DICT_STRING_TABLE, 0);
            } else {
                w.string(DICT_STRING_TABLE, s);
            }
        }

        for (Attr a : model.attributes) {
            int mark = w.beginMessage(DICT_ATTRIBUTE_TABLE);
            if (a != null) {
                w.varint(KVU_KEY_STRINDEX, a.keyStrindex());
                int value = w.beginMessage(KVU_VALUE);
                w.string(ANY_VALUE_STRING, a.value());
                w.endMessage(value);
            }
            w.endMessage(mark);
        }

        for (int[] st : model.stacks) {
            int mark = w.beginMessage(DICT_STACK_TABLE);
            if (st != null) {
                w.packedVarint(STACK_LOCATION_INDICES, st, st.length);
            }
            w.endMessage(mark);
        }
    }

    /**
     * Writes element 0 of {@code link_table}.
     *
     * <p>Follows the {@code profiles.proto} comment on {@code link_table}: zero-filled 16-byte
     * {@code trace_id} and 8-byte {@code span_id} are safer than empty byte strings for readers
     * that strictly validate 16/8-byte lengths.
     */
    private static void writeLinkTable(ProtoWriter w) {
        int mark = w.beginMessage(DICT_LINK_TABLE);
        w.zeroBytes(LINK_TRACE_ID, TRACE_ID_BYTES);
        w.zeroBytes(LINK_SPAN_ID, SPAN_ID_BYTES);
        w.endMessage(mark);
    }

    // ================= OTLP/JSON Encoding =================

    /**
     * Encodes the model as OTLP/JSON.
     *
     * <p>Follows the "JSON Protobuf Encoding" rules in {@code opentelemetry-proto/docs/specification.md}:
     * field names use lowerCamelCase; 64-bit integers are decimal strings; {@code traceId} and
     * {@code spanId} are lowercase hex strings (not standard protobuf-JSON base64). Default scalar
     * values (0 and empty string) are omitted, matching the binary encoding.
     */
    static byte[] toJson(Model model) {
        StringBuilder sb = new StringBuilder(1 << 16);
        sb.append("{\"resourceProfiles\":[{\"resource\":{\"attributes\":[");
        for (int i = 0; i < model.resourceAttrs.size(); i++) {
            ResourceAttr a = model.resourceAttrs.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"key\":");
            jsonString(sb, a.key());
            sb.append(",\"value\":{");
            if (a.isInt()) {
                sb.append("\"intValue\":\"").append(a.intValue()).append('"');
            } else {
                sb.append("\"stringValue\":");
                jsonString(sb, a.stringValue());
            }
            sb.append("}}");
        }
        sb.append("]},\"scopeProfiles\":[{\"scope\":{\"name\":");
        jsonString(sb, model.scopeName);
        sb.append("},\"profiles\":[{");

        sb.append("\"sampleType\":");
        jsonValueType(sb, model.sampleTypeStrindex, model.sampleUnitStrindex);
        sb.append(",\"samples\":[");
        for (int i = 0; i < model.samples.size(); i++) {
            Sample s = model.samples.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append('{');
            boolean first = true;
            if (s.stackIndex != 0) {
                sb.append("\"stackIndex\":").append(s.stackIndex);
                first = false;
            }
            if (s.attributeIndices.length > 0) {
                if (!first) {
                    sb.append(',');
                }
                sb.append("\"attributeIndices\":[");
                for (int k = 0; k < s.attributeIndices.length; k++) {
                    if (k > 0) {
                        sb.append(',');
                    }
                    sb.append(s.attributeIndices[k]);
                }
                sb.append(']');
                first = false;
            }
            if (!first) {
                sb.append(',');
            }
            sb.append("\"values\":[\"").append(s.value).append("\"]");
            if (s.timestampCount > 0) {
                sb.append(",\"timestampsUnixNano\":[");
                for (int k = 0; k < s.timestampCount; k++) {
                    if (k > 0) {
                        sb.append(',');
                    }
                    sb.append('"').append(s.timestamps[k]).append('"');
                }
                sb.append(']');
            }
            sb.append('}');
        }
        sb.append(']');
        if (model.timeUnixNano != 0) {
            sb.append(",\"timeUnixNano\":\"").append(model.timeUnixNano).append('"');
        }
        if (model.durationNano != 0) {
            sb.append(",\"durationNano\":\"").append(model.durationNano).append('"');
        }
        sb.append(",\"periodType\":");
        jsonValueType(sb, model.periodTypeStrindex, model.periodUnitStrindex);
        if (model.period != 0) {
            sb.append(",\"period\":\"").append(model.period).append('"');
        }
        sb.append("}]}]}],\"dictionary\":{");

        sb.append("\"mappingTable\":[{}]");

        sb.append(",\"locationTable\":[");
        for (int i = 0; i < model.locations.size(); i++) {
            int[] loc = model.locations.get(i);
            if (i > 0) {
                sb.append(',');
            }
            if (loc == null) {
                sb.append("{}");
                continue;
            }
            sb.append("{\"lines\":[{");
            sb.append("\"functionIndex\":").append(loc[0]);
            if (loc[1] != 0) {
                sb.append(",\"line\":\"").append(loc[1]).append('"');
            }
            sb.append("}],\"attributeIndices\":[").append(loc[2]).append("]}");
        }
        sb.append(']');

        sb.append(",\"functionTable\":[");
        for (int i = 0; i < model.functions.size(); i++) {
            int[] fn = model.functions.get(i);
            if (i > 0) {
                sb.append(',');
            }
            if (fn == null) {
                sb.append("{}");
                continue;
            }
            sb.append('{');
            boolean first = true;
            first = jsonIntField(sb, "nameStrindex", fn[0], first);
            first = jsonIntField(sb, "systemNameStrindex", fn[1], first);
            jsonIntField(sb, "filenameStrindex", fn[2], first);
            sb.append('}');
        }
        sb.append(']');

        // Trace and span IDs in OTLP/JSON are hex strings of 32 and 16 characters respectively.
        sb.append(",\"linkTable\":[{\"traceId\":\"").append("0".repeat(TRACE_ID_BYTES * 2))
                .append("\",\"spanId\":\"").append("0".repeat(SPAN_ID_BYTES * 2)).append("\"}]");

        sb.append(",\"stringTable\":[");
        for (int i = 0; i < model.strings.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            jsonString(sb, model.strings.get(i));
        }
        sb.append(']');

        sb.append(",\"attributeTable\":[");
        for (int i = 0; i < model.attributes.size(); i++) {
            Attr a = model.attributes.get(i);
            if (i > 0) {
                sb.append(',');
            }
            if (a == null) {
                sb.append("{}");
                continue;
            }
            sb.append("{\"keyStrindex\":").append(a.keyStrindex())
                    .append(",\"value\":{\"stringValue\":");
            jsonString(sb, a.value());
            sb.append("}}");
        }
        sb.append(']');

        sb.append(",\"stackTable\":[");
        for (int i = 0; i < model.stacks.size(); i++) {
            int[] st = model.stacks.get(i);
            if (i > 0) {
                sb.append(',');
            }
            if (st == null) {
                sb.append("{}");
                continue;
            }
            sb.append("{\"locationIndices\":[");
            for (int k = 0; k < st.length; k++) {
                if (k > 0) {
                    sb.append(',');
                }
                sb.append(st[k]);
            }
            sb.append("]}");
        }
        sb.append(']');

        sb.append("}}");
        sb.append('\n');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static boolean jsonIntField(StringBuilder sb, String name, int value, boolean first) {
        if (value == 0) {
            return first;
        }
        if (!first) {
            sb.append(',');
        }
        sb.append('"').append(name).append("\":").append(value);
        return false;
    }

    private static void jsonValueType(StringBuilder sb, int type, int unit) {
        sb.append('{');
        boolean first = true;
        first = jsonIntField(sb, "typeStrindex", type, first);
        jsonIntField(sb, "unitStrindex", unit, first);
        sb.append('}');
    }

    private static void jsonString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ================= Export Summary Report =================

    /**
     * Writes export counts, dropped items, and any estimated metadata to {@code stderr}.
     *
     * <p>Follows the {@code export} command convention: machine-readable output goes to
     * {@code stdout}, while human-readable diagnostics go to {@code stderr}.
     */
    static void report(Model model, Notes notes, PrintStream err) {
        err.printf("OTLP profiles export: %d CPU samples merged into %d Sample entries; "
                        + "%d functions, %d locations, %d stacks, %d strings%n",
                model.sampleCount(), model.samples.size(),
                model.functions.size() - 1, model.locations.size() - 1,
                model.stacks.size() - 1, model.strings.size() - 1);
        err.printf("Total sample weight: %,d ns; sample type: cpu/nanoseconds%n", model.totalValue());
        err.printf("Target specification: %s, package %s. The 'development' package segment "
                + "indicates that this signal is still evolving and fields may change%n",
                PROTO_TAG, PROTO_PACKAGE);

        // Itemize omitted fields rather than reporting a single aggregate count so users can
        // tell exactly which dimensions are absent (matching vlx convert's JFR drop report).
        err.println("Unmappable data dropped (not forced into mismatched fields):");
        err.printf("  Bytecode offset (bci): %s%n",
                notes.framesWithBci > 0
                        ? String.format("present on %,d stack frames. OTLP Location.address stores "
                                + "native instruction addresses, not bytecode offsets within a method",
                                notes.framesWithBci)
                        : "no bci on stack frames in this snapshot");
        StringBuilder states = new StringBuilder();
        for (Map.Entry<String, Long> e : notes.samplesByThreadState.entrySet()) {
            if (states.length() > 0) {
                states.append(", ");
            }
            states.append(e.getKey()).append(' ').append(String.format("%,d", e.getValue())).append(" samples");
        }
        err.printf("  Thread state: %s. OTLP profiles has no thread state field%n",
                states.length() > 0 ? states : "no samples in this snapshot");
        err.printf("  Method native/synthetic/inlined flags: present on %,d methods%n", notes.methodsWithFlags);
        err.printf("  Other thread identifiers: only thread.name was exported for %d threads. "
                + "Semantic convention thread.id refers to managed Thread.threadId(), whereas "
                + "the snapshot stores vlx thread indices and OS thread IDs%n", notes.threadCount);
        err.println("  Native library mappings (Mapping): none written. Java method frames have "
                + "neither load addresses nor build IDs, while the specification requires at "
                + "least one build ID attribute per Mapping");
        if (notes.samplesWithoutStack > 0) {
            err.printf("  Samples without call stack: %,d dropped%n", notes.samplesWithoutStack);
        }
        if (notes.threadsWithoutName > 0) {
            err.printf("  Unnamed threads: %d; samples on these threads omit thread.name%n",
                    notes.threadsWithoutName);
        }
        if (!notes.otherSections.isEmpty()) {
            err.printf("  Other snapshot sections: %s. This view exports CPU samples only%n",
                    String.join(", ", notes.otherSections));
        }

        if (!notes.startTimeExact) {
            err.println("Note: recording.startMillis is absent; sample timestamps were estimated "
                    + "from (snapshot creation time - duration) and may differ by up to one recording duration");
        }
        if (!notes.periodKnown) {
            err.println("Note: sampling.intervalNanos is absent; Profile.period was written as 0");
        }
    }
}
