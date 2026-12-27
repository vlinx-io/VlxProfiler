package io.vlinx.profiler.engine.store;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;

/**
 * Process-wide direct-memory budget and 16 MB block pool shared across active {@link PageCache} instances.
 *
 * <h2>Max-Min Fair Allocation</h2>
 *
 * <p>Instead of first-come-first-served allocation (which starves later sessions down to a single
 * 16 MB block and leaves idle sessions holding large quotas indefinitely), the total budget is
 * divided into 16 MB blocks and distributed via max-min fairness across active {@link Lease}s:
 *
 * <ol>
 *   <li><b>Fair share</b>: with {@code n} active leases, each gets roughly {@code totalBlocks / n}
 *       blocks (minimum {@link #MIN_BLOCKS}). Low-demand parked leases are satisfied first and
 *       their surplus is redistributed equally among active computing leases.
 *   <li><b>Cooperative resize</b>: because {@link PageCache} is single-threaded, rebalancing never
 *       mutates cache slots cross-thread; it updates each lease's volatile {@code targetBlocks} and
 *       increments {@link #generation()}, prompting each cache's owning thread to resize safely on
 *       its next page lookup.
 *   <li><b>Idle parking</b>: calling {@link Lease#park()} drops a session's demand to
 *       {@link #MIN_BLOCKS}; when invoked via {@link PageCache#park()}, excess blocks are returned
 *       to the pool immediately on the caller's thread.
 * </ol>
 *
 * <h2>Why Pool 16 MB Direct Blocks</h2>
 *
 * <p>Direct {@link ByteBuffer} memory is reclaimed only when GC and its {@code Cleaner} run. If one
 * session simply dropped buffer references while another immediately called
 * {@code ByteBuffer.allocateDirect}, transient overlap could exceed {@code -XX:MaxDirectMemorySize}.
 * Recycling 16 MB blocks through an explicit pool strictly caps process-wide direct memory usage
 * independent of GC timing.
 *
 * <p>All methods on this class are thread-safe.
 */
public final class PageCacheBudget {

    /** System property overriding total process page-cache budget in bytes. */
    public static final String BUDGET_PROPERTY = "vlx.engine.pageCacheBudgetBytes";

    /** Hard cap (2 GB) on default budget size. */
    static final long MAX_BUDGET = 2048L << 20;

    /** Minimum grant per lease: 1 block (16 MB). */
    static final int MIN_BLOCKS = 1;

    private static volatile PageCacheBudget instance;

    private final long totalBytes;
    private final int totalBlocks;

    /** Available 16 MB direct buffers ready for reuse. */
    private final Deque<ByteBuffer> free = new ArrayDeque<>();
    /** Total number of 16 MB direct buffers allocated so far (both free and checked out). */
    private int created;

    private final List<Lease> leases = new ArrayList<>();

    /**
     * Monotonic rebalance generation counter checked on the page-lookup path via a single volatile
     * {@code int} read.
     */
    private volatile int generation;

    PageCacheBudget(long totalBytes) {
        long blocks = Math.max(1, totalBytes / PageCache.BLOCK_BYTES);
        this.totalBlocks = (int) Math.min(blocks, Integer.MAX_VALUE);
        this.totalBytes = (long) totalBlocks * PageCache.BLOCK_BYTES;
    }

    /** Returns the process-wide singleton budget. */
    public static PageCacheBudget instance() {
        PageCacheBudget local = instance;
        if (local == null) {
            synchronized (PageCacheBudget.class) {
                local = instance;
                if (local == null) {
                    local = new PageCacheBudget(defaultBudgetBytes());
                    instance = local;
                }
            }
        }
        return local;
    }

    /**
     * Rebuilds the singleton budget from current system properties (for unit tests only).
     */
    static synchronized void resetForTesting() {
        instance = new PageCacheBudget(defaultBudgetBytes());
    }

    /**
     * Computes default budget: {@code min(maxHeap / 2, maxDirectMemory / 2, 2 GB)}, leaving headroom
     * for snapshot memory mappings and network I/O buffers.
     */
    static long defaultBudgetBytes() {
        String value = System.getProperty(BUDGET_PROPERTY);
        if (value != null) {
            return Long.parseLong(value.trim());
        }
        long heapHalf = Runtime.getRuntime().maxMemory() / 2;
        long directHalf = maxDirectMemory() / 2;
        return Math.max(PageCache.BLOCK_BYTES, Math.min(MAX_BUDGET, Math.min(heapHalf, directHalf)));
    }

    private static long maxDirectMemory() {
        try {
            Class<?> vm = Class.forName("jdk.internal.misc.VM");
            return (long) vm.getMethod("maxDirectMemory").invoke(null);
        } catch (Throwable ignored) {
            // Fall back to HotSpot's default assumption that MaxDirectMemorySize ~= -Xmx.
            return Runtime.getRuntime().maxMemory();
        }
    }

    /** Total budget capacity in bytes. */
    public long totalBytes() {
        return totalBytes;
    }

    /** Number of currently active leases (open disk-backed {@link WorkArrays} instances). */
    public synchronized int leaseCount() {
        return leases.size();
    }

    /** Unclaimed bytes remaining in the block pool. */
    public synchronized long freeBytes() {
        return (long) (totalBlocks - created + free.size()) * PageCache.BLOCK_BYTES;
    }

    int generation() {
        return generation;
    }

    /** Acquires a new budget lease; must be released via {@link Lease#close()} when done. */
    public Lease acquire(String name) {
        Lease lease = new Lease(name);
        synchronized (this) {
            leases.add(lease);
            rebalance();
        }
        return lease;
    }

    /**
     * Recomputes {@code targetBlocks} across active leases using max-min fairness: sorts leases by
     * demand ascending so parked single-block leases are satisfied first and remaining blocks are
     * split evenly among active high-demand leases.
     */
    private void rebalance() {
        int n = leases.size();
        if (n == 0) {
            generation++;
            return;
        }
        List<Lease> order = new ArrayList<>(leases);
        order.sort(Comparator.comparingInt(Lease::demandBlocks));
        int remaining = totalBlocks;
        for (int i = 0; i < n; i++) {
            Lease lease = order.get(i);
            int share = Math.max(MIN_BLOCKS, remaining / (n - i));
            int grant = Math.min(lease.demandBlocks(), share);
            lease.targetBlocks = grant;
            remaining = Math.max(0, remaining - grant);
        }
        generation++;
    }

    /** Checks out a 16 MB direct block from the pool, or returns {@code null} when the budget is exhausted. */
    synchronized ByteBuffer takeBlock() {
        ByteBuffer block = free.pollLast();
        if (block != null) {
            return block;
        }
        if (created >= totalBlocks) {
            return null;
        }
        created++;
        return ByteBuffer.allocateDirect(PageCache.BLOCK_BYTES);
    }

    synchronized void returnBlock(ByteBuffer block) {
        free.addLast(block);
    }

    private synchronized void closeLease(Lease lease) {
        if (leases.remove(lease)) {
            rebalance();
        }
    }

    private synchronized void demandChanged() {
        rebalance();
    }

    /**
     * Budget lease representing one {@link WorkArrays} instance's target quota.
     *
     * <p>Tracks target block count rather than holding buffers directly; buffers are checked out
     * and returned by the owning {@link PageCache}.
     */
    public final class Lease {

        private final String name;
        private volatile int targetBlocks = MIN_BLOCKS;
        private volatile boolean parked;
        private volatile boolean closed;

        private Lease(String name) {
            this.name = name;
        }

        int demandBlocks() {
            return parked ? MIN_BLOCKS : totalBlocks;
        }

        /** Target capacity in bytes assigned to this lease under the current rebalance generation. */
        public long targetBytes() {
            return (long) targetBlocks * PageCache.BLOCK_BYTES;
        }

        int generation() {
            return PageCacheBudget.this.generation();
        }

        ByteBuffer takeBlock() {
            return closed ? null : PageCacheBudget.this.takeBlock();
        }

        void returnBlock(ByteBuffer block) {
            PageCacheBudget.this.returnBlock(block);
        }

        /**
         * Reduces this lease's demand to {@link #MIN_BLOCKS} while idle so active sessions can use
         * the surplus blocks. Idempotent.
         */
        public void park() {
            if (parked || closed) {
                return;
            }
            parked = true;
            demandChanged();
        }

        /** Restores full demand when resuming computation. */
        public void unpark() {
            if (!parked || closed) {
                return;
            }
            parked = false;
            demandChanged();
        }

        public boolean parked() {
            return parked;
        }

        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            closeLease(this);
        }

        @Override
        public String toString() {
            return "Lease[" + name + ", target " + (targetBytes() >> 20) + " MB"
                    + (parked ? ", parked" : "") + "]";
        }
    }
}
