package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.store.AccessHint;
import io.vlinx.profiler.engine.store.IntVector;
import io.vlinx.profiler.engine.store.LongVector;
import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.engine.store.WorkArrays;
import io.vlinx.profiler.snapshot.HeapGraph;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Persists computed {@link DominatorTree} results beside a snapshot file so reopening the same
 * snapshot skips full graph computation.
 *
 * <h2>Purpose</h2>
 *
 * <p>Computing a Dominator Tree takes milliseconds on small heaps but minutes on tens of millions
 * of objects, while leak investigations routinely reopen the same snapshot across sessions. Like
 * JProfiler, we store cached analysis files in a sibling {@code <snapshot>.analysis/} directory.
 *
 * <h2>Stored Payload</h2>
 *
 * <p>Stores two arrays: immediate dominator (4 bytes/object) and Retained Size (8 bytes/object),
 * totaling 12 bytes per object (1.2 GB for 100M objects). The CSR child index is omitted to avoid
 * doubling cache size and is rebuilt lazily on demand when tree nodes are expanded.
 *
 * <h2>Cache Validation</h2>
 *
 * <p>Serving stale data is far worse than recomputing. A cache file is accepted only if all four
 * checks pass:
 *
 * <ol>
 *   <li><b>Snapshot unchanged:</b> file size, last-modified timestamp, and content hash match
 *       {@link SnapshotFingerprint}.</li>
 *   <li><b>Format version matches:</b> {@link #FORMAT_VERSION}.</li>
 *   <li><b>Algorithm version matches:</b> {@link #ALGORITHM_VERSION}.</li>
 *   <li><b>Reference strength options match:</b> {@link RetainedOptions} bitmask (also encoded in
 *       the cache filename so multiple option combinations coexist).</li>
 * </ol>
 *
 * <p>Writes go to a PID/thread-scoped temporary file with a trailing magic marker, {@code fsync},
 * and atomic rename so interrupted writes are never mistaken for complete files.
 *
 * <h2>Cache Location</h2>
 *
 * <p>Defaults to {@code <snapshot>.analysis/} next to the snapshot, falling back to
 * {@code java.io.tmpdir/vlx-analysis/} when the snapshot directory is read-only. Override via
 * {@code -Dvlx.engine.analysisCacheDir=<path>} or disable via {@code -Dvlx.engine.analysisCache=off}.
 */
public final class DominatorTreeCache {

    /** Binary file layout version; increment whenever byte offsets or layout change. */
    public static final int FORMAT_VERSION = 1;

    /**
     * Dominator Tree algorithm version; increment whenever any change alters computed dominators
     * or Retained Sizes for an identical snapshot.
     */
    public static final int ALGORITHM_VERSION = 1;

    public static final String CACHE_SWITCH_PROPERTY = "vlx.engine.analysisCache";
    public static final String CACHE_DIR_PROPERTY = "vlx.engine.analysisCacheDir";

    /** Sibling cache directory suffix (matching JProfiler's {@code .analysis} convention). */
    public static final String DIRECTORY_SUFFIX = ".analysis";

    private static final long MAGIC = 0x5254_4D4F_4458_4C56L;   // "VLXDOMTR" little-endian
    private static final long TRAILER = 0x444E_4D4F_4458_4C56L; // "VLXDOMND" little-endian
    private static final int HEADER_BYTES = 72;
    private static final int TRAILER_BYTES = 8;

    /** Sequential I/O transfer buffer size (1 MB). */
    private static final int IO_BUFFER_BYTES = 1 << 20;

    private DominatorTreeCache() {
    }

    // ---------------- Inspection ----------------

    /** Cache availability outcome and invalidation reason. */
    public enum CacheState {
        HIT("Cache hit"),
        DISABLED("Cache disabled"),
        ABSENT("Cache not found"),
        SNAPSHOT_CHANGED("Snapshot changed"),
        VERSION_MISMATCH("Cache version mismatch"),
        OPTIONS_MISMATCH("Reference strength options mismatch"),
        BROKEN("Cache file incomplete or unreadable");

        private final String text;

        CacheState(String text) {
            this.text = text;
        }

        public boolean usable() {
            return this == HIT;
        }

        @Override
        public String toString() {
            return text;
        }
    }

    /** Cache inspection result pairing {@link CacheState} with a human-readable diagnostic detail. */
    public record Lookup(CacheState state, String detail) {

        @Override
        public String toString() {
            return detail == null || detail.isEmpty() ? state.toString() : state + ": " + detail;
        }
    }

    /** Returns whether the analysis cache is enabled. */
    public static boolean enabled() {
        String value = System.getProperty(CACHE_SWITCH_PROPERTY);
        return value == null || !(value.equalsIgnoreCase("off")
                || value.equalsIgnoreCase("false") || value.equals("0"));
    }

    /** Resolves the cache directory for {@code snapshot} (the directory may not exist yet). */
    public static Path directoryOf(Path snapshot) {
        Path override = cacheDirOverride();
        if (override != null) {
            String id;
            try {
                id = SnapshotFingerprint.of(snapshot).shortId();
            } catch (IOException e) {
                id = "unknown";
            }
            return override.resolve(snapshot.getFileName() + "-" + id + DIRECTORY_SUFFIX);
        }
        Path beside = snapshot.toAbsolutePath()
                .resolveSibling(snapshot.getFileName() + DIRECTORY_SUFFIX);
        if (Files.isWritable(beside) || parentWritable(beside)) {
            return beside;
        }
        // Fall back to java.io.tmpdir when the snapshot resides on a read-only mount or directory.
        String id;
        try {
            id = SnapshotFingerprint.of(snapshot).shortId();
        } catch (IOException e) {
            id = "unknown";
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "vlx-analysis",
                snapshot.getFileName() + "-" + id + DIRECTORY_SUFFIX);
    }

    private static Path cacheDirOverride() {
        String value = System.getProperty(CACHE_DIR_PROPERTY);
        return value == null || value.isBlank() ? null : Path.of(value.trim());
    }

    private static boolean parentWritable(Path path) {
        Path parent = path.getParent();
        return parent != null && Files.isWritable(parent);
    }

    /**
     * Resolves the cache file path for {@code snapshot} and {@code options}.
     *
     * <p>Reference strength options are encoded in the filename so multiple option sets coexist,
     * while format/algorithm versions live in the header so upgraded versions overwrite stale files.
     */
    public static Path fileOf(Path snapshot, RetainedOptions options) {
        RetainedOptions opts = options == null ? RetainedOptions.STRONG_ONLY : options;
        return directoryOf(snapshot).resolve("dominator-s" + opts.mask() + ".bin");
    }

    /** Validates whether a usable cache file exists without loading the full vectors. */
    public static Lookup inspect(Path snapshot, RetainedOptions options) {
        RetainedOptions opts = options == null ? RetainedOptions.STRONG_ONLY : options;
        if (!enabled()) {
            return new Lookup(CacheState.DISABLED, CACHE_SWITCH_PROPERTY + " is set to off");
        }
        Path file = fileOf(snapshot, opts);
        if (!Files.isReadable(file)) {
            return new Lookup(CacheState.ABSENT, file.toString());
        }
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            return checkHeader(ch, snapshot, opts, readHeader(ch));
        } catch (IOException e) {
            return new Lookup(CacheState.BROKEN, e.toString());
        }
    }

    // ---------------- Primary Entry Points ----------------

    /**
     * Loads the cached {@link DominatorTree} if valid; otherwise computes and stores it.
     *
     * <p>Cache read/write failures never propagate exceptions to callers—any cache problem falls
     * back transparently to fresh computation.
     *
     * @param snapshot snapshot file used to locate the cache and verify its fingerprint
     */
    public static DominatorTree open(HeapGraph graph, Path snapshot, StorageMode mode,
                                     RetainedOptions options) {
        RetainedOptions opts = options == null ? RetainedOptions.STRONG_ONLY : options;
        DominatorTree cached = load(graph, snapshot, mode, opts);
        if (cached != null) {
            return cached;
        }
        DominatorTree tree = DominatorTree.compute(graph, mode, opts);
        store(tree, snapshot, opts);
        return tree;
    }

    /** Opens or computes a {@link DominatorTree} with automatic storage mode and strong-only references. */
    public static DominatorTree open(HeapGraph graph, Path snapshot) {
        return open(graph, snapshot, StorageMode.AUTO, RetainedOptions.STRONG_ONLY);
    }

    /**
     * Loads a cached {@link DominatorTree} without computing on miss; returns {@code null} if
     * unavailable or invalid.
     */
    public static DominatorTree load(HeapGraph graph, Path snapshot, StorageMode mode,
                                     RetainedOptions options) {
        RetainedOptions opts = options == null ? RetainedOptions.STRONG_ONLY : options;
        if (!enabled()) {
            return null;
        }
        Path file = fileOf(snapshot, opts);
        if (!Files.isReadable(file)) {
            return null;
        }
        long start = System.nanoTime();
        WorkArrays arrays = null;
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            ByteBuffer header = readHeader(ch);
            if (!checkHeader(ch, snapshot, opts, header).state().usable()) {
                return null;
            }
            int objectCount = header.getInt(20);
            if (objectCount != graph.objectCount()) {
                // Mismatched object count despite fingerprint match indicates corrupt cache metadata.
                return null;
            }
            arrays = WorkArrays.open(objectCount, mode);
            IntVector idom = arrays.ints("idom", objectCount, AccessHint.SEQUENTIAL);
            LongVector retained = arrays.longs("retained", objectCount, AccessHint.SEQUENTIAL);
            readInts(ch, HEADER_BYTES, idom, objectCount);
            readLongs(ch, HEADER_BYTES + 4L * objectCount, retained, objectCount);
            idom.hint(AccessHint.RANDOM);
            retained.hint(AccessHint.RANDOM);

            long millis = (System.nanoTime() - start) / 1_000_000;
            String report = String.format("    %-20s %,8d ms (%,d bytes)%n",
                    "Read cache", millis, Files.size(file));
            DominatorTree tree = DominatorTree.fromArrays(objectCount, arrays, idom, retained,
                    header.getLong(48), header.getInt(56), header.getInt(60), opts, report);
            arrays = null;   // Ownership transferred to DominatorTree
            return tree;
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (arrays != null) {
                arrays.close();
            }
        }
    }

    /**
     * Persists a computed {@link DominatorTree} via temporary file, {@code fsync}, and atomic move.
     * Returns {@code false} without throwing if writing fails.
     */
    public static boolean store(DominatorTree tree, Path snapshot, RetainedOptions options) {
        RetainedOptions opts = options == null ? RetainedOptions.STRONG_ONLY : options;
        if (!enabled() || tree.fromCache()) {
            return false;
        }
        Path file = fileOf(snapshot, opts);
        // Include both PID and thread ID so concurrent sessions within the same JVM do not clobber one temp file.
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp-"
                + ProcessHandle.current().pid() + "-" + Thread.currentThread().threadId());
        try {
            Files.createDirectories(file.getParent());
            SnapshotFingerprint fp = SnapshotFingerprint.of(snapshot);
            int n = tree.objectCount();
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                writeFully(ch, 0, buildHeader(tree, fp, opts));
                synchronized (tree) {
                    writeInts(ch, HEADER_BYTES, tree.idomVector(), n);
                    writeLongs(ch, HEADER_BYTES + 4L * n, tree.retainedVector(), n);
                }
                ByteBuffer trailer = ByteBuffer.allocate(TRAILER_BYTES)
                        .order(ByteOrder.LITTLE_ENDIAN);
                trailer.putLong(0, TRAILER);
                writeFully(ch, HEADER_BYTES + 12L * n, trailer);
                ch.force(true);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException | RuntimeException e) {
            deleteQuietly(tmp);
            return false;
        }
    }

    /** Deletes all cached analysis files associated with {@code snapshot}. */
    public static void invalidate(Path snapshot) {
        Path dir = directoryOf(snapshot);
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (var entries = Files.list(dir)) {
            for (Path p : entries.toList()) {
                deleteQuietly(p);
            }
        } catch (IOException ignored) {
            // Leftover files will fail validation on next open if deletion was blocked.
        }
        deleteQuietly(dir);
    }

    /** Returns the size in bytes of the cache file for {@code snapshot} and {@code options}, or 0 if absent. */
    public static long sizeOf(Path snapshot, RetainedOptions options) {
        try {
            return Files.size(fileOf(snapshot, options));
        } catch (IOException e) {
            return 0;
        }
    }

    // ---------------- Header & Validation ----------------

    private static ByteBuffer buildHeader(DominatorTree tree, SnapshotFingerprint fp,
                                          RetainedOptions options) {
        ByteBuffer h = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        h.putLong(0, MAGIC);
        h.putInt(8, FORMAT_VERSION);
        h.putInt(12, ALGORITHM_VERSION);
        h.putInt(16, options.mask());
        h.putInt(20, tree.objectCount());
        h.putLong(24, fp.sizeBytes());
        h.putLong(32, fp.lastModifiedMillis());
        h.putLong(40, fp.contentHash());
        h.putLong(48, tree.totalReachableSize());
        h.putInt(56, tree.reachableCount());
        h.putInt(60, tree.iterationPasses());
        h.putLong(64, 0L);
        return h;
    }

    private static ByteBuffer readHeader(FileChannel ch) throws IOException {
        ByteBuffer h = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        readFully(ch, 0, h);
        return h;
    }

    /** Verifies magic bytes, versions, reference strength mask, completeness, and snapshot fingerprint. */
    private static Lookup checkHeader(FileChannel ch, Path snapshot, RetainedOptions options,
                                      ByteBuffer h) throws IOException {
        if (h.getLong(0) != MAGIC) {
            return new Lookup(CacheState.BROKEN, "invalid header magic");
        }
        int format = h.getInt(8);
        int algorithm = h.getInt(12);
        if (format != FORMAT_VERSION || algorithm != ALGORITHM_VERSION) {
            return new Lookup(CacheState.VERSION_MISMATCH, String.format(
                    "cached format %d/algorithm %d, current format %d/algorithm %d",
                    format, algorithm, FORMAT_VERSION, ALGORITHM_VERSION));
        }
        int mask = h.getInt(16);
        if (mask != options.mask()) {
            return new Lookup(CacheState.OPTIONS_MISMATCH, String.format(
                    "cached for %s, requested %s",
                    RetainedOptions.ofMask(mask), options));
        }
        int objectCount = h.getInt(20);
        if (objectCount < 0) {
            return new Lookup(CacheState.BROKEN, "negative object count: " + objectCount);
        }
        long expectedBytes = HEADER_BYTES + 12L * objectCount + TRAILER_BYTES;
        if (ch.size() != expectedBytes) {
            return new Lookup(CacheState.BROKEN, String.format(
                    "expected %,d bytes, actual %,d bytes", expectedBytes, ch.size()));
        }
        ByteBuffer trailer = ByteBuffer.allocate(TRAILER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        readFully(ch, expectedBytes - TRAILER_BYTES, trailer);
        if (trailer.getLong(0) != TRAILER) {
            return new Lookup(CacheState.BROKEN, "invalid trailer magic (interrupted write)");
        }

        SnapshotFingerprint now = SnapshotFingerprint.of(snapshot);
        if (h.getLong(24) != now.sizeBytes()) {
            return new Lookup(CacheState.SNAPSHOT_CHANGED, String.format(
                    "snapshot size changed from %,d to %,d bytes", h.getLong(24), now.sizeBytes()));
        }
        if (h.getLong(32) != now.lastModifiedMillis()) {
            return new Lookup(CacheState.SNAPSHOT_CHANGED, "snapshot last-modified timestamp changed");
        }
        if (h.getLong(40) != now.contentHash()) {
            return new Lookup(CacheState.SNAPSHOT_CHANGED, "snapshot content hash changed");
        }
        return new Lookup(CacheState.HIT, "");
    }

    // ---------------- Sequential Vector I/O ----------------

    private static void writeInts(FileChannel ch, long position, IntVector v, int count)
            throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(IO_BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        long at = position;
        int i = 0;
        while (i < count) {
            buf.clear();
            while (i < count && buf.remaining() >= 4) {
                buf.putInt(v.get(i++));
            }
            buf.flip();
            int bytes = buf.remaining();
            writeFullyFlipped(ch, at, buf);
            at += bytes;
        }
    }

    private static void writeLongs(FileChannel ch, long position, LongVector v, int count)
            throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(IO_BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        long at = position;
        int i = 0;
        while (i < count) {
            buf.clear();
            while (i < count && buf.remaining() >= 8) {
                buf.putLong(v.get(i++));
            }
            buf.flip();
            int bytes = buf.remaining();
            writeFullyFlipped(ch, at, buf);
            at += bytes;
        }
    }

    private static void readInts(FileChannel ch, long position, IntVector v, int count)
            throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(IO_BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        long at = position;
        int i = 0;
        while (i < count) {
            int want = (int) Math.min((long) IO_BUFFER_BYTES, 4L * (count - i));
            buf.clear();
            buf.limit(want);
            readFullyFlipped(ch, at, buf);
            at += want;
            while (buf.remaining() >= 4) {
                v.set(i++, buf.getInt());
            }
        }
    }

    private static void readLongs(FileChannel ch, long position, LongVector v, int count)
            throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(IO_BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        long at = position;
        int i = 0;
        while (i < count) {
            int want = (int) Math.min((long) IO_BUFFER_BYTES, 8L * (count - i));
            buf.clear();
            buf.limit(want);
            readFullyFlipped(ch, at, buf);
            at += want;
            while (buf.remaining() >= 8) {
                v.set(i++, buf.getLong());
            }
        }
    }

    private static void writeFully(FileChannel ch, long position, ByteBuffer buf)
            throws IOException {
        buf.clear();
        writeFullyFlipped(ch, position, buf);
    }

    private static void writeFullyFlipped(FileChannel ch, long position, ByteBuffer buf)
            throws IOException {
        long at = position;
        while (buf.hasRemaining()) {
            at += ch.write(buf, at);
        }
    }

    private static void readFully(FileChannel ch, long position, ByteBuffer buf)
            throws IOException {
        buf.clear();
        readFullyFlipped(ch, position, buf);
    }

    private static void readFullyFlipped(FileChannel ch, long position, ByteBuffer buf)
            throws IOException {
        long at = position;
        while (buf.hasRemaining()) {
            int read = ch.read(buf, at);
            if (read < 0) {
                throw new IOException("Unexpected EOF in cache file at offset " + at
                        + " (" + buf.remaining() + " bytes remaining)");
            }
            at += read;
        }
        buf.flip();
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Best-effort cleanup; leftover files do not affect correctness.
        }
    }
}
