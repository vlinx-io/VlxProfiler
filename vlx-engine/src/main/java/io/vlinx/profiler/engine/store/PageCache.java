package io.vlinx.profiler.engine.store;

import java.io.Closeable;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * Shared LRU page cache for disk-backed vectors within a {@link WorkArrays} instance.
 *
 * <h2>Why Explicit Page Caching Instead of {@code mmap}</h2>
 *
 * <p>Memory-mapping entire spill files delegates resident-set management to the OS kernel (making
 * memory caps unenforceable) and lacks a public deterministic unmap API in standard Java (leaving
 * multi-hundred-megabyte mappings alive until GC runs). Managing explicit 64 KB slices out of
 * direct memory provides deterministic resident bounds outside {@code -Xmx} and immediate release.
 *
 * <h2>Scan-Resistant LRU</h2>
 *
 * <p>During dominator tree iterations, {@code doms} experiences hundreds of millions of random
 * accesses while the predecessor table is scanned sequentially. Treating both equally would cause
 * sequential scans to evict hot {@code doms} pages. Pages loaded with {@link AccessHint#SEQUENTIAL}
 * are therefore linked near the LRU tail so they are recycled quickly without displacing hot
 * random-access pages.
 *
 * <h2>Dynamic Elastic Capacity</h2>
 *
 * <p>When multiple {@link WorkArrays} instances run concurrently, {@link PageCacheBudget} rebalances
 * quotas fairly. On the next page lookup, the owning thread observes the updated generation counter
 * and shrinks or expands in place. Shrinking evicts excess pages through the standard write-back
 * and {@code pageEvicted} path, preserving bit-for-bit parity with in-heap execution, and returns
 * freed 16 MB blocks directly to {@link PageCacheBudget}'s block pool.
 *
 * <p>Not thread-safe: all accesses and resize operations run exclusively on the owning thread.
 */
public final class PageCache implements Closeable {

    /** 64 KB per page, balancing page-table compactness against miss I/O granularity. */
    public static final int PAGE_BYTES = 1 << 16;

    /** Direct memory is allocated in 16 MB blocks and sliced into 64 KB pages. */
    static final int BLOCK_BYTES = 16 << 20;
    static final int PAGES_PER_BLOCK = BLOCK_BYTES / PAGE_BYTES;

    /**
     * Distance from the LRU tail at which sequential pages are inserted, keeping active scan cursors
     * alive briefly without polluting the MRU region.
     */
    private static final int SEQUENTIAL_SLACK = 8;

    /** Maximum addressable slots sized to the hard cap so resizing never reallocates slot arrays. */
    private final int maxSlots;
    /** Current usable slot limit governed by the active budget lease. */
    private int limitSlots;
    private final PageCacheBudget.Lease lease;
    private int seenGeneration = -1;

    private final ByteBuffer[] buffer;
    private final PagedVector[] owner;
    private final long[] ownerPage;
    /** Package-visible so {@link PagedVector} can mark dirty pages on the hot write path without call overhead. */
    final boolean[] dirty;
    private final int[] prev;
    private final int[] next;

    private final java.util.List<ByteBuffer> blocks = new java.util.ArrayList<>();
    /** Tracks whether each block came from {@link PageCacheBudget}'s pool (true) or heap fallback (false). */
    private final java.util.List<Boolean> blockPooled = new java.util.ArrayList<>();

    private int head = -1;
    private int tail = -1;
    private int allocated;

    private long hits;
    private long misses;
    private long writeBacks;
    private boolean closed;

    /**
     * Fixed-capacity cache that allocates its own direct memory outside {@link PageCacheBudget}.
     *
     * <p>Used only when {@code vlx.engine.pageCacheBytes} is explicitly configured (e.g. tests
     * forcing tiny caches to exercise eviction).
     *
     * @param capacityBytes total cache capacity in bytes, rounded down to whole pages
     */
    public PageCache(long capacityBytes) {
        this(slotsFor(capacityBytes), null);
    }

    /**
     * Elastic cache governed by a {@link PageCacheBudget.Lease}, with slot arrays sized to {@code hardCapBytes}.
     */
    PageCache(PageCacheBudget.Lease lease, long hardCapBytes) {
        this(slotsFor(hardCapBytes), lease);
    }

    private PageCache(int slots, PageCacheBudget.Lease lease) {
        this.maxSlots = slots;
        this.lease = lease;
        this.buffer = new ByteBuffer[maxSlots];
        this.owner = new PagedVector[maxSlots];
        this.ownerPage = new long[maxSlots];
        this.dirty = new boolean[maxSlots];
        this.prev = new int[maxSlots];
        this.next = new int[maxSlots];
        if (lease == null) {
            this.limitSlots = maxSlots;
        } else {
            this.seenGeneration = lease.generation();
            this.limitSlots = clampSlots(lease.targetBytes() / PAGE_BYTES);
        }
    }

    private static int slotsFor(long capacityBytes) {
        long slots = Math.max(16, capacityBytes / PAGE_BYTES);
        if (slots > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Too many page cache slots requested: " + slots);
        }
        return (int) slots;
    }

    private int clampSlots(long want) {
        return (int) Math.max(1, Math.min(maxSlots, want));
    }

    public int pageBytes() {
        return PAGE_BYTES;
    }

    /** Current capacity limit in bytes (changes dynamically when the budget rebalances). */
    public long capacityBytes() {
        return (long) limitSlots * PAGE_BYTES;
    }

    /** Direct/fallback memory actually allocated so far in bytes. */
    public long allocatedBytes() {
        return (long) allocated * PAGE_BYTES;
    }

    public long hitCount() {
        return hits;
    }

    public long missCount() {
        return misses;
    }

    /** Number of dirty page write-backs on eviction; high values relative to misses indicate thrashing. */
    public long writeBackCount() {
        return writeBacks;
    }

    ByteBuffer bufferOf(int slot) {
        return buffer[slot];
    }

    /** Records a cache hit and promotes {@code slot} to the MRU head. */
    ByteBuffer hit(int slot) {
        hits++;
        if (slot != head) {
            unlink(slot);
            linkAtHead(slot);
        }
        return buffer[slot];
    }

    /** Handles a cache miss by claiming/evicting a slot, loading the page from disk, and linking it. */
    int load(PagedVector vector, long pageIndex, AccessHint hint) {
        misses++;
        int slot = takeSlot();
        owner[slot] = vector;
        ownerPage[slot] = pageIndex;
        dirty[slot] = false;
        ByteBuffer buf = buffer[slot];
        vector.readPage(pageIndex, buf);
        if (hint == AccessHint.SEQUENTIAL) {
            linkNearTail(slot);
        } else {
            linkAtHead(slot);
        }
        return slot;
    }

    /** Claims an unused slot below {@code limitSlots} or evicts the LRU tail slot. */
    private int takeSlot() {
        if (allocated < limitSlots) {
            ByteBuffer page = allocatePage(allocated, false);
            if (page != null) {
                int slot = allocated++;
                buffer[slot] = page;
                return slot;
            }
            // Pool is temporarily empty while peers have not yet shrunk; reuse existing slots for now.
        }
        if (allocated == 0) {
            // Zero slots allocated and pool exhausted: fall back to a single on-heap block bounded by -Xmx
            // so analysis can make progress without overflowing direct memory.
            buffer[0] = allocatePage(0, true);
            allocated = 1;
            return 0;
        }
        int slot = tail;
        evict(slot);
        unlink(slot);
        return slot;
    }

    /**
     * Synchronizes slot capacity with the budget lease if the budget generation has changed.
     *
     * <p>Must be called by {@link PagedVector#slowPage} <b>before</b> reading the vector's page
     * table because shrinking evicts or relocates slots and updates page tables accordingly.
     */
    void syncLimitIfStale() {
        if (lease == null) {
            return;
        }
        int now = lease.generation();
        if (now == seenGeneration) {
            return;
        }
        seenGeneration = now;
        int target = clampSlots(lease.targetBytes() / PAGE_BYTES);
        if (target == limitSlots) {
            return;
        }
        if (target > limitSlots) {
            limitSlots = target;      // Growing simply raises the ceiling; blocks are claimed lazily on misses
            return;
        }
        shrinkTo(target);
    }

    /**
     * Shrinks active slots to {@code targetSlots}, preserving the most-recently-used pages by
     * relocating hot high-numbered slots into vacated low-numbered slots before returning trailing
     * 16 MB blocks to the budget pool.
     */
    private void shrinkTo(int targetSlots) {
        if (targetSlots >= allocated) {
            limitSlots = targetSlots;
            return;
        }
        // Mark up to targetSlots most-recently-used live pages starting from the MRU head.
        boolean[] keep = new boolean[allocated];
        int kept = 0;
        for (int slot = head; slot >= 0 && kept < targetSlots; slot = next[slot]) {
            if (owner[slot] == null) {
                continue;   // Released vector slot; treat as free space
            }
            keep[slot] = true;
            kept++;
        }
        int hole = 0;
        for (int slot = targetSlots; slot < allocated; slot++) {
            if (!keep[slot]) {
                evict(slot);
                unlink(slot);
                buffer[slot] = null;
                continue;
            }
            // Hot page sits in a trailing block being returned; compact it into a cold low slot.
            while (hole < targetSlots && keep[hole]) {
                hole++;
            }
            if (hole >= targetSlots) {
                throw new IllegalStateException(
                        "No free low slot during shrink: target=" + targetSlots + " slots, kept=" + kept + " pages");
            }
            evict(hole);
            unlink(hole);
            moveSlot(slot, hole);
            keep[hole] = true;
            buffer[slot] = null;
        }
        allocated = targetSlots;
        int needed = (allocated + PAGES_PER_BLOCK - 1) / PAGES_PER_BLOCK;
        while (blocks.size() > needed) {
            int last = blocks.size() - 1;
            ByteBuffer block = blocks.remove(last);
            if (blockPooled.remove(last) && lease != null) {
                lease.returnBlock(block);
            }
        }
        limitSlots = targetSlots;
    }

    /** Relocates a cached page from {@code src} into an already evicted and unlinked {@code dst} slot. */
    private void moveSlot(int src, int dst) {
        buffer[dst].put(0, buffer[src], 0, PAGE_BYTES);
        owner[dst] = owner[src];
        ownerPage[dst] = ownerPage[src];
        dirty[dst] = dirty[src];
        owner[dst].pageMoved(ownerPage[dst], dst, buffer[dst]);
        replaceInList(src, dst);
        owner[src] = null;
        dirty[src] = false;
    }

    /** Replaces {@code src} with {@code dst} in place within the intrusive LRU doubly-linked list. */
    private void replaceInList(int src, int dst) {
        int p = prev[src];
        int n = next[src];
        prev[dst] = p;
        next[dst] = n;
        if (p >= 0) {
            next[p] = dst;
        }
        if (n >= 0) {
            prev[n] = dst;
        }
        if (head == src) {
            head = dst;
        }
        if (tail == src) {
            tail = dst;
        }
        prev[src] = -1;
        next[src] = -1;
    }

    private void evict(int slot) {
        PagedVector v = owner[slot];
        if (v == null) {
            return;
        }
        if (dirty[slot]) {
            v.writePage(ownerPage[slot], buffer[slot]);
            writeBacks++;
        }
        v.pageEvicted(ownerPage[slot]);
        owner[slot] = null;
        dirty[slot] = false;
    }

    /** Releases all slots belonging to {@code vector} when it is closed. */
    void releaseVector(PagedVector vector, boolean flush) {
        for (int slot = 0; slot < allocated; slot++) {
            if (owner[slot] != vector) {
                continue;
            }
            if (flush && dirty[slot]) {
                vector.writePage(ownerPage[slot], buffer[slot]);
                writeBacks++;
            }
            owner[slot] = null;
            dirty[slot] = false;
            unlink(slot);
            linkNearTail(slot);
        }
    }

    /**
     * Slices a 64 KB page buffer for {@code slot}, acquiring a new 16 MB block when crossing a
     * block boundary.
     */
    private ByteBuffer allocatePage(int slot, boolean heapFallback) {
        int within = slot % PAGES_PER_BLOCK;
        if (within == 0) {
            ByteBuffer fresh;
            boolean pooled = true;
            if (lease == null) {
                fresh = ByteBuffer.allocateDirect(BLOCK_BYTES);
            } else {
                fresh = lease.takeBlock();
                if (fresh == null) {
                    if (!heapFallback) {
                        return null;
                    }
                    fresh = ByteBuffer.allocate(BLOCK_BYTES);
                    pooled = false;
                }
            }
            blocks.add(fresh);
            blockPooled.add(pooled);
        }
        ByteBuffer block = blocks.get(slot / PAGES_PER_BLOCK);
        ByteBuffer page = block.slice(within * PAGE_BYTES, PAGE_BYTES);
        // Use native byte order so JIT compiles primitive reads/writes to single load/store instructions.
        page.order(ByteOrder.nativeOrder());
        return page;
    }

    // ---------------- Intrusive Doubly-Linked LRU List ----------------
    // Array-backed intrusive links avoid per-access key boxing and hash lookups across hundreds of millions of hits.

    private void linkAtHead(int slot) {
        prev[slot] = -1;
        next[slot] = head;
        if (head >= 0) {
            prev[head] = slot;
        }
        head = slot;
        if (tail < 0) {
            tail = slot;
        }
    }

    /** Inserts {@code slot} {@link #SEQUENTIAL_SLACK} positions ahead of the LRU tail. */
    private void linkNearTail(int slot) {
        int at = tail;
        for (int i = 0; i < SEQUENTIAL_SLACK && at >= 0; i++) {
            at = prev[at];
        }
        if (at < 0) {
            linkAtHead(slot);
            return;
        }
        int after = next[at];
        prev[slot] = at;
        next[slot] = after;
        next[at] = slot;
        if (after >= 0) {
            prev[after] = slot;
        } else {
            tail = slot;
        }
    }

    private void unlink(int slot) {
        int p = prev[slot];
        int n = next[slot];
        if (p >= 0) {
            next[p] = n;
        } else if (head == slot) {
            head = n;
        }
        if (n >= 0) {
            prev[n] = p;
        } else if (tail == slot) {
            tail = p;
        }
        prev[slot] = -1;
        next[slot] = -1;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (int slot = 0; slot < allocated; slot++) {
            PagedVector v = owner[slot];
            if (v != null && dirty[slot]) {
                try {
                    v.writePage(ownerPage[slot], buffer[slot]);
                } catch (UncheckedIOException ignored) {
                    // Ignore write-back errors during teardown as temporary backing files are being deleted.
                }
            }
            owner[slot] = null;
            buffer[slot] = null;
        }
        for (int i = 0; i < blocks.size(); i++) {
            if (blockPooled.get(i) && lease != null) {
                lease.returnBlock(blocks.get(i));
            }
        }
        blocks.clear();
        blockPooled.clear();
        allocated = 0;
        head = -1;
        tail = -1;
        if (lease != null) {
            lease.close();
        }
    }

    /**
     * Parks this cache while idle and immediately shrinks and returns blocks to the pool on the
     * caller's thread (since an idle session will not trigger subsequent cache accesses).
     *
     * <p>Callers must guarantee no other thread is concurrently accessing vectors backed by this
     * cache; see {@link PageCacheBudget.Lease#park()}.
     */
    void park() {
        if (lease == null) {
            return;
        }
        lease.park();
        syncLimitIfStale();
    }

    /** Restores active budget demand before resuming queries. */
    void unpark() {
        if (lease == null) {
            return;
        }
        lease.unpark();
        syncLimitIfStale();
    }

    boolean parked() {
        return lease != null && lease.parked();
    }

    /** One-line diagnostic summary of page-cache utilization and hit statistics. */
    public String summary() {
        long total = hits + misses;
        double hitRate = total == 0 ? 1.0 : (double) hits / total;
        return String.format(Locale.ROOT,
                "Page cache %,d MB (allocated %,d MB), hit rate %.2f%%, misses %,d, write-backs %,d",
                capacityBytes() >> 20, allocatedBytes() >> 20, hitRate * 100, misses, writeBacks);
    }
}
