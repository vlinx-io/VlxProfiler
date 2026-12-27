package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.FrameCodec;
import io.vlinx.profiler.protocol.HeapChunk;
import io.vlinx.profiler.server.Log;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Stages chunked heap dumps streamed from the agent onto disk and exposes them only once complete.
 *
 * <h2>Why stage on disk instead of holding in memory</h2>
 *
 * <p>A heap with tens of millions of objects produces hundreds of megabytes of object and
 * reference tables. Writing chunks directly to staging files keeps only file streams in memory
 * while multiple snapshot sessions are open concurrently, streaming records one by one during
 * snapshot materialization.
 *
 * <h2>Two-phase commit</h2>
 *
 * <p><b>A partial heap dump must never be exposed.</b> A truncated object graph still looks
 * structurally valid: dominator trees and class histograms still compute, only with silently wrong
 * numbers. Incoming chunks are written to {@code .partial} files and atomically promoted only
 * when the {@code END} chunk arrives and all counts match; aborts or disconnects discard the
 * partial files while preserving any previously committed heap dump.
 */
public final class LiveHeapStaging implements AutoCloseable {

    /** Bytes per staged object record: classId, shallowSize, refStart, refCount, flags. */
    private static final int OBJECT_BYTES = 4 + 4 + 8 + 4 + 4;
    /** Bytes per staged reference edge: targetObjectId, packed refKind + fieldName index. */
    private static final int REF_BYTES = 4 + 4;

    /** Metadata and file handles of a fully committed heap dump. */
    public static final class Committed {
        public final Path objectsFile;
        public final Path refsFile;
        public final long objectCount;
        public final long refCount;
        public final int[] rootObjectIds;
        public final int[] rootTypes;
        public final int[] rootThreadIds;
        public final int[] rootStackIds;
        public final int[] primitiveObjectIds;
        public final int[] primitiveValues;
        public final long[] primitiveHashes;
        public final java.util.Map<Long, String> stringSamples;
        public final boolean refFieldNames;
        public final java.util.List<String> fieldNames;
        public final boolean marked;
        public final long newSinceMark;

        Committed(Path objectsFile, Path refsFile, long objectCount, long refCount,
                  int[] rootObjectIds, int[] rootTypes, int[] rootThreadIds, int[] rootStackIds,
                  int[] primitiveObjectIds, int[] primitiveValues, long[] primitiveHashes,
                  boolean marked, long newSinceMark, boolean refFieldNames, java.util.List<String> fieldNames, java.util.Map<Long, String> stringSamples) {
            this.objectsFile = objectsFile;
            this.refsFile = refsFile;
            this.objectCount = objectCount;
            this.refCount = refCount;
            this.rootObjectIds = rootObjectIds;
            this.rootTypes = rootTypes;
            this.rootThreadIds = rootThreadIds;
            this.rootStackIds = rootStackIds;
            this.primitiveObjectIds = primitiveObjectIds;
            this.primitiveValues = primitiveValues;
            this.primitiveHashes = primitiveHashes;
            this.stringSamples = java.util.Map.copyOf(stringSamples);
            this.refFieldNames = refFieldNames;
            this.fieldNames = java.util.List.copyOf(fieldNames);
            this.marked = marked;
            this.newSinceMark = newSinceMark;
        }
    }

    private final Path dir;
    private final String sessionId;

    // ---- In-flight heap transfer state ----
    private long transferId = -1;
    private long expectedObjects;
    private long expectedRefs;
    private long writtenObjects;
    private long writtenRefs;
    private final java.util.Map<Long, String> stringSamples = new java.util.LinkedHashMap<>();
    private boolean refFieldNames;
    private final java.util.Map<String, Integer> fieldNameIds = new java.util.LinkedHashMap<>();
    private int writtenRoots;
    private int writtenPrimitives;
    private boolean marked;
    private long newSinceMark;
    private DataOutputStream objectsOut;
    private DataOutputStream refsOut;
    private Path partialObjects;
    private Path partialRefs;
    private int[] roots = new int[0];
    private int[] rootTypes = new int[0];
    private int[] rootThreads = new int[0];
    private int[] rootStacks = new int[0];
    private int[] primitiveIds = new int[0];
    private int[] primitiveValues = new int[0];
    private long[] primitiveHashes = new long[0];

    /** Latest fully received and verified heap dump; remains available while a new dump streams in. */
    private volatile Committed committed;

    public LiveHeapStaging(Path dir, String sessionId) {
        this.dir = dir;
        this.sessionId = sessionId;
    }

    public Committed committed() {
        return committed;
    }

    /** Returns true while a heap dump transfer is in progress. */
    public synchronized boolean isReceiving() {
        return transferId >= 0;
    }

    /** Progress of the active heap transfer in permyriad (parts per 10,000), or 0 when idle. */
    public synchronized int progressPermyriad() {
        if (transferId < 0) {
            return 0;
        }
        long total = expectedObjects + expectedRefs;
        if (total <= 0) {
            return 0;
        }
        return (int) Math.min(10_000, (writtenObjects + writtenRefs) * 10_000 / total);
    }

    /**
     * Accepts a single heap chunk frame.
     *
     * <p>Any decoding or I/O failure aborts only the active heap transfer without propagating out
     * to tear down the live agent connection.
     */
    public synchronized void accept(byte[] payload) {
        try {
            FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
            int kind = c.varintAsInt();
            switch (kind) {
                case HeapChunk.KIND_BEGIN: begin(c, false); break;
                case HeapChunk.KIND_BEGIN_NAMED: begin(c, true); break;
                case HeapChunk.KIND_REFS_NAMED: refs(c, true); break;
                case HeapChunk.KIND_STRING_SAMPLES:
                    int n = c.varintAsInt();
                    if (transferId < 0) break;
                    if (n < 0 || n > 1024) throw new IOException("String sample chunk count out of bounds");
                    for (int i = 0; i < n; i++) {
                        long hash = c.varint();
                        String text = c.text();
                        if (stringSamples.size() >= 100_000) throw new IOException("String sample count out of bounds");
                        stringSamples.put(hash, text);
                    }
                    break;
                case HeapChunk.KIND_OBJECTS: objects(c); break;
                case HeapChunk.KIND_REFS: refs(c, false); break;
                case HeapChunk.KIND_ROOTS: rootsChunk(c); break;
                case HeapChunk.KIND_PRIMITIVES: primitives(c); break;
                case HeapChunk.KIND_END: end(c); break;
                case HeapChunk.KIND_ABORT: abort(c.varint(), c.text()); break;
                default: break;   // Ignore unknown chunk kinds for forward compatibility with newer agents.
            }
        } catch (IOException | RuntimeException e) {
            abort(transferId, "Error while receiving heap chunk: " + e.getMessage());
        }
    }

    private void begin(FrameCodec.Cursor c, boolean named) throws IOException {
        long objects = c.varint();
        long refs = c.varint();
        long rootCount = c.varint();
        long primitiveCount = c.varint();
        boolean isMarked = c.bool();
        long since = c.varint();
        long id = c.varint();
        boolean hasNames = named && c.bool();
        if (objects < 0 || refs < 0 || rootCount < 0 || primitiveCount < 0
                || rootCount > 10_000_000 || primitiveCount > 10_000_000)
            throw new IllegalArgumentException("Heap record count out of bounds");

        // Discard any incomplete previous transfer while leaving the committed heap untouched.
        discardPartial();

        Files.createDirectories(dir);
        partialObjects = dir.resolve("heap-" + sessionId + "-" + id + "-objects.partial");
        partialRefs = dir.resolve("heap-" + sessionId + "-" + id + "-refs.partial");
        objectsOut = new DataOutputStream(new BufferedOutputStream(
                Files.newOutputStream(partialObjects, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING), 1 << 16));
        refsOut = new DataOutputStream(new BufferedOutputStream(
                Files.newOutputStream(partialRefs, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING), 1 << 16));

        transferId = id;
        expectedObjects = objects;
        expectedRefs = refs;
        writtenObjects = 0;
        writtenRefs = 0;
        writtenRoots = 0;
        writtenPrimitives = 0;
        refFieldNames = hasNames;
        stringSamples.clear();
        fieldNameIds.clear();
        fieldNameIds.put("", 0);
        marked = isMarked;
        newSinceMark = since;
        roots = new int[(int) Math.min(rootCount, Integer.MAX_VALUE)];
        rootTypes = new int[roots.length];
        rootThreads = new int[roots.length];
        rootStacks = new int[roots.length];
        int primitives = (int) Math.min(primitiveCount, Integer.MAX_VALUE);
        primitiveIds = new int[primitives];
        primitiveValues = new int[primitives];
        primitiveHashes = new long[primitives];
        Log.info("Session {} started receiving heap: {} objects, {} references", sessionId, objects, refs);
    }

    private void objects(FrameCodec.Cursor c) throws IOException {
        if (objectsOut == null) {
            return;     // Trailing chunk after an aborted transfer without a BEGIN; ignore.
        }
        long first = c.varint();
        int count = c.varintAsInt();
        if (first != writtenObjects) {
            abort(transferId, "Object chunk offset mismatch: batch starts at " + first
                    + ", expected " + writtenObjects);
            return;
        }
        for (int i = 0; i < count; i++) {
            objectsOut.writeInt(c.varintAsInt());          // classId
            objectsOut.writeInt(c.varintAsInt());          // shallowSize
            objectsOut.writeLong(c.varint());              // refStart
            objectsOut.writeInt(c.varintAsInt());          // refCount
            objectsOut.writeInt(c.varintAsInt());          // flags
        }
        writtenObjects += count;
    }

    private void refs(FrameCodec.Cursor c, boolean named) throws IOException {
        if (refsOut == null) {
            return;
        }
        long first = c.varint();
        int count = c.varintAsInt();
        if (first != writtenRefs) {
            abort(transferId, "Reference chunk offset mismatch: batch starts at " + first
                    + ", expected " + writtenRefs);
            return;
        }
        for (int i = 0; i < count; i++) {
            refsOut.writeInt(c.varintAsInt());             // targetObjectId
            int packed = c.varintAsInt();
            if (named) {
                String name = c.text();
                Integer index = fieldNameIds.get(name);
                if (index == null) {
                    if (fieldNameIds.size() >= 0x1000000) throw new IOException("Heap field name count out of bounds");
                    index = fieldNameIds.size();
                    fieldNameIds.put(name, index);
                }
                packed = ((packed & 0xFF) << 24) | index;
            }
            refsOut.writeInt(packed);
        }
        writtenRefs += count;
    }

    private void rootsChunk(FrameCodec.Cursor c) {
        int first = c.varintAsInt();
        int count = c.varintAsInt();
        if (transferId < 0) return;
        if (first != writtenRoots || count < 0 || count > roots.length - first)
            throw new IllegalArgumentException("GC root chunk non-contiguous or out of bounds");
        writtenRoots += count;
        for (int i = 0; i < count; i++) {
            int at = first + i;
            int objectId = c.varintAsInt();
            int rootType = c.varintAsInt();
            int threadId = c.varintAsInt() - 1;
            int stackId = c.varintAsInt() - 1;
            if (at >= 0 && at < roots.length) {
                roots[at] = objectId;
                rootTypes[at] = rootType;
                rootThreads[at] = threadId;
                rootStacks[at] = stackId;
            }
        }
    }

    private void primitives(FrameCodec.Cursor c) {
        int first = c.varintAsInt();
        int count = c.varintAsInt();
        if (transferId < 0) return;
        if (first != writtenPrimitives || count < 0 || count > primitiveIds.length - first)
            throw new IllegalArgumentException("Primitive chunk non-contiguous or out of bounds");
        writtenPrimitives += count;
        for (int i = 0; i < count; i++) {
            int at = first + i;
            int objectId = c.varintAsInt();
            int value = c.varintAsInt();
            long hash = c.varint();
            if (at >= 0 && at < primitiveIds.length) {
                primitiveIds[at] = objectId;
                primitiveValues[at] = value;
                primitiveHashes[at] = hash;
            }
        }
    }

    private void end(FrameCodec.Cursor c) throws IOException {
        long id = c.varint();
        long reportedObjects = c.varint();
        if (id != transferId || objectsOut == null) {
            return;     // END chunk does not match the active transfer; ignore.
        }
        // Reconcile counts; any mismatch indicates lost data and requires discarding the whole dump.
        if (writtenObjects != expectedObjects || writtenObjects != reportedObjects
                || writtenRefs != expectedRefs || writtenRoots != roots.length
                || writtenPrimitives != primitiveIds.length) {
            abort(id, "Heap transfer count mismatch at end: expected " + expectedObjects
                    + " objects, end reported " + reportedObjects + ", received "
                    + writtenObjects + "; expected " + expectedRefs + " references, received "
                    + writtenRefs);
            return;
        }

        objectsOut.close();
        refsOut.close();
        objectsOut = null;
        refsOut = null;

        Path finalObjects = dir.resolve("heap-" + sessionId + "-objects.bin");
        Path finalRefs = dir.resolve("heap-" + sessionId + "-refs.bin");
        Committed previous = committed;
        Files.move(partialObjects, finalObjects,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.move(partialRefs, finalRefs, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        partialObjects = null;
        partialRefs = null;

        committed = new Committed(finalObjects, finalRefs, writtenObjects, writtenRefs,
                roots, rootTypes, rootThreads, rootStacks,
                primitiveIds, primitiveValues, primitiveHashes, marked, newSinceMark,
                refFieldNames, new java.util.ArrayList<>(fieldNameIds.keySet()), stringSamples);
        transferId = -1;
        Log.info("Session {} completed heap transfer: {} objects, {} references", sessionId,
                writtenObjects, writtenRefs);
        // Previous files are overwritten in place when paths match; delete only if distinct.
        if (previous != null && !previous.objectsFile.equals(finalObjects)) {
            deleteQuietly(previous.objectsFile);
            deleteQuietly(previous.refsFile);
        }
    }

    private void abort(long id, String reason) {
        if (transferId >= 0) {
            Log.info("Session {} aborted heap transfer ({}): {}. Previously committed heap remains intact",
                    sessionId, id, reason);
        }
        discardPartial();
    }

    private void discardPartial() {
        closeQuietly(objectsOut);
        closeQuietly(refsOut);
        objectsOut = null;
        refsOut = null;
        if (partialObjects != null) {
            deleteQuietly(partialObjects);
            partialObjects = null;
        }
        if (partialRefs != null) {
            deleteQuietly(partialRefs);
            partialRefs = null;
        }
        transferId = -1;
        writtenObjects = 0;
        writtenRefs = 0;
    }

    /** Streams staged object records one at a time during snapshot materialization. */
    public interface ObjectSink {
        void accept(int classId, long shallowSize, long refStart, int refCount, int flags)
                throws IOException;
    }

    public interface RefSink {
        void accept(int targetId, int refKind, int nameStrIdx) throws IOException;
    }

    public static void readObjects(Committed heap, ObjectSink sink) throws IOException {
        try (DataInputStream in = open(heap.objectsFile, OBJECT_BYTES)) {
            for (long i = 0; i < heap.objectCount; i++) {
                sink.accept(in.readInt(), in.readInt() & 0xFFFFFFFFL, in.readLong(),
                        in.readInt(), in.readInt());
            }
        }
    }

    public static void readRefs(Committed heap, RefSink sink) throws IOException {
        try (DataInputStream in = open(heap.refsFile, REF_BYTES)) {
            for (long i = 0; i < heap.refCount; i++) {
                int target = in.readInt();
                int kindAndName = in.readInt();
                // Staged layout preserves the packed 8-bit kind + 24-bit per-heap field-name index.
                sink.accept(target, (kindAndName >>> 24) & 0xFF, kindAndName & 0xFFFFFF);
            }
        }
    }

    private static DataInputStream open(Path file, int recordBytes) throws IOException {
        InputStream in = Files.newInputStream(file);
        return new DataInputStream(new java.io.BufferedInputStream(in, recordBytes * 4096));
    }

    @Override
    public synchronized void close() {
        discardPartial();
        Committed done = committed;
        committed = null;
        if (done != null) {
            deleteQuietly(done.objectsFile);
            deleteQuietly(done.refsFile);
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Exception ignored) {
            // Ignore close failure; the partial file is deleted right after.
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            Log.debug("Failed to delete heap staging file {}: {}", file, e.toString());
        }
    }
}
