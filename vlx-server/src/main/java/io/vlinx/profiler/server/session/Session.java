package io.vlinx.profiler.server.session;

import io.vlinx.profiler.server.Log;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.HeapPrimitives;
import io.vlinx.profiler.snapshot.SnapshotMeta;
import io.vlinx.profiler.snapshot.SnapshotReader;

import java.io.Closeable;
import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A profiling session: either an offline opened snapshot or a live connected agent.
 *
 * <p>Three concerns are coordinated here:
 *
 * <p>First, <b>thread safety</b>. {@link SnapshotReader} is explicitly not thread-safe: sections
 * are parsed and cached lazily on first access, so concurrent callers would parse the same section
 * twice or corrupt shared state. All operations touching the reader are serialized on {@link #lock}.
 * Requests against the same session queue up, which is acceptable because each analysis pass is a
 * hundred-millisecond CPU-bound task that would otherwise just contend for cores.
 *
 * <p>Second, <b>caching</b>. Computing the dominator tree on tens of millions of objects takes
 * several seconds, building a class histogram scans the entire object table, and constructing a
 * Call Tree walks every sample -- recomputing these on every UI page turn is unacceptable. The
 * cache combines {@link SoftReference} values with an explicit LRU bound: soft references allow
 * the GC to reclaim cached results under heap pressure before an OOM kills the server, while the
 * LRU bound prevents unbounded accumulation after cycling through many filter combinations.
 *
 * <p>Third, <b>hot-swappable backing data</b>. A live session periodically flushes accumulated
 * agent data into a fresh snapshot and swaps in a new reader so all analysis views work over live
 * data without special-casing. Swapping the reader must atomically clear both the soft cache and
 * registered closeable resources so stale results from the previous snapshot are never served as
 * current data. Reader swaps go exclusively through {@link #installReader}; see {@code LiveSession}
 * in the {@code live} package.
 */
public class Session implements Closeable {

    /** Maximum number of soft-cached entries. Call trees are cached per filter key; 16 covers typical back-and-forth UI switching. */
    private static final int CACHE_CAPACITY = 16;

    /** Fallible computation supplier; analysis engine methods throw checked {@link IOException}, which {@link java.util.function.Supplier} cannot propagate. */
    public interface Computation<T> {
        T get() throws Exception;
    }

    private final String id;
    private final String kind;
    /** Backing file path, or {@code null} for a live session that has not been saved to a snapshot yet. */
    private volatile Path path;
    /** File size and last-modified timestamp recorded at open time to detect whether the file was later overwritten by a re-recording. */
    private volatile long openedSize;
    private volatile long openedModifiedMillis;
    /** Non-final because live sessions swap in a new reader after each periodic flush; always mutate via {@link #installReader}. */
    private SnapshotReader reader;
    private SnapshotMeta meta;
    private final long openedAtMillis = System.currentTimeMillis();

    /** Monitor guarding all {@link SnapshotReader} and cache operations. */
    private final Object lock = new Object();

    /** Access-ordered LRU cache storing values behind {@link SoftReference}s. */
    private final Map<String, SoftReference<Object>> cache =
            new LinkedHashMap<>(CACHE_CAPACITY, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SoftReference<Object>> eldest) {
                    return size() > CACHE_CAPACITY;
                }
            };

    private volatile boolean closed;
    /** Strongly-referenced cached resources that must be explicitly closed with the session; see {@link #cachedCloseable}. */
    private final Map<String, AutoCloseable> closeables = new LinkedHashMap<>();

    protected Session(String id, String kind, Path path, SnapshotReader reader) {
        this.id = id;
        this.kind = kind;
        this.path = path;
        this.reader = reader;
        this.meta = reader == null ? null : reader.meta();
        if (path == null) {
            // Live sessions start without a file on disk; leave -1 so matchesFileOnDisk short-circuits.
            this.openedSize = -1;
            this.openedModifiedMillis = -1;
            return;
        }
        // Record file attributes at open time so subsequent open requests on the same path can detect overwrites.
        long size = -1;
        long modified = -1;
        try {
            size = Files.size(path);
            modified = Files.getLastModifiedTime(path).toMillis();
        } catch (IOException ignored) {
            // Leave -1 if attributes cannot be read so matchesFileOnDisk treats the file as changed and reopens.
        }
        this.openedSize = size;
        this.openedModifiedMillis = modified;
    }

    public String id() {
        return id;
    }

    /** Session kind: {@code snapshot} for an offline file, or {@code live} for a connected agent. */
    public String kind() {
        return kind;
    }

    /** Returns whether this session is backed by a live connected agent. */
    public boolean isLive() {
        return "live".equals(kind);
    }

    /**
     * Checks whether the file on disk still matches the file that was originally opened.
     *
     * <p>Comparison uses both file size and last-modified timestamp. Re-recording a snapshot over
     * the same file path and reopening it is a common workflow; matching by path alone would
     * silently serve stale analysis numbers from the previous recording.
     *
     * <p>If file attributes cannot be read (e.g., deleted or inaccessible), this returns
     * {@code false} so the caller reopens rather than serving stale data.
     */
    public boolean matchesFileOnDisk() {
        if (isLive() || path == null) {
            // Live session data comes from the connected agent, not from opening a file.
            // Saving a live session sets path to the exported file, which is an output artifact
            // rather than the session's data source, so checking file attributes is meaningless.
            return true;
        }
        try {
            return Files.size(path) == openedSize
                    && Files.getLastModifiedTime(path).toMillis() == openedModifiedMillis;
        } catch (IOException e) {
            return false;
        }
    }

    public Path path() {
        return path;
    }

    /**
     * Returns the on-disk location backing the current snapshot data.
     *
     * <p>Differs from {@link #path()} only for live sessions: {@code path()} reports the
     * user-visible saved snapshot file (which is {@code null} until explicitly saved), whereas
     * {@code storageFile()} provides a co-located file path for sidecar caches such as the
     * dominator tree cache (for a live session, its periodic temporary snapshot file).
     */
    public Path storageFile() {
        return path;
    }

    public long openedAtMillis() {
        return openedAtMillis;
    }

    public SnapshotMeta meta() {
        return meta;
    }

    /**
     * Returns the underlying reader directly. <b>Callers must synchronize on {@link #lock()}</b>;
     * prefer {@link #cached} where possible.
     *
     * <p>Overridden by live sessions to ensure the materialized snapshot is fresh before returning.
     */
    public SnapshotReader reader() {
        return reader;
    }

    /**
     * Replaces the underlying reader and discards the old reader along with all derived caches.
     *
     * <p>Live sessions call this periodically after materializing accumulated agent data into a
     * fresh temporary snapshot.
     *
     * <p><b>Caches must be cleared atomically with the swap.</b> Cached Call Trees, Dominator
     * Trees, and class histograms were computed from the previous snapshot; retaining them would
     * silently serve stale results, the same hazard guarded against in {@link SessionManager#open}.
     *
     * @param next the replacement reader (must not be {@code null})
     */
    protected void installReader(SnapshotReader next) {
        if (next == null) {
            throw new IllegalArgumentException("Replacement reader must not be null");
        }
        SnapshotReader old;
        synchronized (lock) {
            if (closed) {
                // Session is already closed; close the unused replacement reader immediately to avoid leaks.
                closeQuietly(next);
                return;
            }
            old = reader;
            reader = next;
            meta = next.meta();
            cache.clear();
            for (Map.Entry<String, AutoCloseable> entry : closeables.entrySet()) {
                try {
                    entry.getValue().close();
                } catch (Exception e) {
                    Log.error("Failed to close cached resource " + entry.getKey() + " while swapping reader", e);
                }
            }
            closeables.clear();
        }
        // Close the old reader outside the lock: unmapping large memory-mapped sections can block,
        // and there is no reason to stall concurrent readers of the new snapshot.
        if (old != null && old != next) {
            closeQuietly(old);
        }
    }

    /** Records the saved snapshot file path so the UI can display where the session was saved. */
    protected void path(Path file) {
        this.path = file;
    }

    private static void closeQuietly(SnapshotReader r) {
        try {
            r.close();
        } catch (IOException e) {
            Log.error("Failed to close snapshot reader", e);
        }
    }

    public Object lock() {
        return lock;
    }

    /** Returns the heap object graph, or {@code null} if this snapshot contains no heap dump. */
    public HeapGraph heapGraph() {
        // Use a lambda rather than reader::heapGraph: a method reference would capture the reader
        // reference before acquiring the lock, whereas live sessions may swap the reader and override
        // reader() dynamically.
        return cached("heap.graph", () -> reader().heapGraph());
    }

    /**
     * Returns recorded primitive field/array data, or an empty container if none was captured.
     *
     * <p>Cached via {@link #cached} rather than {@link #cachedCloseable} because {@link SnapshotReader}
     * owns and closes this resource itself; registering it in {@code closeables} would double-close it.
     */
    public HeapPrimitives heapPrimitives() {
        return cached("heap.primitives", () -> reader().heapPrimitives());
    }

    /**
     * Returns a cached computation result, computing and storing it under {@link #lock} on miss.
     *
     * <p>Holding the lock across computation prevents duplicate concurrent work for the same key:
     * when computing a dominator tree takes several seconds, a second request arriving mid-flight
     * waits for the first computation rather than running a redundant pass.
     */
    @SuppressWarnings("unchecked")
    public <T> T cached(String key, Computation<T> computation) {
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("Session " + id + " is closed");
            }
            SoftReference<Object> ref = cache.get(key);
            Object value = ref == null ? null : ref.get();
            if (value != null) {
                return (T) value;
            }
            if (ref != null) {
                Log.debug("Cache entry {} was reclaimed by GC; recomputing", key);
            }
            long startNanos = System.nanoTime();
            T computed;
            try {
                computed = computation.get();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("Failed to compute " + key + ": " + e.getMessage(), e);
            }
            long costMillis = (System.nanoTime() - startNanos) / 1_000_000;
            if (costMillis >= 50) {
                Log.info("Session {} computed {} in {}ms", id, key, costMillis);
            }
            if (computed != null) {
                cache.put(key, new SoftReference<>(computed));
            }
            return computed;
        }
    }

    /**
     * Like {@link #cached}, except for computed resources that hold temporary files or off-heap
     * memory and must be explicitly closed when the session closes or swaps readers.
     *
     * <p>Unlike soft-referenced cache entries that the GC may silently drop under heap pressure,
     * resources such as on-disk reverse reference indexes own temporary files and page-cache
     * mappings that would leak if dropped without calling {@code close()}. They are kept via
     * strong references and closed deterministically on session close or reader replacement.
     *
     * <p>Keeping them strongly referenced while the session is open is intentional: rebuilding
     * them takes seconds to tens of seconds, so freeing space should happen by explicitly closing
     * the session rather than through opportunistic GC eviction.
     */
    @SuppressWarnings("unchecked")
    public <T extends AutoCloseable> T cachedCloseable(String key, Computation<T> computation) {
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("Session " + id + " is closed");
            }
            Object existing = closeables.get(key);
            if (existing != null) {
                return (T) existing;
            }
            long startNanos = System.nanoTime();
            T computed;
            try {
                computed = computation.get();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("Failed to compute " + key + ": " + e.getMessage(), e);
            }
            long costMillis = (System.nanoTime() - startNanos) / 1_000_000;
            if (costMillis >= 50) {
                Log.info("Session {} computed {} in {}ms", id, key, costMillis);
            }
            if (computed != null) {
                closeables.put(key, computed);
            }
            return computed;
        }
    }

    /** Returns currently cached keys in LRU order (for diagnostics). */
    public String[] cacheKeys() {
        synchronized (lock) {
            return cache.keySet().toArray(new String[0]);
        }
    }

    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            cache.clear();
            for (Map.Entry<String, AutoCloseable> entry : closeables.entrySet()) {
                try {
                    entry.getValue().close();
                } catch (Exception e) {
                    // Failure to close one resource must not skip remaining closeables or the reader itself.
                    Log.error("Failed to close resource " + entry.getKey() + " of session " + id, e);
                }
            }
            closeables.clear();
            // Closing the reader unmaps heap graph memory mappings; leaving them open would retain
            // virtual address space and rapidly exhaust OS mmap limits across large snapshots.
            //
            // A live session closed before its first flush still has a null reader.
            if (reader != null) {
                try {
                    reader.close();
                } catch (IOException e) {
                    Log.error("Failed to close session " + id, e);
                }
            }
        }
    }
}
