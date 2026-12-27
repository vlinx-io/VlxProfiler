package io.vlinx.profiler.engine.store;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Factory and lifecycle scope for all work arrays used by a heap analysis pass, deciding whether
 * those arrays reside on the JVM heap or spill to disk.
 *
 * <h2>Motivation</h2>
 *
 * <p>Building a Dominator Tree requires immediate dominators, retained sizes, and child indices --
 * roughly 20 bytes per object. That is 600 MB for 30 million objects and 2 GB for 100 million objects,
 * before counting the object table and reference edges. Opening a large production heap dump on heap
 * easily causes an OOM. Allocating work arrays through this class automatically spills analyses above
 * the object threshold to disk files, bounding resident memory by the page cache capacity independent
 * of heap dump size.
 *
 * <p>The spill threshold defaults to 10 million objects and can be overridden via the system property
 * {@code vlx.engine.spillObjectThreshold}. At 10 million objects the full set of work arrays takes
 * roughly 400 MB, which fits comfortably in memory on typical developer machines; beyond that, spilling
 * to disk is safer.
 *
 * <h2>Memory footprint when spilling to disk</h2>
 *
 * <p>Resident memory is limited to the page cache, sized from the process-wide budget described below
 * (or set explicitly in bytes via {@code vlx.engine.pageCacheBytes}, bypassing budget sharing). The
 * page cache uses off-heap direct memory outside the JVM heap, so {@code -Xmx4g} still leaves all 4 GB
 * for regular Java objects -- though in disk mode very little heap is needed (analyzing 100 million
 * objects peaks well below 100 MB on heap).
 *
 * <p>Using up to half of available memory for the page cache is deliberate: once spilled to disk, the
 * analysis itself allocates very few Java objects, whereas every extra cache page avoids disk I/O on
 * random accesses. An undersized page cache causes page thrashing, which is far costlier than the
 * memory reserved.
 *
 * <h2>Process-wide fair page cache budget</h2>
 *
 * <p>Giving every {@code WorkArrays} instance half of max memory works for one instance, but fails as
 * soon as two coexist: one for the Dominator Tree and one for incoming reference indices together hit
 * the direct memory limit, failing halfway with {@code "Cannot reserve direct buffer memory"}. On a
 * server this is normal -- a single session runs multiple analyses and multiple sessions may be open
 * concurrently.
 *
 * <p>A process-wide budget therefore caps total page cache memory to the smaller of half of {@code -Xmx}
 * and half of the max direct memory limit, up to 2 GB by default, configurable via
 * {@code vlx.engine.pageCacheBudgetBytes}.
 *
 * <p>See {@link PageCacheBudget} for how the budget is divided across active instances: max-min fair
 * sharing, applied lazily by each owner thread on its next cache access, and automatically reclaimed
 * on close. When the server knows a session has gone idle, it can call {@link #parkPageCache()} to
 * yield its quota proactively.
 *
 * <p>Temporary spill files are created inside a dedicated subdirectory under {@code java.io.tmpdir}
 * (or a custom base directory set via {@code vlx.engine.spillDir}) and deleted along with the
 * directory on {@link #close()}.
 */
public final class WorkArrays implements Closeable {

    public static final String SPILL_THRESHOLD_PROPERTY = "vlx.engine.spillObjectThreshold";
    public static final String PAGE_CACHE_PROPERTY = "vlx.engine.pageCacheBytes";
    public static final String PAGE_CACHE_BUDGET_PROPERTY = PageCacheBudget.BUDGET_PROPERTY;
    public static final String SPILL_DIR_PROPERTY = "vlx.engine.spillDir";

    /** Default object count threshold above which work arrays spill to disk. */
    public static final long DEFAULT_SPILL_THRESHOLD = 10_000_000L;

    private final boolean spilling;
    private final PageCache cache;
    private final Path dir;
    private final List<Entry> live = new ArrayList<>();
    private long liveBytes;
    private long peakBytes;
    private boolean closed;

    /** Tracks an active vector alongside its byte size so early release can subtract it from live bytes. */
    private record Entry(AutoCloseable vector, long bytes) {
    }

    private WorkArrays(boolean spilling, PageCache cache, Path dir) {
        this.spilling = spilling;
        this.cache = cache;
        this.dir = dir;
    }

    /**
     * Opens a work-array scope for the given object count and storage mode.
     *
     * @param objectCount number of objects to analyze; consulted only when {@code mode} is {@link StorageMode#AUTO}
     */
    public static WorkArrays open(long objectCount, StorageMode mode) {
        boolean spill = switch (mode) {
            case HEAP -> false;
            case DISK -> true;
            case AUTO -> objectCount > spillThreshold();
        };
        if (!spill) {
            return new WorkArrays(false, null, null);
        }
        try {
            Path base = System.getProperty(SPILL_DIR_PROPERTY) != null
                    ? Path.of(System.getProperty(SPILL_DIR_PROPERTY))
                    : Path.of(System.getProperty("java.io.tmpdir"));
            Files.createDirectories(base);
            Path dir = Files.createTempDirectory(base, "vlx-engine-");
            // If the process exits abruptly without running close(), backing files vanish via DELETE_ON_CLOSE,
            // but the empty directory would otherwise remain in the temp folder. Register delete-on-exit as a fallback.
            dir.toFile().deleteOnExit();
            return new WorkArrays(true, openCache(dir.getFileName().toString()), dir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create spill directory", e);
        }
    }

    /**
     * Opens a page cache instance.
     *
     * <p>When {@link #PAGE_CACHE_PROPERTY} is explicitly set, that exact byte size is used without
     * participating in budget sharing -- allowing callers to override sizing and unit tests to force
     * frequent eviction with a tiny cache. Otherwise a quota is acquired from {@link PageCacheBudget}
     * and shared fairly across concurrent instances.
     */
    private static PageCache openCache(String name) {
        String explicit = System.getProperty(PAGE_CACHE_PROPERTY);
        if (explicit != null) {
            return new PageCache(Long.parseLong(explicit.trim()));
        }
        PageCacheBudget budget = PageCacheBudget.instance();
        return new PageCache(budget.acquire(name), budget.totalBytes());
    }

    /** Returns the process-wide page cache budget in bytes, exposed for diagnostics and benchmarks. */
    public static long pageCacheBudgetBytes() {
        return PageCacheBudget.instance().totalBytes();
    }

    private static long spillThreshold() {
        String value = System.getProperty(SPILL_THRESHOLD_PROPERTY);
        return value == null ? DEFAULT_SPILL_THRESHOLD : Long.parseLong(value.trim());
    }

    /** Returns {@code true} if work arrays in this scope are backed by disk files. */
    public boolean spilling() {
        return spilling;
    }

    /** Returns the current page cache capacity in bytes, or {@code 0} when not spilling to disk. */
    public long pageCacheCapacityBytes() {
        return cache == null ? 0 : cache.capacityBytes();
    }

    /**
     * Allocates a zero-initialized {@code int} vector.
     *
     * @param name label used only for temporary file naming and diagnostics
     * @param hint expected access pattern (see {@link AccessHint}); affects performance only, never correctness
     */
    public IntVector ints(String name, long length, AccessHint hint) {
        IntVector v = spilling
                ? new PagedIntVector(cache, hint, dir, name, length)
                : new HeapIntVector(length);
        track(v, length * 4);
        return v;
    }

    /** Allocates a zero-initialized {@code long} vector. */
    public LongVector longs(String name, long length, AccessHint hint) {
        LongVector v = spilling
                ? new PagedLongVector(cache, hint, dir, name, length)
                : new HeapLongVector(length);
        track(v, length * 8);
        return v;
    }

    private void track(AutoCloseable vector, long bytes) {
        live.add(new Entry(vector, bytes));
        liveBytes += bytes;
        peakBytes = Math.max(peakBytes, liveBytes);
    }

    /**
     * Returns the high-water mark of total bytes across concurrently live work arrays.
     *
     * <p>This metric reflects the deterministic memory demand of the algorithm itself, independent of
     * machine state: the same snapshot and options produce the exact same number on every run. That makes
     * it a reliable regression gauge for peak array usage, unlike process RSS which fluctuates by hundreds
     * of megabytes with GC timing, OS page caches, and unrelated activity.
     *
     * <p>Only vectors allocated through this instance are counted; small per-thread accumulators and thread
     * stacks are excluded. In disk mode this value reflects logical backing-file bytes rather than resident
     * memory, which is bounded by {@link #pageCacheCapacityBytes()}.
     */
    public long peakArrayBytes() {
        return peakBytes;
    }

    /**
     * Releases a vector early once it is no longer needed.
     *
     * <p>Prompt release is essential during multi-stage heap analysis: freeing intermediate arrays as soon
     * as each stage completes keeps peak usage at the maximum of concurrently live arrays rather than the
     * sum of all arrays across stages.
     */
    public void release(AutoCloseable vector) {
        if (vector == null) {
            return;
        }
        for (int i = 0; i < live.size(); i++) {
            if (live.get(i).vector() == vector) {
                liveBytes -= live.get(i).bytes();
                live.remove(i);
                break;
            }
        }
        closeQuietly(vector);
    }

    /** Returns cumulative page cache misses so far, or {@code 0} when not spilling to disk. */
    public long pageMissCount() {
        return cache == null ? 0 : cache.missCount();
    }

    /** Returns cumulative dirty pages written back so far; a count far exceeding total pages indicates cache thrashing. */
    public long pageWriteBackCount() {
        return cache == null ? 0 : cache.writeBackCount();
    }

    /** Returns the page cache hit rate, or {@code 1.0} when not spilling to disk. */
    public double pageHitRate() {
        if (cache == null) {
            return 1.0;
        }
        long total = cache.hitCount() + cache.missCount();
        return total == 0 ? 1.0 : (double) cache.hitCount() / total;
    }

    /**
     * Parks the page cache when these work arrays become temporarily idle, yielding their budget quota to active peers.
     *
     * <p>Intended to be called by the server layer once an analysis pass finishes and the session enters an
     * interactive viewing state. Calling this unnecessarily does not affect correctness -- subsequent accesses
     * simply reload pages back from disk.
     *
     * <p>The quota is surrendered <b>immediately</b> rather than waiting for the next cache access, so the
     * caller MUST guarantee that no other thread is concurrently accessing any vector in this scope. Normal
     * budget resizing updates a target limit for the owner thread to apply lazily because page caches are not
     * thread-safe across concurrent mutators; {@code park} is the sole exception because the caller asserts
     * exclusive access. Violating that invariant causes data corruption, not merely slower execution.
     */
    public void parkPageCache() {
        if (cache != null) {
            cache.park();
        }
    }

    /** Restores page cache budget demand before resuming computation on these arrays. Optional; omitting it merely grows the cache back one step later. */
    public void unparkPageCache() {
        if (cache != null) {
            cache.unpark();
        }
    }

    /** Returns {@code true} if this scope's page cache quota is currently parked. */
    public boolean pageCacheParked() {
        return cache != null && cache.parked();
    }

    /** Returns runtime statistics for the page cache, or a note that all work arrays reside on the JVM heap. */
    public String summary() {
        return cache == null ? "Work arrays stored entirely on JVM heap" : cache.summary();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (int i = live.size() - 1; i >= 0; i--) {
            closeQuietly(live.get(i).vector());
        }
        live.clear();
        liveBytes = 0;
        if (cache != null) {
            // Closing the cache returns direct buffers to the pool and releases the budget quota immediately.
            cache.close();
        }
        if (dir != null) {
            try (var entries = Files.list(dir)) {
                for (Path p : entries.toList()) {
                    Files.deleteIfExists(p);
                }
            } catch (IOException ignored) {
                // Directory should already be empty because each vector file disappears on close via DELETE_ON_CLOSE.
            }
            try {
                Files.deleteIfExists(dir);
            } catch (IOException ignored) {
                // Leaving an empty directory under the temp folder is harmless if deletion fails.
            }
        }
    }

    private static void closeQuietly(AutoCloseable vector) {
        try {
            vector.close();
        } catch (Exception ignored) {
            // Cleanup failures only affect temporary file reclamation and must not mask a primary exception in flight.
        }
    }
}
