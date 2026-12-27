package io.vlinx.profiler.snapshot.hprof;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.LongIntMap;
import io.vlinx.profiler.snapshot.SnapshotFormatException;
import io.vlinx.profiler.snapshot.SnapshotWriter;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Converts a HotSpot binary HPROF heap dump into a {@code .vlxsnap} snapshot.
 *
 * <p><b>Why convert rather than analyze HPROF directly.</b> The VLX snapshot format is laid out for
 * direct random access: object IDs are dense 0-based record indices stored in fixed-width
 * uncompressed records that can be memory-mapped and addressed in O(1). HPROF is a sequential
 * stream keyed by sparse 64-bit addresses, requiring full scans or auxiliary hash tables on every
 * open. Converting once allows the Dominator Tree, Heap Walker, Inspections, and snapshot diff
 * views to run unchanged and re-open instantaneously.
 *
 * <p><b>Dense ID renumbering.</b> Sparse 64-bit HPROF object IDs are mapped to contiguous 0-based
 * indices via {@link LongIntMap}, enabling array-indexed graph traversal without hash lookups across
 * tens of millions of heap objects.
 *
 * <p><b>Two-pass scan.</b> Pass 1 assigns dense object indices and records class field layouts;
 * pass 2 resolves forward object references and writes heap objects, reference edges, and GC roots.
 *
 * <p>Usage:
 * <pre>{@code
 * HprofImporter.Result r = HprofImporter.convert(Path.of("x.hprof"), Path.of("x.vlxsnap"));
 * }</pre>
 */
public final class HprofImporter {

    /**
     * Ordinary object header size in bytes: 12 with compressed oops (8-byte mark word + 4-byte
     * compressed klass pointer), 16 without compressed oops.
     *
     * <p>HPROF records only field payloads and omits object headers; adding the header and 8-byte
     * alignment is essential for accurate shallow sizes on small objects.
     */
    private static final int OBJECT_HEADER_COMPRESSED = 12;
    private static final int OBJECT_HEADER_UNCOMPRESSED = 16;

    /** Array object header size in bytes (includes the 4-byte array length field). */
    private static final int ARRAY_HEADER_COMPRESSED = 16;
    private static final int ARRAY_HEADER_UNCOMPRESSED = 24;

    /** Heap size threshold above which HotSpot disables compressed oops by default (32 GiB). */
    private static final long COMPRESSED_OOPS_LIMIT = 32L * 1024 * 1024 * 1024;

    /**
     * Estimated base header overhead for a {@code java.lang.Class} heap object (static field bytes
     * are added on top of this base).
     */
    private static final int CLASS_OBJECT_HEADER = 32;

    private static final String REFERENCE_CLASS = "java/lang/ref/Reference";

    /** Conversion options. */
    public static final class Options {
        /**
         * Whether to emit a {@code REF_CLASS} edge from each instance/object array to its class
         * object.
         *
         * <p>Enabled by default to match JVMTI {@code FollowReferences} in the native agent. Can be
         * disabled on huge heaps to save one reference edge per object when class reachability via
         * instances is not needed.
         */
        public boolean classRefs = true;

        /**
         * Heap reference (oop) width in bytes, or 0 to estimate automatically.
         *
         * <p>HPROF serializes object IDs as 8-byte identifiers regardless of whether the target JVM
         * ran with compressed oops (4-byte heap references). Using the 8-byte wire ID width directly
         * would double the computed shallow size of object arrays under compressed oops.
         */
        public int oopSize;
    }

    /** Conversion summary statistics reported by the CLI. */
    public static final class Result {
        public long objectCount;
        public long refCount;
        public long rootCount;
        public long classCount;
        public long totalShallowSize;
        /** Reference edges dropped because their target object ID was absent from the dump (normally 0). */
        public long danglingRefs;
        /** Duplicate object dump records encountered for an already-emitted object ID (normally 0). */
        public long duplicateObjects;
        public long softRefs;
        public long weakRefs;
        public long phantomRefs;
        public long finalizerRefs;
        public int oopSize;
        public long elapsedMillis;
        public long outputBytes;
    }

    private final Path source;
    private final Options options;
    private final Consumer<String> log;

    private final Map<Long, String> hprofStrings = new HashMap<>();
    private final Map<Integer, Long> classSerialToObjId = new HashMap<>();
    private final Map<Long, Long> classObjIdToNameId = new HashMap<>();
    private final Map<Long, HprofClass> classes = new HashMap<>();
    private final Map<Integer, Integer> threadSerialToVlxId = new HashMap<>();

    private LongIntMap objectIds;
    private int nextObjectIndex;

    private long[] rootObjIds = new long[1024];
    private int[] rootTypes = new int[1024];
    private int[] rootThreadSerials = new int[1024];
    private int rootCount;

    private SnapshotWriter writer;
    private int idSize = 8;
    private int oopSize = 4;
    private int objectHeader = OBJECT_HEADER_COMPRESSED;
    private int arrayHeader = ARRAY_HEADER_COMPRESSED;

    private int[] objClassId;
    private int[] objShallow;
    private int[] objRefCount;
    private byte[] objFlags;

    private final Result result = new Result();

    private byte[] instanceScratch = new byte[4096];

    /** Log individual dropped dangling edges only when {@code VLX_DEBUG} is set. */
    private final boolean debug = System.getenv("VLX_DEBUG") != null;
    private int danglingReported;

    private HprofImporter(Path source, Options options, Consumer<String> log) {
        this.source = source;
        this.options = options;
        this.log = log == null ? s -> { } : log;
    }

    public static Result convert(Path hprof, Path out) throws IOException {
        return convert(hprof, out, new Options(), null);
    }

    public static Result convert(Path hprof, Path out, Options options, Consumer<String> log)
            throws IOException {
        return new HprofImporter(hprof, options, log).run(out);
    }

    private Result run(Path out) throws IOException {
        long begin = System.nanoTime();
        try (HprofInput in = new HprofInput(source)) {
            long timestamp = readHeader(in);
            log.accept("Pass 1: indexing objects and reading class field layouts");
            scanFirstPass(in);
            log.accept(String.format("  %,d objects, %,d classes, %,d GC roots",
                    nextObjectIndex, classes.size(), rootCount));

            resolveClassHierarchy();
            oopSize = options.oopSize > 0 ? options.oopSize : guessOopSize(in.fileSize());
            objectHeader = oopSize == 4 ? OBJECT_HEADER_COMPRESSED : OBJECT_HEADER_UNCOMPRESSED;
            arrayHeader = oopSize == 4 ? ARRAY_HEADER_COMPRESSED : ARRAY_HEADER_UNCOMPRESSED;
            log.accept("  Heap reference size: " + oopSize + " bytes"
                    + (options.oopSize > 0 ? " (explicitly configured)"
                    : " (estimated from dump size; override with --oop-size)"));

            try (SnapshotWriter w = new SnapshotWriter(out)) {
                this.writer = w;
                w.setCreatedAtMillis(timestamp > 0 ? timestamp : System.currentTimeMillis());
                buildLayouts();
                buildClassTable();
                allocateObjectArrays();
                markRoots();

                log.accept("Pass 2: writing heap objects and reference edges");
                scanSecondPass(in);
                writeObjects();
                writeRoots();
                writeMeta(out);
            }
        }
        result.elapsedMillis = (System.nanoTime() - begin) / 1_000_000;
        result.objectCount = nextObjectIndex;
        result.rootCount = rootCount;
        result.classCount = classes.size();
        result.oopSize = oopSize;
        result.outputBytes = java.nio.file.Files.size(out);
        return result;
    }

    // ---------------- Header ----------------

    /** Reads the HPROF file header and returns the dump creation timestamp in Unix milliseconds. */
    private long readHeader(HprofInput in) throws IOException {
        in.seek(0);
        String format = in.readNulTerminated();
        if (!format.startsWith("JAVA PROFILE 1.0")) {
            throw new SnapshotFormatException("Invalid HPROF header: " + format);
        }
        int size = in.i4();
        in.setIdSize(size);
        this.idSize = size;
        return in.i8();
    }

    // ---------------- Pass 1 ----------------

    private void scanFirstPass(HprofInput in) throws IOException {
        objectIds = new LongIntMap(1 << 16);
        while (in.hasRemaining()) {
            int tag = in.u1();
            in.i4();
            long length = in.u4Long();
            long end = in.position() + length;
            switch (tag) {
                case HprofTags.TAG_STRING: {
                    long id = in.id();
                    byte[] bytes = in.readBytes((int) (end - in.position()));
                    hprofStrings.put(id, HprofInput.utf8(bytes));
                    break;
                }
                case HprofTags.TAG_LOAD_CLASS: {
                    int serial = in.i4();
                    long classObjId = in.id();
                    in.i4();
                    long nameId = in.id();
                    classSerialToObjId.put(serial, classObjId);
                    classObjIdToNameId.put(classObjId, nameId);
                    break;
                }
                case HprofTags.TAG_START_THREAD: {
                    int serial = in.i4();
                    in.id();
                    in.i4();
                    long nameId = in.id();
                    long groupId = in.id();
                    int vlxId = writerlessThread(serial, hprofStrings.get(nameId),
                            hprofStrings.get(groupId));
                    threadSerialToVlxId.put(serial, vlxId);
                    break;
                }
                case HprofTags.TAG_HEAP_DUMP:
                case HprofTags.TAG_HEAP_DUMP_SEGMENT:
                    scanHeapSegmentFirstPass(in, end);
                    break;
                default:
                    break;
            }
            in.skip(end - in.position());
        }
    }

    private final List<String[]> pendingThreads = new ArrayList<>();

    /**
     * Buffers threads discovered during pass 1 before {@link SnapshotWriter} exists, assigning the
     * sequential thread IDs they will receive when registered in pass 2.
     */
    private int writerlessThread(int serial, String name, String group) {
        pendingThreads.add(new String[]{name == null ? "" : name, group == null ? "" : group});
        return pendingThreads.size() - 1;
    }

    private void scanHeapSegmentFirstPass(HprofInput in, long end) throws IOException {
        int idSize = in.idSize();
        while (in.position() < end) {
            int sub = in.u1();
            switch (sub) {
                case HprofTags.HEAP_ROOT_UNKNOWN:
                    addRoot(in.id(), VlxFormat.ROOT_UNKNOWN, -1);
                    break;
                case HprofTags.HEAP_ROOT_JNI_GLOBAL:
                    addRoot(in.id(), VlxFormat.ROOT_JNI_GLOBAL, -1);
                    in.skip(idSize);
                    break;
                case HprofTags.HEAP_ROOT_JNI_LOCAL: {
                    long objId = in.id();
                    int threadSerial = in.i4();
                    in.skip(4);
                    addRoot(objId, VlxFormat.ROOT_JNI_LOCAL, threadSerial);
                    break;
                }
                case HprofTags.HEAP_ROOT_JAVA_FRAME: {
                    long objId = in.id();
                    int threadSerial = in.i4();
                    in.skip(4);
                    addRoot(objId, VlxFormat.ROOT_JAVA_FRAME, threadSerial);
                    break;
                }
                case HprofTags.HEAP_ROOT_NATIVE_STACK: {
                    long objId = in.id();
                    int threadSerial = in.i4();
                    addRoot(objId, VlxFormat.ROOT_NATIVE_STACK, threadSerial);
                    break;
                }
                case HprofTags.HEAP_ROOT_STICKY_CLASS:
                    addRoot(in.id(), VlxFormat.ROOT_STICKY_CLASS, -1);
                    break;
                case HprofTags.HEAP_ROOT_THREAD_BLOCK: {
                    long objId = in.id();
                    int threadSerial = in.i4();
                    addRoot(objId, VlxFormat.ROOT_THREAD_BLOCK, threadSerial);
                    break;
                }
                case HprofTags.HEAP_ROOT_MONITOR_USED:
                    addRoot(in.id(), VlxFormat.ROOT_MONITOR_USED, -1);
                    break;
                case HprofTags.HEAP_ROOT_THREAD_OBJ: {
                    long objId = in.id();
                    int threadSerial = in.i4();
                    in.skip(4);
                    addRoot(objId, VlxFormat.ROOT_THREAD_OBJECT, threadSerial);
                    break;
                }
                case HprofTags.HEAP_CLASS_DUMP: {
                    HprofClass c = readClassDump(in);
                    classes.putIfAbsent(c.classObjId, c);
                    assignIndex(c.classObjId);
                    break;
                }
                case HprofTags.HEAP_INSTANCE_DUMP: {
                    long objId = in.id();
                    in.skip(4 + idSize);
                    long bytes = in.u4Long();
                    in.skip(bytes);
                    assignIndex(objId);
                    break;
                }
                case HprofTags.HEAP_OBJECT_ARRAY_DUMP: {
                    long objId = in.id();
                    in.skip(4);
                    long elements = in.u4Long();
                    in.skip(idSize);
                    in.skip(elements * idSize);
                    assignIndex(objId);
                    break;
                }
                case HprofTags.HEAP_PRIM_ARRAY_DUMP: {
                    long objId = in.id();
                    in.skip(4);
                    long elements = in.u4Long();
                    int type = in.u1();
                    int size = HprofTags.valueSize(type, idSize);
                    if (size < 0) {
                        throw new SnapshotFormatException("Unknown primitive array element type: " + type);
                    }
                    in.skip(elements * size);
                    assignIndex(objId);
                    break;
                }
                default:
                    throw new SnapshotFormatException("Unknown HPROF heap dump sub-record 0x"
                            + Integer.toHexString(sub) + " at file offset " + (in.position() - 1));
            }
        }
    }

    private void assignIndex(long objId) {
        if (objId == 0) {
            return;
        }
        if (objectIds.putIfAbsent(objId, nextObjectIndex) == -1) {
            nextObjectIndex++;
        }
    }

    private void addRoot(long objId, int rootType, int threadSerial) {
        if (objId == 0) {
            return;
        }
        if (rootCount == rootObjIds.length) {
            rootObjIds = java.util.Arrays.copyOf(rootObjIds, rootCount * 2);
            rootTypes = java.util.Arrays.copyOf(rootTypes, rootCount * 2);
            rootThreadSerials = java.util.Arrays.copyOf(rootThreadSerials, rootCount * 2);
        }
        rootObjIds[rootCount] = objId;
        rootTypes[rootCount] = rootType;
        rootThreadSerials[rootCount] = threadSerial;
        rootCount++;
    }

    /** Reads a {@code CLASS_DUMP} sub-record, skipping constant pool and static values until pass 2. */
    private HprofClass readClassDump(HprofInput in) throws IOException {
        int idSize = in.idSize();
        long classObjId = in.id();
        in.skip(4);
        long superId = in.id();
        long loaderId = in.id();
        long signersId = in.id();
        long protectionDomainId = in.id();
        in.skip(2L * idSize);
        int instanceSize = in.i4();

        int cpCount = in.u2();
        for (int i = 0; i < cpCount; i++) {
            in.skip(2);
            int type = in.u1();
            in.skip(HprofTags.valueSize(type, idSize));
        }

        int staticCount = in.u2();
        for (int i = 0; i < staticCount; i++) {
            in.skip(idSize);
            int type = in.u1();
            in.skip(HprofTags.valueSize(type, idSize));
        }

        int fieldCount = in.u2();
        long[] names = new long[fieldCount];
        int[] types = new int[fieldCount];
        for (int i = 0; i < fieldCount; i++) {
            names[i] = in.id();
            types[i] = in.u1();
        }
        return new HprofClass(classObjId, superId, loaderId, signersId, protectionDomainId,
                instanceSize, names, types);
    }

    // ---------------- Class Table ----------------

    private void resolveClassHierarchy() {
        for (HprofClass c : classes.values()) {
            Long nameId = classObjIdToNameId.get(c.classObjId);
            String raw = nameId == null ? null : hprofStrings.get(nameId);
            // HPROF class names may use dots or slashes; normalize to JVM internal slash notation.
            c.name = raw == null ? "UnknownClass@0x" + Long.toHexString(c.classObjId) : raw.replace('.', '/');
            c.superClass = classes.get(c.superClassObjId);
        }
        for (HprofClass c : classes.values()) {
            c.referentStrength = referentStrengthOf(c);
        }
    }

    /**
     * Determines the reference strength applied to {@code referent} edges of instances of {@code c}
     * by walking its superclass chain up to {@code SoftReference}, {@code WeakReference},
     * {@code PhantomReference}, or {@code FinalReference} (parent of {@code Finalizer}).
     */
    private int referentStrengthOf(HprofClass c) {
        for (HprofClass p = c; p != null; p = p.superClass) {
            switch (p.name) {
                case "java/lang/ref/SoftReference": return VlxFormat.REF_STRENGTH_SOFT;
                case "java/lang/ref/WeakReference": return VlxFormat.REF_STRENGTH_WEAK;
                case "java/lang/ref/PhantomReference": return VlxFormat.REF_STRENGTH_PHANTOM;
                case "java/lang/ref/FinalReference": return VlxFormat.REF_STRENGTH_FINALIZER;
                case REFERENCE_CLASS: return VlxFormat.REF_STRENGTH_WEAK;
                default: break;
            }
        }
        return HprofClass.NOT_REFERENCE;
    }

    /**
     * Estimates whether heap references (oops) are 4 bytes (compressed oops) or 8 bytes.
     *
     * <p>HPROF does not record whether compressed oops were active: wire object IDs and
     * {@code CLASS_DUMP.instanceSize} always use the 8-byte wire ID width on 64-bit JVMs. Since
     * HotSpot enables compressed oops by default below 32 GiB, dumps smaller than 32 GiB default to
     * 4-byte oops and larger dumps default to 8-byte oops (overridable via {@code --oop-size}).
     */
    private int guessOopSize(long hprofSize) {
        if (idSize == 4) {
            return 4;
        }
        return hprofSize > COMPRESSED_OOPS_LIMIT ? 8 : 4;
    }

    private void buildClassTable() {
        for (HprofClass c : classes.values()) {
            ensureVlxClass(c, 0);
        }
    }

    private int ensureVlxClass(HprofClass c, int depth) {
        if (c.vlxClassId >= 0) {
            return c.vlxClassId;
        }
        // Guard recursion depth against malformed cyclic superclass chains.
        int superId = -1;
        if (c.superClass != null && depth < 512) {
            superId = ensureVlxClass(c.superClass, depth + 1);
        }
        int flags = classFlags(c.name);
        // Array classes store instanceSize = 0 in ClassTable; individual array sizes live in heap object records.
        long instanceSize = (flags & ClassTable.FLAG_ARRAY) != 0 ? 0 : c.instanceShallow;
        c.vlxClassId = writer.internClass(c.name, loaderName(c.loaderObjId), instanceSize,
                superId, flags);
        return c.vlxClassId;
    }

    /**
     * Formats the class loader identifier using its hex object address, distinguishing classes with
     * identical names loaded by different class loaders before the object table is populated.
     */
    private String loaderName(long loaderObjId) {
        return loaderObjId == 0 ? "" : "0x" + Long.toHexString(loaderObjId);
    }

    private static int classFlags(String name) {
        if (name.isEmpty() || name.charAt(0) != '[') {
            return 0;
        }
        int flags = ClassTable.FLAG_ARRAY;
        if (name.length() == 2 && "ZBCSIJFD".indexOf(name.charAt(1)) >= 0) {
            flags |= ClassTable.FLAG_PRIMITIVE_ARRAY;
        }
        return flags;
    }

    /** Maps HPROF primitive element type codes to their corresponding array class IDs. */
    private final Map<Integer, Integer> primitiveArrayClassIds = new HashMap<>();

    private int primitiveArrayClassId(int elementType) {
        Integer cached = primitiveArrayClassIds.get(elementType);
        if (cached != null) {
            return cached;
        }
        String name = HprofTags.primitiveArrayClassName(elementType);
        if (name == null) {
            throw new SnapshotFormatException("Unknown primitive array element type: " + elementType);
        }
        int id = writer.internClass(name, "", 0,
                -1, ClassTable.FLAG_ARRAY | ClassTable.FLAG_PRIMITIVE_ARRAY);
        primitiveArrayClassIds.put(elementType, id);
        return id;
    }

    /** Flattens instance field layouts from each class up to {@code Object} for pass-2 decoding. */
    private void buildLayouts() {
        for (HprofClass c : classes.values()) {
            buildLayout(c);
        }
    }

    private void buildLayout(HprofClass c) {
        if (c.layoutTypes != null) {
            return;
        }
        List<Integer> types = new ArrayList<>();
        List<Integer> names = new ArrayList<>();
        List<Boolean> referent = new ArrayList<>();
        int bytes = 0;
        int primBytes = 0;
        int oopCount = 0;
        int depth = 0;
        for (HprofClass p = c; p != null && depth < 512; p = p.superClass, depth++) {
            boolean isReferenceClass = REFERENCE_CLASS.equals(p.name);
            for (int i = 0; i < p.fieldTypes.length; i++) {
                int type = p.fieldTypes[i];
                int size = HprofTags.valueSize(type, idSize);
                if (size < 0) {
                    throw new SnapshotFormatException("Unknown field type in class " + p.name + ": " + type);
                }
                String fieldName = hprofStrings.get(p.fieldNameIds[i]);
                types.add(type);
                names.add(writer.internString(fieldName == null ? "" : fieldName));
                // Match only the referent field declared on java/lang/ref/Reference itself so user
                // classes declaring an unrelated field named "referent" remain strong references.
                referent.add(isReferenceClass && "referent".equals(fieldName));
                bytes += size;
                if (type == HprofTags.TYPE_OBJECT) {
                    oopCount++;
                } else {
                    primBytes += size;
                }
            }
        }
        c.layoutTypes = new int[types.size()];
        c.layoutNameStrIdx = new int[types.size()];
        c.layoutReferent = new boolean[types.size()];
        for (int i = 0; i < types.size(); i++) {
            c.layoutTypes[i] = types.get(i);
            c.layoutNameStrIdx[i] = names.get(i);
            c.layoutReferent[i] = referent.get(i);
        }
        c.layoutBytes = bytes;
        c.layoutPrimBytes = primBytes;
        c.layoutOopCount = oopCount;
        // Object header + field bytes rounded up to 8-byte alignment.
        c.instanceShallow = align8((long) objectHeader + primBytes + (long) oopCount * oopSize);
    }

    private void allocateObjectArrays() {
        objClassId = new int[nextObjectIndex];
        objShallow = new int[nextObjectIndex];
        objRefCount = new int[nextObjectIndex];
        objFlags = new byte[nextObjectIndex];
    }

    private void markRoots() {
        for (int i = 0; i < rootCount; i++) {
            int idx = objectIds.get(rootObjIds[i]);
            if (idx >= 0) {
                objFlags[idx] |= HeapGraph.FLAG_GC_ROOT;
            }
        }
    }

    // ---------------- Pass 2 ----------------

    private SnapshotWriter.HeapRefWriter refs;
    private int expectedIndex;

    private void scanSecondPass(HprofInput in) throws IOException {
        for (String[] t : pendingThreads) {
            writer.addThread(t[0], t[1], -1, 0, 0);
        }
        try (SnapshotWriter.HeapRefWriter out = writer.beginHeapRefs()) {
            this.refs = out;
            readHeader(in);
            while (in.hasRemaining()) {
                int tag = in.u1();
                in.i4();
                long length = in.u4Long();
                long end = in.position() + length;
                if (tag == HprofTags.TAG_HEAP_DUMP || tag == HprofTags.TAG_HEAP_DUMP_SEGMENT) {
                    scanHeapSegmentSecondPass(in, end);
                }
                in.skip(end - in.position());
            }
            result.refCount = out.count();
        } finally {
            this.refs = null;
        }
    }

    private void scanHeapSegmentSecondPass(HprofInput in, long end) throws IOException {
        int idSize = in.idSize();
        while (in.position() < end) {
            int sub = in.u1();
            switch (sub) {
                case HprofTags.HEAP_ROOT_UNKNOWN:
                case HprofTags.HEAP_ROOT_STICKY_CLASS:
                case HprofTags.HEAP_ROOT_MONITOR_USED:
                    in.skip(idSize);
                    break;
                case HprofTags.HEAP_ROOT_JNI_GLOBAL:
                    in.skip(2L * idSize);
                    break;
                case HprofTags.HEAP_ROOT_JNI_LOCAL:
                case HprofTags.HEAP_ROOT_JAVA_FRAME:
                case HprofTags.HEAP_ROOT_THREAD_OBJ:
                    in.skip(idSize + 8L);
                    break;
                case HprofTags.HEAP_ROOT_NATIVE_STACK:
                case HprofTags.HEAP_ROOT_THREAD_BLOCK:
                    in.skip(idSize + 4L);
                    break;
                case HprofTags.HEAP_CLASS_DUMP:
                    emitClassObject(in);
                    break;
                case HprofTags.HEAP_INSTANCE_DUMP:
                    emitInstance(in);
                    break;
                case HprofTags.HEAP_OBJECT_ARRAY_DUMP:
                    emitObjectArray(in);
                    break;
                case HprofTags.HEAP_PRIM_ARRAY_DUMP:
                    emitPrimitiveArray(in);
                    break;
                default:
                    throw new SnapshotFormatException("Unknown HPROF heap dump sub-record 0x"
                            + Integer.toHexString(sub));
            }
        }
    }

    /**
     * Verifies that {@code objId} matches the sequential index assigned during pass 1.
     *
     * <p>Returns -1 if this object ID was already emitted earlier in pass 2 (duplicate dump record),
     * signaling the caller to consume the record bytes without emitting duplicate graph entries.
     */
    private int beginObject(long objId) {
        int idx = objectIds.get(objId);
        if (idx < 0) {
            throw new SnapshotFormatException("Pass 2 encountered object 0x"
                    + Long.toHexString(objId) + " not seen in pass 1");
        }
        if (idx < expectedIndex) {
            result.duplicateObjects++;
            return -1;
        }
        if (idx != expectedIndex) {
            throw new SnapshotFormatException("Object order mismatch between pass 1 and pass 2: expected index "
                    + expectedIndex + ", got " + idx);
        }
        expectedIndex++;
        return idx;
    }

    private void finishObject(int idx, int vlxClassId, long shallow, long refStart) {
        objClassId[idx] = vlxClassId;
        objShallow[idx] = (int) Math.min(shallow, 0xFFFFFFFFL);
        objRefCount[idx] = (int) (refs.count() - refStart);
        result.totalShallowSize += objShallow[idx] & 0xFFFFFFFFL;
    }

    private void emitEdge(long targetObjId, int kind, int strength, int nameStrIdx)
            throws IOException {
        if (targetObjId == 0) {
            return;
        }
        int target = objectIds.get(targetObjId);
        if (target < 0) {
            result.danglingRefs++;
            if (debug && danglingReported < 20) {
                danglingReported++;
                log.accept(String.format("  Dropped dangling reference: kind %d, target 0x%x (missing from dump)",
                        kind, targetObjId));
            }
            return;
        }
        refs.add(target, kind, strength, nameStrIdx);
        switch (strength) {
            case VlxFormat.REF_STRENGTH_SOFT: result.softRefs++; break;
            case VlxFormat.REF_STRENGTH_WEAK: result.weakRefs++; break;
            case VlxFormat.REF_STRENGTH_PHANTOM: result.phantomRefs++; break;
            case VlxFormat.REF_STRENGTH_FINALIZER: result.finalizerRefs++; break;
            default: break;
        }
    }

    /** Emits a {@code java.lang.Class} heap object along with its constant-pool, hierarchy, loader, and static field edges. */
    private void emitClassObject(HprofInput in) throws IOException {
        int idSize = in.idSize();
        long classObjId = in.id();
        in.skip(4);
        in.skip(4L * idSize + 2L * idSize);
        in.i4();

        int idx = beginObject(classObjId);
        HprofClass c = classes.get(classObjId);
        long refStart = refs.count();
        long shallow = CLASS_OBJECT_HEADER;

        int cpCount = in.u2();
        for (int i = 0; i < cpCount; i++) {
            in.skip(2);
            int type = in.u1();
            if (type == HprofTags.TYPE_OBJECT) {
                long target = in.id();
                if (idx >= 0) {
                    emitEdge(target, VlxFormat.REF_CONSTANT_POOL,
                            VlxFormat.REF_STRENGTH_STRONG, 0);
                }
            } else {
                in.skip(HprofTags.valueSize(type, idSize));
            }
        }

        if (c != null && idx >= 0) {
            emitEdge(c.superClassObjId, VlxFormat.REF_SUPERCLASS,
                    VlxFormat.REF_STRENGTH_STRONG, 0);
            emitEdge(c.loaderObjId, VlxFormat.REF_CLASS_LOADER,
                    VlxFormat.REF_STRENGTH_STRONG, 0);
            emitEdge(c.signersObjId, VlxFormat.REF_SIGNERS, VlxFormat.REF_STRENGTH_STRONG, 0);
            emitEdge(c.protectionDomainObjId, VlxFormat.REF_PROTECTION_DOMAIN,
                    VlxFormat.REF_STRENGTH_STRONG, 0);
        }

        int staticCount = in.u2();
        for (int i = 0; i < staticCount; i++) {
            long nameId = in.id();
            int type = in.u1();
            int size = HprofTags.valueSize(type, idSize);
            shallow += type == HprofTags.TYPE_OBJECT ? oopSize : size;
            if (type == HprofTags.TYPE_OBJECT) {
                long target = in.id();
                if (idx >= 0) {
                    String fieldName = hprofStrings.get(nameId);
                    emitEdge(target, VlxFormat.REF_STATIC_FIELD, VlxFormat.REF_STRENGTH_STRONG,
                            writer.internString(fieldName == null ? "" : fieldName));
                }
            } else {
                in.skip(size);
            }
        }

        int fieldCount = in.u2();
        in.skip((long) fieldCount * (idSize + 1));

        if (idx < 0) {
            return;
        }
        objFlags[idx] |= HeapGraph.FLAG_CLASS;
        finishObject(idx, c == null ? unknownClassId() : c.vlxClassId, shallow, refStart);
    }

    private void emitInstance(HprofInput in) throws IOException {
        int idSize = in.idSize();
        long objId = in.id();
        in.skip(4);
        long classObjId = in.id();
        int bytes = in.i4();
        if (instanceScratch.length < bytes) {
            instanceScratch = new byte[Math.max(bytes, instanceScratch.length * 2)];
        }
        in.readFully(instanceScratch, 0, bytes);

        int idx = beginObject(objId);
        if (idx < 0) {
            return;
        }
        HprofClass c = classes.get(classObjId);
        long refStart = refs.count();

        if (c != null) {
            int pos = 0;
            for (int i = 0; i < c.layoutTypes.length; i++) {
                int type = c.layoutTypes[i];
                int size = type == HprofTags.TYPE_OBJECT ? idSize
                        : HprofTags.valueSize(type, idSize);
                if (pos + size > bytes) {
                    break;
                }
                if (type == HprofTags.TYPE_OBJECT) {
                    long target = readId(instanceScratch, pos, idSize);
                    int strength = c.layoutReferent[i] && c.referentStrength != HprofClass.NOT_REFERENCE
                            ? c.referentStrength : VlxFormat.REF_STRENGTH_STRONG;
                    emitEdge(target, VlxFormat.REF_FIELD, strength, c.layoutNameStrIdx[i]);
                }
                pos += size;
            }
            if (options.classRefs) {
                emitEdge(classObjId, VlxFormat.REF_CLASS, VlxFormat.REF_STRENGTH_STRONG, 0);
            }
        }

        long shallow = c != null ? c.instanceShallow : align8(objectHeader + bytes);
        finishObject(idx, c == null ? unknownClassId() : c.vlxClassId, shallow, refStart);
    }

    private void emitObjectArray(HprofInput in) throws IOException {
        long objId = in.id();
        in.skip(4);
        long elements = in.u4Long();
        long arrayClassObjId = in.id();

        int idx = beginObject(objId);
        long refStart = refs.count();
        HprofClass c = classes.get(arrayClassObjId);
        for (long i = 0; i < elements; i++) {
            long target = in.id();
            if (idx >= 0) {
                emitEdge(target, VlxFormat.REF_ARRAY_ELEMENT, VlxFormat.REF_STRENGTH_STRONG, 0);
            }
        }
        if (idx < 0) {
            return;
        }
        if (options.classRefs && c != null) {
            emitEdge(arrayClassObjId, VlxFormat.REF_CLASS, VlxFormat.REF_STRENGTH_STRONG, 0);
        }
        finishObject(idx, c == null ? unknownClassId() : c.vlxClassId,
                align8(arrayHeader + elements * (long) oopSize), refStart);
    }

    private void emitPrimitiveArray(HprofInput in) throws IOException {
        int idSize = in.idSize();
        long objId = in.id();
        in.skip(4);
        long elements = in.u4Long();
        int type = in.u1();
        int size = HprofTags.valueSize(type, idSize);
        in.skip(elements * size);

        int idx = beginObject(objId);
        if (idx < 0) {
            return;
        }
        long refStart = refs.count();
        finishObject(idx, primitiveArrayClassId(type), align8(arrayHeader + elements * size),
                refStart);
    }

    private int unknownClassId = -1;

    /** Fallback class entry used if an instance references a class ID with no {@code CLASS_DUMP}. */
    private int unknownClassId() {
        if (unknownClassId < 0) {
            unknownClassId = writer.internClass("UnknownClass", "", 0, -1, 0);
        }
        return unknownClassId;
    }

    private static long readId(byte[] buf, int pos, int idSize) {
        long v = 0;
        for (int i = 0; i < idSize; i++) {
            v = (v << 8) | (buf[pos + i] & 0xFFL);
        }
        return v;
    }

    private static long align8(long size) {
        return (size + 7) & ~7L;
    }

    // ---------------- Output Sections ----------------

    private void writeObjects() throws IOException {
        long refStart = 0;
        try (SnapshotWriter.HeapObjectWriter out = writer.beginHeapObjects(nextObjectIndex)) {
            for (int i = 0; i < nextObjectIndex; i++) {
                out.add(objClassId[i], objShallow[i] & 0xFFFFFFFFL, refStart, objRefCount[i],
                        objFlags[i]);
                refStart += objRefCount[i];
            }
        }
    }

    private void writeRoots() throws IOException {
        try (SnapshotWriter.HeapRootWriter out = writer.beginHeapRoots()) {
            for (int i = 0; i < rootCount; i++) {
                int idx = objectIds.get(rootObjIds[i]);
                if (idx < 0) {
                    continue;
                }
                Integer threadId = rootThreadSerials[i] < 0 ? null
                        : threadSerialToVlxId.get(rootThreadSerials[i]);
                out.add(idx, rootTypes[i], threadId == null ? -1 : threadId, -1);
            }
        }
    }

    private void writeMeta(Path out) {
        Map<String, String> meta = new java.util.LinkedHashMap<>();
        meta.put("import.source", "hprof");
        meta.put("import.file", source.getFileName().toString());
        meta.put("import.objectCount", Long.toString(nextObjectIndex));
        meta.put("import.refCount", Long.toString(result.refCount));
        meta.put("import.rootCount", Long.toString(rootCount));
        meta.put("import.classCount", Long.toString(classes.size()));
        meta.put("import.oopSize", Integer.toString(oopSize));
        meta.put("import.danglingRefs", Long.toString(result.danglingRefs));
        meta.put("heap.shallowTotal", Long.toString(result.totalShallowSize));
        meta.put("sampler.kind", "HPROF import (heap only, no CPU samples)");
        writer.putMeta(meta);
    }
}
