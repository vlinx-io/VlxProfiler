package io.vlinx.profiler.snapshot.phd;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.LongIntMap;
import io.vlinx.profiler.snapshot.SnapshotFormatException;
import io.vlinx.profiler.snapshot.SnapshotWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Converts an OpenJ9 Portable Heap Dump ({@code .phd}) into a {@code .vlxsnap} snapshot.
 *
 * <p>PHD is the default heap dump format of Eclipse OpenJ9 / IBM Semeru JVMs (analogous to HotSpot
 * HPROF). Once converted, VLX Heap Walker views (class histograms, Dominator Tree, biggest
 * objects, and snapshot comparison) work identically on PHD dumps.
 *
 * <h2>Information Absent from PHD Compared to HPROF</h2>
 *
 * <p><b>1. No GC roots.</b> PHD files contain no thread stack roots, JNI global/local handles, or
 * monitor roots. Because Dominator Tree calculation requires a root set, roots are <b>inferred</b>
 * using two rules:
 * <ul>
 *   <li>Every loaded class object ({@code java.lang.Class}) is marked as a sticky-class root,
 *       anchoring all objects reachable from static fields.</li>
 *   <li>Optionally ({@link Options#orphanRoots}), any non-class object with zero incoming
 *       references in the dump is marked as an unknown root, representing live objects anchored by
 *       unrecorded thread stack locals or JNI handles.</li>
 * </ul>
 * Across verified OpenJ9 dumps, class roots alone reach ~99.63% of live objects and adding orphan
 * roots reaches ~99.9989%. Snapshot metadata explicitly records {@code import.rootsInferred=true}.
 *
 * <p><b>2. No field names or reference strengths.</b> PHD stores outgoing references per object as
 * an unlabeled list of non-null address deltas. Reference edges therefore carry empty field names,
 * and {@code SoftReference}/{@code WeakReference}/{@code PhantomReference} {@code referent} slots
 * cannot be distinguished from other fields, so all edges are emitted as strong references.
 *
 * <p><b>3. No class loader identifiers.</b> Class records contain only class name and superclass
 * address, so identically named classes from distinct class loaders merge in {@link ClassTable}.
 *
 * <h2>Exact Shallow Sizes and Measured Oop Width</h2>
 *
 * <p>Unlike HPROF, PHD records exact heap shallow sizes directly: {@code TAG_CLASS} specifies exact
 * instance byte sizes (including object header and alignment), and version-6 array records include
 * exact array byte sizes in 32-bit words, allowing both array header size and compressed-reference
 * width (4 vs. 8 bytes) to be measured directly rather than estimated.
 *
 * <h2>PHD Version 6 Layout Extensions</h2>
 *
 * <p>Public IBM PHD documentation covers version 5, whereas OpenJ9 17 and 21 emit version 6 with an
 * extra trailing {@code int} (total array size in 32-bit words) on both primitive array records
 * ({@code 0x20} mask) and object array records ({@code TAG_OBJECT_ARRAY = 8}). Only verified
 * version 6 is accepted; other versions fail fast with {@link SnapshotFormatException} because PHD
 * records have no length prefix to resynchronize after a layout mismatch.
 *
 * <p>Usage:
 * <pre>{@code
 * PhdImporter.Result r = PhdImporter.convert(Path.of("heap.phd"), Path.of("heap.vlxsnap"));
 * }</pre>
 */
public final class PhdImporter {

    /** Address gaps, reference deltas, and v6 array sizes are expressed in 4-byte (32-bit) words. */
    private static final int WORD_UNIT_BYTES = 4;

    /**
     * Upper bound on reference count per record to fail fast at the offending offset if stream
     * desynchronization produces a bogus count.
     */
    private static final int SANE_REF_LIMIT = 1 << 24;

    /** Conversion options. */
    public static final class Options {
        /**
         * Whether to emit a {@code REF_CLASS} edge from each ordinary instance to its class object.
         *
         * <p>Enabled by default to match {@code HprofImporter}. Note that PHD array records do not
         * carry their own array class object address (primitive arrays store an element type code,
         * and object arrays store the element class address), so arrays omit {@code REF_CLASS}.
         */
        public boolean classRefs = true;

        /**
         * Whether objects with zero incoming references in the dump are promoted to inferred roots.
         */
        public boolean orphanRoots = true;
    }

    /** Conversion summary statistics reported by the CLI. */
    public static final class Result {
        public int phdVersion;
        public int wordSize;
        public String jvmVersion = "";

        public long objectCount;
        public long refCount;
        public long rootCount;
        public long classCount;
        public long totalShallowSize;

        /** Record counts by PHD record category. */
        public long instanceRecords;
        public long objectArrayRecords;
        public long primitiveArrayRecords;
        public long classRecords;

        /** Number of class objects marked as inferred GC roots. */
        public long classRoots;
        /** Number of unreferenced objects marked as inferred GC roots. */
        public long orphanRoots;

        /** Reference edges dropped because their target address was absent from the dump (normally 0). */
        public long danglingRefs;
        /** Duplicate object records encountered for an already-emitted address (normally 0). */
        public long duplicateObjects;
        /** Objects whose class address had no matching {@code TAG_CLASS} record (normally 0). */
        public long objectsWithUnknownClass;

        /** Legacy/rare PHD record variants encountered during scanning. */
        public long oldObjectArrayRecords;
        public long longPrimitiveArrayRecords;

        /** Shallow size attributed to each {@code java.lang.Class} object (from {@code java/lang/Class} record, or 0 if absent). */
        public long classObjectShallow;

        /**
         * Measured array header size in bytes derived from primitive array records, or 0 if no
         * primitive arrays were present.
         */
        public int arrayHeaderBytes;

        /**
         * Measured heap reference width in bytes (4 with compressed references, 8 without), derived
         * from object array records, or 0 if no sufficiently large object array was present.
         */
        public int heapReferenceBytes;

        public long elapsedMillis;
        public long outputBytes;
    }

    private final Path source;
    private final Options options;
    private final Consumer<String> log;

    private final Map<Long, PhdClass> classes = new HashMap<>();
    /** Encounter order of {@code TAG_CLASS} records; superclass registration recurses as needed. */
    private final List<PhdClass> classOrder = new ArrayList<>();

    private LongIntMap objectIds;
    private int nextObjectIndex;

    private SnapshotWriter writer;
    private int wordSize = 8;
    private long classObjectShallow;

    private int[] objClassId;
    private int[] objShallow;
    private int[] objRefCount;
    private byte[] objFlags;
    /** Bitset tracking which objects have at least one non-synthetic incoming reference in pass 2. */
    private long[] hasIncoming;

    private final Result result = new Result();

    /** Log individual dropped dangling edges only when {@code VLX_DEBUG} is set. */
    private final boolean debug = System.getenv("VLX_DEBUG") != null;
    private int danglingReported;

    private PhdImporter(Path source, Options options, Consumer<String> log) {
        this.source = source;
        this.options = options;
        this.log = log == null ? s -> { } : log;
    }

    /** Returns true if {@code file} starts with the modified-UTF {@code "portable heap dump"} header. */
    public static boolean looksLikePhd(Path file) throws IOException {
        byte[] magic = PhdTags.MAGIC.getBytes(StandardCharsets.US_ASCII);
        byte[] head = new byte[2 + magic.length];
        try (var in = Files.newInputStream(file)) {
            if (in.readNBytes(head, 0, head.length) < head.length) {
                return false;
            }
        }
        if (head[0] != 0 || (head[1] & 0xFF) != magic.length) {
            return false;
        }
        return Arrays.equals(Arrays.copyOfRange(head, 2, head.length), magic);
    }

    public static Result convert(Path phd, Path out) throws IOException {
        return convert(phd, out, new Options(), null);
    }

    public static Result convert(Path phd, Path out, Options options, Consumer<String> log)
            throws IOException {
        return new PhdImporter(phd, options, log).run(out);
    }

    private Result run(Path out) throws IOException {
        long begin = System.nanoTime();
        try (PhdInput in = new PhdInput(source)) {
            readHeader(in);
            log.accept("Pass 1: indexing objects and reading class records");
            objectIds = new LongIntMap(1 << 16);
            scan(in, false);
            settleArrayHeader();
            log.accept(String.format("  %,d objects, %,d classes", nextObjectIndex, classes.size()));

            try (SnapshotWriter w = new SnapshotWriter(out)) {
                this.writer = w;
                // PHD headers do not record dump creation time; use conversion timestamp.
                w.setCreatedAtMillis(System.currentTimeMillis());
                buildClassTable();
                allocateObjectArrays();

                log.accept("Pass 2: writing heap objects and reference edges");
                try (SnapshotWriter.HeapRefWriter refWriter = w.beginHeapRefs()) {
                    this.refs = refWriter;
                    readHeader(in);
                    scan(in, true);
                    result.refCount = refWriter.count();
                } finally {
                    this.refs = null;
                }
                settleReferenceWidth();

                markRoots();
                writeObjects();
                writeRoots();
                writeMeta();
            }
        }
        result.elapsedMillis = (System.nanoTime() - begin) / 1_000_000;
        result.objectCount = nextObjectIndex;
        result.classCount = classes.size();
        result.wordSize = wordSize;
        result.classObjectShallow = classObjectShallow;
        result.outputBytes = Files.size(out);
        return result;
    }

    // ---------------- Header ----------------

    /** Reads the PHD file header and header sub-records, positioning {@code in} at the first body record. */
    private void readHeader(PhdInput in) throws IOException {
        in.seek(0);
        String magic = in.utf();
        if (!PhdTags.MAGIC.equals(magic)) {
            throw new SnapshotFormatException("Invalid PHD header magic: " + magic);
        }
        int version = in.i4();
        int flags = in.i4();
        if (version != PhdTags.SUPPORTED_VERSION) {
            throw new SnapshotFormatException("Unsupported PHD version " + version
                    + "; only version " + PhdTags.SUPPORTED_VERSION
                    + " (emitted by OpenJ9 17 and 21) has been verified against real dumps.");
        }
        if ((flags & PhdTags.FLAG_ALL_OBJECTS_HASHED) != 0) {
            throw new SnapshotFormatException("PHD flag FLAG_ALL_OBJECTS_HASHED (per-object hash code) is set, "
                    + "adding an extra short per record; unverified format variant is not supported.");
        }
        wordSize = (flags & PhdTags.FLAG_64BIT) != 0 ? 8 : 4;
        in.setWordSize(wordSize);
        result.phdVersion = version;

        int tag = in.u1();
        if (tag != PhdTags.HEADER_START) {
            throw new SnapshotFormatException("Expected PHD header start tag "
                    + PhdTags.HEADER_START + ", got " + tag);
        }
        for (;;) {
            int headerTag = in.u1();
            if (headerTag == PhdTags.HEADER_END) {
                break;
            }
            if (headerTag == PhdTags.HEADER_JVM_VERSION) {
                result.jvmVersion = in.utf();
                continue;
            }
            throw new SnapshotFormatException("Unknown PHD header record tag " + headerTag
                    + " at file offset " + (in.position() - 1)
                    + "; header record has no length field and cannot be skipped.");
        }
        int bodyTag = in.u1();
        if (bodyTag != PhdTags.BODY_START) {
            throw new SnapshotFormatException("Expected PHD body start tag "
                    + PhdTags.BODY_START + ", got " + bodyTag);
        }
    }

    // ---------------- Shared Two-Pass Record Scanner ----------------

    /**
     * Scans all body object records; shared by pass 1 and pass 2 so both passes decode identical
     * variable-width fields without risk of drift.
     *
     * @param second true in pass 2 (emits edges and objects), false in pass 1 (assigns IDs and collects classes)
     */
    private void scan(PhdInput in, boolean second) throws IOException {
        long[] classCache = new long[PhdTags.CLASS_CACHE_SIZE];
        int cachePos = 0;
        long address = 0;
        expectedIndex = 0;

        for (;;) {
            long recordAt = in.position();
            int tag = in.u1();
            if (tag == PhdTags.TAG_END) {
                long trailing = in.fileSize() - in.position();
                if (trailing != 0 && !second) {
                    log.accept("  Warning: " + trailing
                            + " trailing bytes remain after PHD end tag");
                }
                return;
            }
            if ((tag & PhdTags.MASK_SHORT_OBJECT) != 0) {
                // Short object record resolves its class via the 4-slot class cache
                int cacheIndex = (tag >>> 5) & 3;
                int refCount = (tag >>> 3) & 3;
                int gapWidth = (tag >>> 2) & 1;
                int refWidth = tag & 3;
                address += in.signed(gapWidth) * WORD_UNIT_BYTES;
                instance(in, second, address, classCache[cacheIndex], refCount, refWidth);
            } else if ((tag & PhdTags.MASK_MEDIUM_OBJECT) != 0) {
                int refCount = (tag >>> 3) & 7;
                int gapWidth = (tag >>> 2) & 1;
                int refWidth = tag & 3;
                address += in.signed(gapWidth) * WORD_UNIT_BYTES;
                long classAddress = in.word();
                classCache[cachePos] = classAddress;
                cachePos = (cachePos + 1) % PhdTags.CLASS_CACHE_SIZE;
                instance(in, second, address, classAddress, refCount, refWidth);
            } else if ((tag & PhdTags.MASK_PRIMITIVE_ARRAY) != 0) {
                int elementType = (tag >>> 2) & 7;
                int width = tag & 3;
                address += in.signed(width) * WORD_UNIT_BYTES;
                long length = in.signed(width);
                long sizeBytes = (long) in.i4() * WORD_UNIT_BYTES;   // v6 trailing array size in 32-bit words
                primitiveArray(second, address, elementType, length, sizeBytes);
            } else {
                switch (tag) {
                    case PhdTags.TAG_LONG_OBJECT: {
                        int recordFlags = in.u1();
                        int gapWidth = (recordFlags >>> 6) & 3;
                        int refWidth = (recordFlags >>> 4) & 3;
                        boolean hashedAndMoved = ((recordFlags >>> 1) & 1) != 0;
                        address += in.signed(gapWidth) * WORD_UNIT_BYTES;
                        long classAddress = in.word();
                        classCache[cachePos] = classAddress;
                        cachePos = (cachePos + 1) % PhdTags.CLASS_CACHE_SIZE;
                        if (hashedAndMoved) {
                            in.i4();                    // moved object hash code (unused)
                        }
                        int refCount = checkRefCount(in.i4(), "Long object record", recordAt);
                        instance(in, second, address, classAddress, refCount, refWidth);
                        break;
                    }
                    case PhdTags.TAG_OBJECT_ARRAY:
                    case PhdTags.TAG_OBJECT_ARRAY_OLD: {
                        int recordFlags = in.u1();
                        int gapWidth = (recordFlags >>> 6) & 3;
                        int refWidth = (recordFlags >>> 4) & 3;
                        boolean hashedAndMoved = ((recordFlags >>> 1) & 1) != 0;
                        address += in.signed(gapWidth) * WORD_UNIT_BYTES;
                        long elementClassAddress = in.word();
                        if (hashedAndMoved) {
                            in.i4();
                        }
                        int refCount = checkRefCount(in.i4(), "Object array record", recordAt);
                        if (tag == PhdTags.TAG_OBJECT_ARRAY_OLD && !second) {
                            result.oldObjectArrayRecords++;
                        }
                        // Element reference deltas precede the trailing trueLength and sizeWords ints.
                        objectArray(in, second, address, elementClassAddress, refCount, refWidth,
                                tag == PhdTags.TAG_OBJECT_ARRAY);
                        break;
                    }
                    case PhdTags.TAG_CLASS: {
                        int recordFlags = in.u1();
                        int gapWidth = (recordFlags >>> 6) & 3;
                        int refWidth = (recordFlags >>> 4) & 3;
                        boolean hashedAndMoved = ((recordFlags >>> 3) & 1) != 0;
                        address += in.signed(gapWidth) * WORD_UNIT_BYTES;
                        int instanceSize = in.i4();
                        if (hashedAndMoved) {
                            in.i4();
                        }
                        long superAddress = in.word();
                        String name = in.utf();
                        int staticCount = checkRefCount(in.i4(), "Static references of class " + name,
                                recordAt);
                        classRecord(in, second, address, superAddress, instanceSize, name,
                                staticCount, refWidth);
                        break;
                    }
                    case PhdTags.TAG_LONG_PRIMITIVE_ARRAY: {
                        int recordFlags = in.u1();
                        int elementType = (recordFlags >>> 5) & 7;
                        // 1-bit width flag: 0 = 1 byte, 1 = full machine word
                        int width = ((recordFlags >>> 4) & 1) == 0 ? 0 : (wordSize == 8 ? 3 : 2);
                        boolean hashedAndMoved = ((recordFlags >>> 1) & 1) != 0;
                        address += in.signed(width) * WORD_UNIT_BYTES;
                        long length = in.signed(width);
                        if (hashedAndMoved) {
                            in.i4();
                        }
                        long sizeBytes = (long) in.i4() * WORD_UNIT_BYTES;
                        if (!second) {
                            result.longPrimitiveArrayRecords++;
                        }
                        primitiveArray(second, address, elementType, length, sizeBytes);
                        break;
                    }
                    default:
                        throw new SnapshotFormatException("Unknown PHD record tag 0x"
                                + Integer.toHexString(tag) + " at file offset " + recordAt
                                + "; PHD records carry no length prefix and cannot be skipped.");
                }
            }
        }
    }

    /** Tally of candidate array header sizes observed across primitive array records. */
    private final Map<Long, Long> arrayHeaderVotes = new HashMap<>();
    private long refWidth4Votes;
    private long refWidth8Votes;

    private static long align8(long size) {
        return (size + 7) & ~7L;
    }

    /** Selects the modal array header byte size observed during pass 1. */
    private void settleArrayHeader() {
        long best = 0;
        long bestVotes = 0;
        for (Map.Entry<Long, Long> e : arrayHeaderVotes.entrySet()) {
            if (e.getValue() > bestVotes) {
                bestVotes = e.getValue();
                best = e.getKey();
            }
        }
        result.arrayHeaderBytes = (int) best;
    }

    /**
     * Votes on 4-byte vs. 8-byte heap reference width from an object array's true length and
     * recorded byte size (requires {@code trueLength >= 8} so 8-byte alignment padding cannot mask
     * the difference).
     */
    private void voteReferenceWidth(long trueLength, long sizeBytes) {
        if (trueLength < 8 || result.arrayHeaderBytes <= 0) {
            return;
        }
        if (align8(result.arrayHeaderBytes + 4 * trueLength) == sizeBytes) {
            refWidth4Votes++;
        } else if (align8(result.arrayHeaderBytes + 8 * trueLength) == sizeBytes) {
            refWidth8Votes++;
        }
    }

    private void settleReferenceWidth() {
        if (refWidth4Votes == 0 && refWidth8Votes == 0) {
            return;
        }
        result.heapReferenceBytes = refWidth4Votes >= refWidth8Votes ? 4 : 8;
    }

    private static int checkRefCount(int count, String what, long recordAt) {
        if (count < 0 || count > SANE_REF_LIMIT) {
            throw new SnapshotFormatException(what + " reported " + count
                    + " references at file offset " + recordAt
                    + "; stream is likely desynchronized");
        }
        return count;
    }

    // ---------------- Per-Record Handlers ----------------

    private SnapshotWriter.HeapRefWriter refs;
    private int expectedIndex;

    private void instance(PhdInput in, boolean second, long address, long classAddress,
                          int refCount, int refWidth) throws IOException {
        int index = second ? beginObject(address) : -1;
        if (!second) {
            assignIndex(address);
            result.instanceRecords++;
        }
        long refStart = second ? refs.count() : 0;
        for (int i = 0; i < refCount; i++) {
            long delta = in.signed(refWidth);
            if (second && index >= 0) {
                emitEdge(address + delta * WORD_UNIT_BYTES, VlxFormat.REF_FIELD);
            }
        }
        if (!second || index < 0) {
            return;
        }
        PhdClass c = classes.get(classAddress);
        if (options.classRefs && c != null) {
            emitEdge(classAddress, VlxFormat.REF_CLASS);
        }
        long shallow = c != null ? c.instanceSize : 0;
        finishObject(index, vlxClassIdOf(c), shallow, refStart);
    }

    private void objectArray(PhdInput in, boolean second, long address, long elementClassAddress,
                             int refCount, int refWidth, boolean hasTrueLength) throws IOException {
        int index = second ? beginObject(address) : -1;
        if (!second) {
            assignIndex(address);
            result.objectArrayRecords++;
        }
        long refStart = second ? refs.count() : 0;
        for (int i = 0; i < refCount; i++) {
            long delta = in.signed(refWidth);
            if (second && index >= 0) {
                emitEdge(address + delta * WORD_UNIT_BYTES, VlxFormat.REF_ARRAY_ELEMENT);
            }
        }
        // trueLength includes null slots (which are omitted from the reference delta list) and
        // allows pass 2 to measure whether heap references are 4 or 8 bytes wide.
        long trueLength = hasTrueLength ? in.i4() : -1;
        long sizeBytes = (long) in.i4() * WORD_UNIT_BYTES;
        if (second) {
            voteReferenceWidth(trueLength, sizeBytes);
        }
        if (!second || index < 0) {
            return;
        }
        finishObject(index, objectArrayClassId(elementClassAddress), sizeBytes, refStart);
    }

    private void primitiveArray(boolean second, long address, int elementType, long length,
                                long sizeBytes) {
        if (!second) {
            assignIndex(address);
            result.primitiveArrayRecords++;
            // Measure array header size by subtracting 8-byte-aligned payload bytes from sizeBytes.
            long content = align8(length * PhdTags.PRIMITIVE_ELEMENT_BYTES[elementType]);
            long header = sizeBytes - content;
            if (header >= 0 && header < 256) {
                arrayHeaderVotes.merge(header, 1L, Long::sum);
            }
            return;
        }
        int index = beginObject(address);
        if (index < 0) {
            return;
        }
        finishObject(index, primitiveArrayClassId(elementType), sizeBytes, refs.count());
    }

    private void classRecord(PhdInput in, boolean second, long address, long superAddress,
                             int instanceSize, String name, int staticCount, int refWidth)
            throws IOException {
        int index = -1;
        if (second) {
            index = beginObject(address);
        } else {
            assignIndex(address);
            result.classRecords++;
            // Normalize dots to slashes in case any J9 variant emits dot-separated class names.
            PhdClass c = new PhdClass(address, superAddress, instanceSize, name.replace('.', '/'));
            if (classes.putIfAbsent(address, c) == null) {
                classOrder.add(c);
            }
        }
        long refStart = second ? refs.count() : 0;
        for (int i = 0; i < staticCount; i++) {
            long delta = in.signed(refWidth);
            if (second && index >= 0) {
                emitEdge(address + delta * WORD_UNIT_BYTES, VlxFormat.REF_STATIC_FIELD);
            }
        }
        if (!second || index < 0) {
            return;
        }
        PhdClass c = classes.get(address);
        if (c != null && c.superAddress != 0) {
            emitEdge(c.superAddress, VlxFormat.REF_SUPERCLASS);
        }
        objFlags[index] |= HeapGraph.FLAG_CLASS;
        finishObject(index, vlxClassIdOf(c), classObjectShallow, refStart);
    }

    // ---------------- Object Indexing & Emission ----------------

    private void assignIndex(long address) {
        if (address == 0) {
            return;
        }
        if (objectIds.putIfAbsent(address, nextObjectIndex) == -1) {
            nextObjectIndex++;
        }
    }

    /**
     * Verifies that {@code address} matches the sequential index assigned during pass 1.
     *
     * <p>Returns -1 if this address was already emitted earlier in pass 2, signaling the caller to
     * consume the record fields without emitting duplicate graph entries.
     */
    private int beginObject(long address) {
        int index = objectIds.get(address);
        if (index < 0) {
            throw new SnapshotFormatException("Pass 2 encountered object address 0x"
                    + Long.toHexString(address) + " not seen in pass 1");
        }
        if (index < expectedIndex) {
            result.duplicateObjects++;
            return -1;
        }
        if (index != expectedIndex) {
            throw new SnapshotFormatException("Object order mismatch between pass 1 and pass 2: expected index "
                    + expectedIndex + ", got " + index);
        }
        expectedIndex++;
        return index;
    }

    private void finishObject(int index, int vlxClassId, long shallow, long refStart) {
        objClassId[index] = vlxClassId;
        // Clamp shallow size to [0, 0xFFFFFFFFL] so negative bogus ints never wrap into multi-GB unsigned sizes.
        objShallow[index] = (int) Math.max(0, Math.min(shallow, 0xFFFFFFFFL));
        objRefCount[index] = (int) (refs.count() - refStart);
        result.totalShallowSize += objShallow[index] & 0xFFFFFFFFL;
    }

    /**
     * Emits a strong reference edge with an empty field name (PHD omits field names and referent metadata).
     */
    private void emitEdge(long targetAddress, int kind) throws IOException {
        if (targetAddress == 0) {
            return;
        }
        int target = objectIds.get(targetAddress);
        if (target < 0) {
            result.danglingRefs++;
            if (debug && danglingReported < 20) {
                danglingReported++;
                log.accept(String.format("  Dropped dangling reference: kind %d, target 0x%x (missing from dump)",
                        kind, targetAddress));
            }
            return;
        }
        refs.add(target, kind, VlxFormat.REF_STRENGTH_STRONG, 0);
        // Synthetic REF_CLASS and REF_SUPERCLASS edges do not count as incoming heap references
        // when identifying unreferenced orphan roots.
        if (kind != VlxFormat.REF_CLASS && kind != VlxFormat.REF_SUPERCLASS) {
            hasIncoming[target >>> 6] |= 1L << (target & 63);
        }
    }

    // ---------------- Class Table ----------------

    private void buildClassTable() {
        for (PhdClass c : classOrder) {
            ensureVlxClass(c, 0);
        }
        PhdClass classClass = findClassByName("java/lang/Class");
        classObjectShallow = classClass == null ? 0 : classClass.instanceSize;
        if (classClass == null) {
            log.accept("  No java/lang/Class record found in dump; shallow size of "
                    + result.classRecords + " class objects defaults to 0");
        }
    }

    private PhdClass findClassByName(String name) {
        for (PhdClass c : classOrder) {
            if (name.equals(c.name)) {
                return c;
            }
        }
        return null;
    }

    private int ensureVlxClass(PhdClass c, int depth) {
        if (c.vlxClassId >= 0) {
            return c.vlxClassId;
        }
        // Guard recursion depth against malformed cyclic superclass chains.
        int superId = -1;
        PhdClass superClass = classes.get(c.superAddress);
        if (superClass != null && superClass != c && depth < 512) {
            superId = ensureVlxClass(superClass, depth + 1);
        }
        int flags = classFlags(c.name);
        // OpenJ9 writes non-size low pointer bits in TAG_CLASS.instanceSize for array classes; always store 0.
        long instanceSize = (flags & ClassTable.FLAG_ARRAY) != 0 ? 0 : c.instanceSize;
        // PHD does not record class loaders, so loader name is always empty.
        c.vlxClassId = writer.internClass(c.name, "", instanceSize, superId, flags);
        return c.vlxClassId;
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

    private int vlxClassIdOf(PhdClass c) {
        if (c == null) {
            result.objectsWithUnknownClass++;
            return unknownClassId();
        }
        return c.vlxClassId;
    }

    /**
     * Resolves or interns the array class ID for an object array whose element class is
     * {@code elementClassAddress} (e.g. {@code java/lang/Object} -> {@code [Ljava/lang/Object;}).
     */
    private int objectArrayClassId(long elementClassAddress) {
        PhdClass element = classes.get(elementClassAddress);
        if (element == null) {
            result.objectsWithUnknownClass++;
            return unknownClassId();
        }
        Integer cached = objectArrayClassIds.get(elementClassAddress);
        if (cached != null) {
            return cached;
        }
        String name = element.name.startsWith("[")
                ? "[" + element.name
                : "[L" + element.name + ";";
        int id = writer.internClass(name, "", 0, -1, classFlags(name));
        objectArrayClassIds.put(elementClassAddress, id);
        return id;
    }

    private final Map<Long, Integer> objectArrayClassIds = new HashMap<>();
    private final Map<Integer, Integer> primitiveArrayClassIds = new HashMap<>();

    /**
     * Resolves or interns the primitive array class ID for {@code elementType}. Calling
     * {@code internClass} deduplicates seamlessly if a {@code TAG_CLASS} record for the same array
     * type was already registered.
     */
    private int primitiveArrayClassId(int elementType) {
        Integer cached = primitiveArrayClassIds.get(elementType);
        if (cached != null) {
            return cached;
        }
        String name = PhdTags.PRIMITIVE_ARRAY_CLASS_NAMES[elementType];
        int id = writer.internClass(name, "", 0, -1,
                ClassTable.FLAG_ARRAY | ClassTable.FLAG_PRIMITIVE_ARRAY);
        primitiveArrayClassIds.put(elementType, id);
        return id;
    }

    private int unknownClassId = -1;

    /** Fallback class entry used when an object references a class address with no {@code TAG_CLASS} record. */
    private int unknownClassId() {
        if (unknownClassId < 0) {
            unknownClassId = writer.internClass("UnknownClass", "", 0, -1, 0);
        }
        return unknownClassId;
    }

    // ---------------- Inferred Roots ----------------

    private void allocateObjectArrays() {
        objClassId = new int[nextObjectIndex];
        objShallow = new int[nextObjectIndex];
        objRefCount = new int[nextObjectIndex];
        objFlags = new byte[nextObjectIndex];
        hasIncoming = new long[(nextObjectIndex + 63) >>> 6];
    }

    /** Infers GC roots from loaded class objects and (when enabled) unreferenced live objects. */
    private void markRoots() {
        for (int i = 0; i < nextObjectIndex; i++) {
            if ((objFlags[i] & HeapGraph.FLAG_CLASS) != 0) {
                objFlags[i] |= HeapGraph.FLAG_GC_ROOT;
                result.classRoots++;
            } else if (options.orphanRoots && (hasIncoming[i >>> 6] & (1L << (i & 63))) == 0) {
                objFlags[i] |= HeapGraph.FLAG_GC_ROOT;
                result.orphanRoots++;
            }
        }
        result.rootCount = result.classRoots + result.orphanRoots;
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
            for (int i = 0; i < nextObjectIndex; i++) {
                if ((objFlags[i] & HeapGraph.FLAG_GC_ROOT) == 0) {
                    continue;
                }
                // Class objects use ROOT_STICKY_CLASS; inferred orphan roots use ROOT_UNKNOWN.
                int type = (objFlags[i] & HeapGraph.FLAG_CLASS) != 0
                        ? VlxFormat.ROOT_STICKY_CLASS : VlxFormat.ROOT_UNKNOWN;
                out.add(i, type, -1, -1);
            }
        }
    }

    private void writeMeta() {
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("import.source", "phd");
        meta.put("import.file", source.getFileName().toString());
        meta.put("import.phdVersion", Integer.toString(result.phdVersion));
        meta.put("import.phdWordSize", Integer.toString(wordSize));
        meta.put("import.jvmVersion", result.jvmVersion);
        meta.put("import.objectCount", Long.toString(nextObjectIndex));
        meta.put("import.refCount", Long.toString(result.refCount));
        meta.put("import.rootCount", Long.toString(result.rootCount));
        meta.put("import.classCount", Long.toString(classes.size()));
        meta.put("import.danglingRefs", Long.toString(result.danglingRefs));
        meta.put("import.arrayHeaderBytes", Integer.toString(result.arrayHeaderBytes));
        meta.put("import.heapReferenceBytes", Integer.toString(result.heapReferenceBytes));
        // Document inferred GC roots and uniform strong reference treatment in snapshot metadata.
        meta.put("import.rootsInferred", "true");
        meta.put("import.rootsInferredHow",
                result.classRoots + " class objects and " + result.orphanRoots
                        + " unreferenced objects; PHD does not record GC roots");
        meta.put("import.refStrength", "All references treated as strong; PHD omits field names so referent slots cannot be identified");
        meta.put("heap.shallowTotal", Long.toString(result.totalShallowSize));
        meta.put("sampler.kind", "PHD import (heap only, no CPU samples)");
        writer.putMeta(meta);
    }
}
