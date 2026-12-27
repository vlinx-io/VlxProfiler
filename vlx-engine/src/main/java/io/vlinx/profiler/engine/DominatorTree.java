package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.store.AccessHint;
import io.vlinx.profiler.engine.store.IntVector;
import io.vlinx.profiler.engine.store.LongVector;
import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.engine.store.WorkArrays;
import io.vlinx.profiler.snapshot.HeapGraph;

import java.io.Closeable;
import java.lang.ref.Cleaner;
import java.util.Arrays;
import java.util.function.IntConsumer;

/**
 * Dominator Tree and Retained Size calculator for a {@link HeapGraph}.
 *
 * <p>Object {@code A} <b>dominates</b> object {@code B} if every path from any GC root to {@code B}
 * must pass through {@code A}; the closest such dominator is {@code B}'s immediate dominator
 * ({@code idom(B)}). The <b>Retained Size</b> of {@code A} is the total bytes freed if {@code A}
 * becomes unreachable, equal to the sum of Shallow Sizes across {@code A}'s entire subtree in the
 * Dominator Tree.
 *
 * <h2>Algorithm Choice: Cooper-Harvey-Kennedy vs. Lengauer-Tarjan</h2>
 *
 * <p>Both produce identical Dominator Trees. Lengauer-Tarjan is nearly linear asymptotically,
 * but requires six or seven coupled arrays (semi-dominators, bucket lists, path-compressed
 * union-find). Cooper-Harvey-Kennedy (CHK) iteratively intersects predecessor dominators in reverse
 * post-order until reaching a fixed point: its core is under fifty lines, uses two integer arrays,
 * scans linearly for high cache locality, and converges in 2-3 passes on shallow, tree-like real
 * heap graphs.
 *
 * <h2>Scaling to 100 Million Objects Without OOM</h2>
 *
 * <ul>
 *   <li><b>Work arrays backed by {@link WorkArrays}:</b> heaps above 10M objects spill work arrays
 *       to paged disk files so resident memory is bounded by the page-cache capacity. Bit-for-bit
 *       equivalence between heap and disk modes is verified by
 *       {@code DominatorTreeStorageConsistencyTest}.</li>
 *   <li><b>Predecessors indexed by post-order number:</b> CHK sweeps in reverse post-order, so
 *       storing predecessors in post-order turns predecessor reads into sequential scans, leaving
 *       {@code doms} as the only randomly accessed array.</li>
 *   <li><b>Two-pass Retained Size accumulation:</b> initializes Shallow Sizes and propagates child
 *       totals bottom-up in post-order without materializing the child index upfront (saving
 *       800 MB at 100M objects).</li>
 *   <li><b>Lazy child index:</b> built on demand only when tree expansion is requested.</li>
 *   <li><b>Explicit DFS stack:</b> avoids JVM call-stack overflow on million-node reference chains.</li>
 * </ul>
 *
 * <p>Because multiple GC roots exist, a <b>virtual super-root</b> at index {@code objectCount}
 * points to every GC root to provide a single entry node.
 *
 * <h2>Reference Strengths</h2>
 *
 * <p>Follows strong references only by default (see {@link RetainedOptions}), matching JProfiler:
 * objects reachable solely via soft/weak/phantom/finalizer references are treated as unreachable
 * with Retained Size 0. Filtering occurs once while building the compact outgoing-reference index.
 *
 * <h2>Caching and Lifecycle</h2>
 *
 * <p>See {@link DominatorTreeCache} for persisting {@code idom} and {@code retained} beside the
 * snapshot. Call {@link #close()} when finished so disk-spilled temporary files are deleted
 * immediately (a {@link Cleaner} fallback handles unclosed instances upon GC).
 */
public final class DominatorTree implements Closeable {

    /** Return value of {@link #idomOf(int)} for top-level dominators directly under the virtual super-root. */
    public static final int SUPER_ROOT = -1;

    /** Return value of {@link #idomOf(int)} for objects unreachable from any GC root. */
    public static final int UNREACHABLE = -2;

    private static final Cleaner CLEANER = Cleaner.create();

    private final int objectCount;
    private final WorkArrays arrays;
    private final boolean spilling;
    private final IntVector idom;
    private final LongVector retained;
    private final long totalReachableSize;
    private final int reachableCount;
    private final int iterationPasses;
    private final String phaseReport;
    private final RetainedOptions options;
    private final boolean fromCache;

    /** CSR child index of the Dominator Tree, built lazily; slot {@code objectCount} holds super-root children. */
    private IntVector childOffset;
    private IntVector childList;

    private final Cleaner.Cleanable cleanable;

    private DominatorTree(int objectCount, WorkArrays arrays, IntVector idom, LongVector retained,
                          long totalReachableSize, int reachableCount, int iterationPasses,
                          String phaseReport, RetainedOptions options, boolean fromCache) {
        this.objectCount = objectCount;
        this.arrays = arrays;
        this.spilling = arrays.spilling();
        this.idom = idom;
        this.retained = retained;
        this.totalReachableSize = totalReachableSize;
        this.reachableCount = reachableCount;
        this.iterationPasses = iterationPasses;
        this.phaseReport = phaseReport;
        this.options = options;
        this.fromCache = fromCache;
        // Capture only arrays (never this) so the DominatorTree instance remains eligible for GC.
        this.cleanable = CLEANER.register(this, arrays::close);
    }

    /** Computes the Dominator Tree with automatic storage mode and strong-only reference filtering. */
    public static DominatorTree compute(HeapGraph graph) {
        return compute(graph, StorageMode.AUTO, RetainedOptions.STRONG_ONLY);
    }

    /**
     * Legacy overload accepting a prebuilt {@link ReverseRefIndex}.
     *
     * <p><b>Note:</b> {@code reverse} is ignored because CHK requires predecessors ordered by
     * post-order index rather than object ID; converting an object-ID index costs as much as
     * building the post-order table directly. Kept for API compatibility.
     */
    public static DominatorTree compute(HeapGraph graph, ReverseRefIndex reverse) {
        return compute(graph, StorageMode.AUTO, RetainedOptions.STRONG_ONLY);
    }

    /** Computes the Dominator Tree using an explicit {@link StorageMode} and strong-only references. */
    public static DominatorTree compute(HeapGraph graph, StorageMode mode) {
        return compute(graph, mode, RetainedOptions.STRONG_ONLY);
    }

    /** Computes the Dominator Tree using explicit {@link RetainedOptions} and automatic storage mode. */
    public static DominatorTree compute(HeapGraph graph, RetainedOptions options) {
        return compute(graph, StorageMode.AUTO, options);
    }

    /**
     * Computes the Dominator Tree with explicit storage mode and reference strength options.
     *
     * @param options reference strengths considered retaining; see {@link RetainedOptions}
     */
    public static DominatorTree compute(HeapGraph graph, StorageMode mode,
                                        RetainedOptions options) {
        RetainedOptions opts = options == null ? RetainedOptions.STRONG_ONLY : options;
        WorkArrays arrays = WorkArrays.open(graph.objectCount(), mode);
        try {
            return new Builder(graph, arrays, opts).run();
        } catch (RuntimeException | Error e) {
            arrays.close();
            throw e;
        }
    }

    /**
     * Package-private factory used by {@link DominatorTreeCache} to wrap preloaded {@code idom}
     * and {@code retained} vectors without recomputation. Ownership of {@code arrays} transfers
     * to the returned {@link DominatorTree}.
     */
    static DominatorTree fromArrays(int objectCount, WorkArrays arrays, IntVector idom,
                                    LongVector retained, long totalReachableSize,
                                    int reachableCount, int iterationPasses,
                                    RetainedOptions options, String phaseReport) {
        return new DominatorTree(objectCount, arrays, idom, retained, totalReachableSize,
                reachableCount, iterationPasses, phaseReport, options, true);
    }

    // ================= Computation Pipeline =================

    /**
     * Encapsulates intermediate arrays for a single Dominator Tree build so each temporary vector
     * can be released as soon as its phase completes to minimize peak memory footprint.
     */
    private static final class Builder {

        private final HeapGraph graph;
        private final WorkArrays arrays;
        private final RetainedOptions options;
        private final int n;
        private final int superRoot;
        /**
         * Maximum worker threads for parallelizable phases. Forced to 1 when disk-spilling is active
         * because paged vectors share an unsynchronized page cache and last-page slot.
         */
        private final int parallelism;
        /** Outgoing edges excluded by reference-strength filtering (diagnostic only). */
        private long droppedEdges;

        /** Deduplicated GC root object IDs (outgoing edges of the virtual super-root). */
        private int[] rootIds;
        /** Bitset indexed by object ID marking GC roots. */
        private long[] isRootBits;
        /** Bitset indexed by object ID marking reachable objects. */
        private long[] reachableBits;
        /** Bitset indexed by post-order number marking GC roots. */
        private long[] rootPostBits;

        /** CSR row offsets for compact outgoing edges: {@code outTarget[outStart[u] .. outStart[u+1])}. */
        private IntVector outStart;
        /** CSR target object IDs for compact outgoing edges (4 bytes per edge). */
        private IntVector outTarget;

        private int postCount;

        /** Per-phase timing summary for diagnosing multi-minute large-heap runs. */
        private final StringBuilder phases = new StringBuilder();
        private long phaseStart = System.nanoTime();

        Builder(HeapGraph graph, WorkArrays arrays, RetainedOptions options) {
            this.graph = graph;
            this.arrays = arrays;
            this.options = options;
            this.n = graph.objectCount();
            this.superRoot = n;
            this.parallelism = arrays.spilling() ? 1 : EngineParallelism.level();
        }

        DominatorTree run() {
            collectRoots();
            mark("Collect GC roots");

            buildOutgoingIndex();
            mark("Build outgoing refs");

            IntVector postOrder = arrays.ints("postOrder", (long) n + 1, AccessHint.SEQUENTIAL);
            depthFirstPostOrder(postOrder);
            mark("DFS post-order");

            IntVector postNum = arrays.ints("postNum", n, AccessHint.RANDOM);
            numberByPostOrder(postOrder, postNum);
            isRootBits = null;
            rootIds = null;
            mark("Post-order index");

            IntVector predOffset = arrays.ints("predOffset", (long) postCount + 1, AccessHint.RANDOM);
            long predTotal = countPredecessors(postNum, predOffset);
            IntVector predList = arrays.ints("predList", predTotal, AccessHint.RANDOM);
            fillPredecessors(postNum, predOffset, predList, predTotal);
            arrays.release(postNum);
            arrays.release(outTarget);
            arrays.release(outStart);
            outTarget = null;
            outStart = null;
            reachableBits = null;
            // CHK sweeps predOffset and predList sequentially; mark SEQUENTIAL so they do not evict hot doms pages.
            predOffset.hint(AccessHint.SEQUENTIAL);
            predList.hint(AccessHint.SEQUENTIAL);
            mark("Build predecessors");

            IntVector doms = arrays.ints("doms", postCount, AccessHint.RANDOM);
            int passes = iterate(predOffset, predList, doms);
            arrays.release(predList);
            arrays.release(predOffset);
            rootPostBits = null;
            mark("CHK iteration");

            IntVector idom = arrays.ints("idom", n, AccessHint.RANDOM);
            translateToObjectIds(postOrder, doms, idom);
            mark("Map object IDs");

            LongVector retPost = arrays.longs("retPost", postCount, AccessHint.RANDOM);
            long totalReachable = accumulateRetained(postOrder, doms, retPost);
            arrays.release(doms);

            LongVector retained = arrays.longs("retained", n, AccessHint.RANDOM);
            postOrder.hint(AccessHint.SEQUENTIAL);
            EngineParallelism.split(0, postCount - 1,
                    EngineParallelism.slotsFor(postCount, parallelism), (slot, from, to) -> {
                        for (int i = (int) from; i < to; i++) {
                            retained.set(postOrder.get(i), retPost.get(i));
                        }
                    });
            arrays.release(retPost);
            arrays.release(postOrder);
            mark("Retained sizes");

            if (droppedEdges > 0) {
                phases.append(String.format("    Filtered %,d edges by reference strength (%s)%n",
                        droppedEdges, options));
            }
            phases.append(String.format("    Parallelism %d%s%n", parallelism,
                    arrays.spilling() ? " (disk-spilling mode runs single-threaded)" : ""));
            return new DominatorTree(n, arrays, idom, retained,
                    totalReachable, postCount - 1, passes, phases.toString(), options, false);
        }

        private void mark(String name) {
            long now = System.nanoTime();
            phases.append(String.format("    %-20s %,8d ms%n", name,
                    (now - phaseStart) / 1_000_000));
            phaseStart = now;
        }

        // ---- Step 1: Collect GC roots ----

        /** Prefers the HEAP_ROOTS section and falls back to scanning per-object GC root flags. */
        private void collectRoots() {
            isRootBits = new long[(n + 63) >>> 6];
            int count = 0;
            int[] roots = new int[Math.max(16, graph.roots().count())];
            for (int i = 0; i < graph.roots().count(); i++) {
                int oid = graph.roots().objectIdAt(i);
                if (oid >= 0 && oid < n && !testBit(isRootBits, oid)) {
                    setBit(isRootBits, oid);
                    if (count == roots.length) {
                        roots = Arrays.copyOf(roots, roots.length * 2);
                    }
                    roots[count++] = oid;
                }
            }
            if (count == 0) {
                for (int oid = 0; oid < n; oid++) {
                    if (graph.isGcRoot(oid) && !testBit(isRootBits, oid)) {
                        setBit(isRootBits, oid);
                        if (count == roots.length) {
                            roots = Arrays.copyOf(roots, Math.max(16, roots.length * 2));
                        }
                        roots[count++] = oid;
                    }
                }
            }
            rootIds = Arrays.copyOf(roots, count);
        }

        /**
         * Extracts outgoing edges into a compact CSR representation so subsequent random-access
         * traversals never hit the raw snapshot sections.
         *
         * <p>In a 100M-object, 300M-edge snapshot, raw object and reference sections occupy ~4.5 GB,
         * causing severe disk thrashing under DFS random access. Compacting to {@code outStart}
         * (4 bytes/object) and {@code outTarget} (4 bytes/edge) shrinks the working set to 1.6 GB
         * via a single sequential scan. Reference-strength filtering is applied here once so all
         * downstream stages operate purely on retained edges.
         */
        private void buildOutgoingIndex() {
            long edgeCount = graph.refCount();
            if (edgeCount > Integer.MAX_VALUE - 8) {
                throw new IllegalArgumentException("Reference edge count (" + edgeCount
                        + ") exceeds 32-bit array index limit");
            }
            boolean filter = !options.retainsAll();
            outStart = arrays.ints("outStart", (long) n + 1, AccessHint.SEQUENTIAL);
            outTarget = arrays.ints("outTarget", edgeCount, AccessHint.SEQUENTIAL);
            int slots = EngineParallelism.slotsFor(n, parallelism);
            int end = slots > 1
                    ? buildOutgoingIndexParallel(edgeCount, filter, slots)
                    : buildOutgoingIndexSerial(edgeCount, filter);
            outStart.set(n, end);
            outStart.hint(AccessHint.RANDOM);
            outTarget.hint(AccessHint.RANDOM);
        }

        /** @return number of edges written into the compact outgoing table */
        private int buildOutgoingIndexSerial(long edgeCount, boolean filter) {
            int at = 0;
            for (int u = 0; u < n; u++) {
                outStart.set(u, at);
                long start = graph.refStartOf(u);
                int count = graph.refCountOf(u);
                if (at + (long) count > edgeCount) {
                    throw new IllegalArgumentException("Outgoing edges of object " + u
                            + " exceed reference section bounds (inconsistent refStart/refCount)");
                }
                for (int k = 0; k < count; k++) {
                    long edge = start + k;
                    if (filter && !options.retains(graph.refStrengthAt(edge))) {
                        droppedEdges++;
                        continue;
                    }
                    outTarget.set(at++, graph.refTargetAt(edge));
                }
            }
            return at;
        }

        /**
         * Parallel two-pass CSR build: each partition first counts retained edges, prefix sums
         * establish disjoint write offsets, and each partition writes its slice in exact object-ID
         * order—producing an output identical to the serial pass.
         */
        private int buildOutgoingIndexParallel(long edgeCount, boolean filter, int slots) {
            long[] kept = new long[slots];
            long[] dropped = new long[slots];
            EngineParallelism.split(0, n, slots, (slot, from, to) -> {
                long keep = 0;
                long drop = 0;
                for (int u = (int) from; u < to; u++) {
                    int count = graph.refCountOf(u);
                    if (!filter) {
                        keep += count;
                        continue;
                    }
                    long start = graph.refStartOf(u);
                    for (int k = 0; k < count; k++) {
                        if (options.retains(graph.refStrengthAt(start + k))) {
                            keep++;
                        } else {
                            drop++;
                        }
                    }
                }
                kept[slot] = keep;
                dropped[slot] = drop;
            });
            long[] base = new long[slots + 1];
            for (int i = 0; i < slots; i++) {
                base[i + 1] = base[i] + kept[i];
                droppedEdges += dropped[i];
            }
            if (base[slots] > edgeCount) {
                throw new IllegalArgumentException("Collected outgoing edges (" + base[slots]
                        + ") exceed reference section count (" + edgeCount + ")");
            }
            EngineParallelism.split(0, n, slots, (slot, from, to) -> {
                int at = (int) base[slot];
                for (int u = (int) from; u < to; u++) {
                    outStart.set(u, at);
                    long start = graph.refStartOf(u);
                    int count = graph.refCountOf(u);
                    if (at + (long) count > edgeCount) {
                        throw new IllegalArgumentException("Outgoing edges of object " + u
                                + " exceed reference section bounds (inconsistent refStart/refCount)");
                    }
                    for (int k = 0; k < count; k++) {
                        long edge = start + k;
                        if (filter && !options.retains(graph.refStrengthAt(edge))) {
                            continue;
                        }
                        outTarget.set(at++, graph.refTargetAt(edge));
                    }
                }
            });
            return (int) base[slots];
        }

        // ---- Step 2: Iterative DFS from super-root to assign post-order numbers ----

        /**
         * Assigns DFS post-order numbers so reverse post-order iteration visits most predecessors
         * before a node, enabling rapid CHK convergence.
         */
        private void depthFirstPostOrder(IntVector postOrder) {
            long[] discovered = new long[(n + 1 + 63) >>> 6];
            IntVector stackNode = arrays.ints("dfsNode", (long) n + 1, AccessHint.SEQUENTIAL);
            IntVector stackCursor = arrays.ints("dfsCursor", (long) n + 1, AccessHint.SEQUENTIAL);

            int sp = 0;
            int node = superRoot;
            int cursor = 0;
            int degree = rootIds.length;
            int refStart = 0;
            setBit(discovered, superRoot);

            while (true) {
                if (cursor < degree) {
                    int child = node == superRoot
                            ? rootIds[cursor]
                            : outTarget.get(refStart + cursor);
                    cursor++;
                    if (child >= 0 && child < n && !testBit(discovered, child)) {
                        setBit(discovered, child);
                        stackNode.set(sp, node);
                        stackCursor.set(sp, cursor);
                        sp++;
                        node = child;
                        cursor = 0;
                        refStart = outStart.get(child);
                        degree = outStart.get(child + 1) - refStart;
                    }
                    continue;
                }
                postOrder.set(postCount++, node);
                if (sp == 0) {
                    break;
                }
                sp--;
                node = stackNode.get(sp);
                cursor = stackCursor.get(sp);
                if (node == superRoot) {
                    degree = rootIds.length;
                    refStart = 0;
                } else {
                    refStart = outStart.get(node);
                    degree = outStart.get(node + 1) - refStart;
                }
            }

            arrays.release(stackNode);
            arrays.release(stackCursor);
        }

        /** Builds the {@code objectId -> postOrder} lookup table and marks reachable and root bitsets. */
        private void numberByPostOrder(IntVector postOrder, IntVector postNum) {
            reachableBits = new long[(n + 63) >>> 6];
            rootPostBits = new long[(postCount + 63) >>> 6];
            postOrder.hint(AccessHint.SEQUENTIAL);
            for (int i = 0; i < postCount; i++) {
                int node = postOrder.get(i);
                if (node == superRoot) {
                    continue;
                }
                postNum.set(node, i);
                setBit(reachableBits, node);
                if (testBit(isRootBits, node)) {
                    setBit(rootPostBits, i);
                }
            }
            postOrder.hint(AccessHint.RANDOM);
        }

        // ---- Step 3: Build predecessor CSR indexed by post-order number ----

        /** Counts incoming edges per post-order index into {@code predOffset[i+1]}, then computes prefix sums in place. */
        private long countPredecessors(IntVector postNum, IntVector predOffset) {
            outStart.hint(AccessHint.SEQUENTIAL);
            outTarget.hint(AccessHint.SEQUENTIAL);
            int slots = EngineParallelism.slotsFor(n, parallelism);
            // Multiple threads may target the same destination object, requiring atomic increments when parallel.
            boolean atomic = slots > 1;
            EngineParallelism.split(0, n, slots, (slot, from, to) -> {
                for (int u = (int) from; u < to; u++) {
                    if (!testBit(reachableBits, u)) {
                        continue;
                    }
                    int begin = outStart.get(u);
                    int stop = outStart.get(u + 1);
                    for (int e = begin; e < stop; e++) {
                        int v = outTarget.get(e);
                        if (v >= 0 && v < n && testBit(reachableBits, v)) {
                            long at = postNum.get(v) + 1L;
                            if (atomic) {
                                predOffset.getAndIncrementAtomic(at);
                            } else {
                                predOffset.increment(at);
                            }
                        }
                    }
                }
            });
            predOffset.hint(AccessHint.SEQUENTIAL);
            long total = 0;
            for (int i = 0; i < postCount; i++) {
                total += predOffset.get(i + 1);
                if (total > Integer.MAX_VALUE - 8) {
                    throw new IllegalArgumentException("Reachable reference edges exceed "
                            + Integer.MAX_VALUE + ", beyond 32-bit CSR limit");
                }
                predOffset.set(i + 1, (int) total);
            }
            return total;
        }

        /**
         * Populates {@code predList} in post-order buckets so random writes stay confined within
         * the page cache rather than thrashing across a multi-GB predecessor table.
         *
         * <p>Under parallel execution, atomic cursor increments may permute the relative order of
         * predecessors for a given node. Because lowest-common-dominator intersection is both
         * commutative and associative, predecessor ordering affects at most intermediate iteration
         * count, never the final fixed point.
         */
        private void fillPredecessors(IntVector postNum, IntVector predOffset,
                                      IntVector predList, long predTotal) {
            int buckets = chooseBuckets(predTotal);
            int span = (postCount + buckets - 1) / buckets;
            for (int b = 0; b < buckets; b++) {
                int lo = b * span;
                int hi = Math.min(postCount, lo + span);
                if (lo >= hi) {
                    break;
                }
                IntVector cursor = arrays.ints("predCursor", hi - lo, AccessHint.RANDOM);
                for (int j = lo; j < hi; j++) {
                    cursor.set(j - lo, predOffset.get(j));
                }
                final int low = lo;
                final int high = hi;
                int slots = EngineParallelism.slotsFor(n, parallelism);
                boolean atomic = slots > 1;
                EngineParallelism.split(0, n, slots, (part, from, to) -> {
                    for (int u = (int) from; u < to; u++) {
                        if (!testBit(reachableBits, u)) {
                            continue;
                        }
                        int pu = postNum.get(u);
                        int begin = outStart.get(u);
                        int stop = outStart.get(u + 1);
                        for (int e = begin; e < stop; e++) {
                            int v = outTarget.get(e);
                            if (v < 0 || v >= n || !testBit(reachableBits, v)) {
                                continue;
                            }
                            int pv = postNum.get(v);
                            if (pv < low || pv >= high) {
                                continue;
                            }
                            int at;
                            if (atomic) {
                                at = cursor.getAndIncrementAtomic(pv - low);
                            } else {
                                at = cursor.get(pv - low);
                                cursor.set(pv - low, at + 1);
                            }
                            predList.set(at, pu);
                        }
                    }
                });
                arrays.release(cursor);
            }
        }

        /**
         * Chooses the number of post-order buckets so each bucket's slice of {@code predList},
         * its cursor vector, and {@code postNum} fit within the page cache budget.
         */
        private int chooseBuckets(long predTotal) {
            long capacity = arrays.pageCacheCapacityBytes();
            if (capacity <= 0) {
                return 1;
            }
            long randomBytes = 4L * n;                       // postNum
            long budget = (long) (capacity * 0.75) - randomBytes;
            if (budget <= 0) {
                return 32;
            }
            long perBucket = 4L * predTotal + 4L * postCount;
            int buckets = (int) Math.min(32, Math.max(1, (perBucket + budget - 1) / budget));
            return buckets;
        }

        // ---- Step 4: CHK iterative immediate-dominator solver ----

        /**
         * Solves immediate dominators in post-order coordinates where larger indices lie closer to
         * the super-root.
         */
        private int iterate(IntVector predOffset, IntVector predList, IntVector doms) {
            doms.fill(-1);
            int rootPost = postCount - 1;
            doms.set(rootPost, rootPost);
            int slots = EngineParallelism.slotsFor(postCount, parallelism);
            if (slots > 1) {
                return iterateParallel(predOffset, predList, doms, rootPost, slots);
            }
            return iterateSerial(predOffset, predList, doms, rootPost, 0);
        }

        /**
         * @param resume initial pass counter when falling back from parallel iteration
         */
        private int iterateSerial(IntVector predOffset, IntVector predList, IntVector doms,
                                  int rootPost, int resume) {
            int block = blockSize();
            boolean changed = true;
            int passes = resume;
            while (changed) {
                changed = false;
                passes++;
                for (int start = postCount - 2; start >= 0; start -= block) {
                    int stop = Math.max(0, start - block + 1);
                    for (int i = start; i >= stop; i--) {
                        int newIdom = -1;
                        long from = predOffset.get(i);
                        long to = predOffset.get(i + 1);
                        for (long p = from; p < to; p++) {
                            int pp = predList.get(p);
                            if (doms.get(pp) == -1) {
                                continue;   // Predecessor not yet initialized in this pass
                            }
                            newIdom = newIdom == -1 ? pp : intersect(pp, newIdom, doms);
                        }
                        if (testBit(rootPostBits, i)) {
                            // GC roots also have the virtual super-root as an implicit predecessor
                            newIdom = newIdom == -1 ? rootPost : intersect(rootPost, newIdom, doms);
                        }
                        if (newIdom != -1 && doms.get(i) != newIdom) {
                            doms.set(i, newIdom);
                            changed = true;
                        }
                    }
                }
            }
            return passes;
        }

        /**
         * Parallel CHK fixed-point iteration across contiguous post-order ranges with a thread
         * join barrier between passes.
         *
         * <p>Correctness holds because CHK has a unique fixed point and each pass joins all worker
         * threads: a pass with zero updates observed a completely quiescent, barrier-synchronized
         * {@code doms} state. Monotonicity ({@code newIdom > current}) guarantees termination;
         * if a non-monotonic step is ever observed, execution safely finishes via
         * {@link #iterateSerial}.
         */
        private int iterateParallel(IntVector predOffset, IntVector predList, IntVector doms,
                                    int rootPost, int slots) {
            boolean[] changedBy = new boolean[slots];
            boolean[] backwardBy = new boolean[slots];
            int passes = 0;
            while (true) {
                passes++;
                Arrays.fill(changedBy, false);
                Arrays.fill(backwardBy, false);
                EngineParallelism.split(0, postCount - 1, slots, (slot, from, to) -> {
                    boolean local = false;
                    boolean backward = false;
                    for (int i = (int) to - 1; i >= from; i--) {
                        int current = doms.get(i);
                        int newIdom = -1;
                        long begin = predOffset.get(i);
                        long stop = predOffset.get(i + 1);
                        for (long p = begin; p < stop; p++) {
                            int pp = predList.get(p);
                            if (doms.get(pp) == -1) {
                                continue;   // Predecessor not yet initialized in this pass
                            }
                            if (newIdom == -1) {
                                newIdom = pp;
                                continue;
                            }
                            int merged = intersectOrUnknown(pp, newIdom, doms);
                            if (merged != -1) {
                                newIdom = merged;
                            }
                        }
                        if (testBit(rootPostBits, i)) {
                            // GC roots also have the virtual super-root as an implicit predecessor
                            if (newIdom == -1) {
                                newIdom = rootPost;
                            } else {
                                int merged = intersectOrUnknown(rootPost, newIdom, doms);
                                if (merged != -1) {
                                    newIdom = merged;
                                }
                            }
                        }
                        if (newIdom > current) {
                            doms.set(i, newIdom);
                            local = true;
                        } else if (newIdom != -1 && newIdom < current) {
                            backward = true;
                        }
                    }
                    changedBy[slot] = local;
                    backwardBy[slot] = backward;
                });
                boolean changed = false;
                boolean backward = false;
                for (int i = 0; i < slots; i++) {
                    changed |= changedBy[i];
                    backward |= backwardBy[i];
                }
                if (!changed) {
                    return backward
                            ? iterateSerial(predOffset, predList, doms, rootPost, passes)
                            : passes;
                }
            }
        }

        /** Post-order block size (~1/8 of page cache) to bound sequential page footprint during CHK sweeps. */
        private int blockSize() {
            long capacity = arrays.pageCacheCapacityBytes();
            if (capacity <= 0) {
                return 1 << 30;
            }
            return (int) Math.max(1 << 16, Math.min(1 << 30, capacity / 8 / 4));
        }

        // ---- Step 5: Map post-order dominators back to object IDs ----

        private void translateToObjectIds(IntVector postOrder, IntVector doms, IntVector idom) {
            idom.fill(UNREACHABLE);
            postOrder.hint(AccessHint.RANDOM);
            doms.hint(AccessHint.SEQUENTIAL);
            // Each post-order index maps to a distinct object ID, so parallel writes are disjoint.
            EngineParallelism.split(0, postCount - 1,
                    EngineParallelism.slotsFor(postCount, parallelism), (slot, from, to) -> {
                        for (int i = (int) from; i < to; i++) {
                            int node = postOrder.get(i);
                            int dominator = postOrder.get(doms.get(i));
                            idom.set(node, dominator == superRoot ? SUPER_ROOT : dominator);
                        }
                    });
            doms.hint(AccessHint.RANDOM);
        }

        // ---- Step 6: Two-pass Retained Size accumulation ----

        /**
         * Initializes each node with its Shallow Size, then sweeps in ascending post-order to add
         * each subtree's total into its immediate dominator without allocating a child index.
         *
         * @return total Shallow Size of all reachable objects
         */
        private long accumulateRetained(IntVector postOrder, IntVector doms, LongVector retPost) {
            postOrder.hint(AccessHint.SEQUENTIAL);
            // Pass 1 writes disjoint slots and runs in parallel; Pass 2 must run sequentially in
            // ascending post-order so children finish before their dominator propagates upward.
            EngineParallelism.split(0, postCount - 1,
                    EngineParallelism.slotsFor(postCount, parallelism), (slot, from, to) -> {
                        for (int i = (int) from; i < to; i++) {
                            retPost.set(i, graph.shallowSizeOf(postOrder.get(i)));
                        }
                    });
            doms.hint(AccessHint.SEQUENTIAL);
            int rootPost = postCount - 1;
            long totalReachable = 0;
            for (int i = 0; i < postCount - 1; i++) {
                int parent = doms.get(i);
                long value = retPost.get(i);
                if (parent == rootPost) {
                    totalReachable += value;
                } else {
                    retPost.add(parent, value);
                }
            }
            return totalReachable;
        }
    }

    /**
     * Lowest common ancestor of two post-order nodes in {@code doms}, climbing from smaller
     * post-order indices toward larger ones.
     */
    private static int intersect(int a, int b, IntVector doms) {
        while (a != b) {
            while (a < b) {
                a = doms.get(a);
            }
            while (b < a) {
                b = doms.get(b);
            }
        }
        return a;
    }

    /**
     * Parallel-safe variant of {@link #intersect} that returns -1 if an uninitialized (-1) slot
     * written concurrently on another thread has not yet become visible.
     */
    private static int intersectOrUnknown(int a, int b, IntVector doms) {
        while (a != b) {
            while (a < b) {
                a = doms.get(a);
                if (a < 0) {
                    return -1;
                }
            }
            while (b < a) {
                b = doms.get(b);
                if (b < 0) {
                    return -1;
                }
            }
        }
        return a;
    }

    private static void setBit(long[] bits, int index) {
        bits[index >>> 6] |= 1L << (index & 63);
    }

    private static boolean testBit(long[] bits, int index) {
        return (bits[index >>> 6] & (1L << (index & 63))) != 0;
    }

    // ---------------- Query API ----------------
    //
    // In disk-spilling mode, the page cache and last-accessed page are mutable state shared across
    // server requests, so reads synchronize on this; in heap mode, vectors are immutable arrays
    // and require no synchronization.

    public int objectCount() {
        return objectCount;
    }

    /**
     * Immediate dominator of {@code objectId}, {@link #SUPER_ROOT} if top-level, or
     * {@link #UNREACHABLE} if unreachable.
     */
    public int idomOf(int objectId) {
        if (!spilling) {
            return idom.get(objectId);
        }
        synchronized (this) {
            return idom.get(objectId);
        }
    }

    public boolean isReachable(int objectId) {
        return idomOf(objectId) != UNREACHABLE;
    }

    /** Retained Size in bytes freed if {@code objectId} is collected (0 for unreachable objects). */
    public long retainedSize(int objectId) {
        if (!spilling) {
            return retained.get(objectId);
        }
        synchronized (this) {
            return retained.get(objectId);
        }
    }

    /** Immediate children in the Dominator Tree, sorted by descending Retained Size. */
    public int[] childrenOf(int objectId) {
        return sortedChildren(objectId);
    }

    /** Top-level dominators (direct children of the virtual super-root), sorted by descending Retained Size. */
    public int[] topLevelObjects() {
        return sortedChildren(objectCount);
    }

    private int[] sortedChildren(int parentIndex) {
        int[] result;
        synchronized (this) {
            ensureChildIndex();
            int from = childOffset.get(parentIndex);
            int to = childOffset.get(parentIndex + 1);
            result = new int[to - from];
            for (int i = 0; i < result.length; i++) {
                result[i] = childList.get(from + i);
            }
        }
        sortByRetainedDesc(result, 0, result.length - 1);
        return result;
    }

    public int childCountOf(int objectId) {
        synchronized (this) {
            ensureChildIndex();
            return childOffset.get(objectId + 1) - childOffset.get(objectId);
        }
    }

    /** Index representing the virtual super-root in the CSR child index. */
    public int superRootIndex() {
        return objectCount;
    }

    /**
     * Raw CSR child range start index for {@code parentIndex} (use with {@link #childAt(int)}
     * for allocation-free full-tree traversals).
     */
    public int childRangeStart(int parentIndex) {
        synchronized (this) {
            ensureChildIndex();
            return childOffset.get(parentIndex);
        }
    }

    public int childRangeEnd(int parentIndex) {
        synchronized (this) {
            ensureChildIndex();
            return childOffset.get(parentIndex + 1);
        }
    }

    public int childAt(int index) {
        synchronized (this) {
            ensureChildIndex();
            return childList.get(index);
        }
    }

    /** Lazily constructs the CSR child index upon first tree-expansion or subtree query. */
    private void ensureChildIndex() {
        if (childList != null) {
            return;
        }
        IntVector offset = arrays.ints("childOffset", (long) objectCount + 2, AccessHint.RANDOM);
        for (int node = 0; node < objectCount; node++) {
            int parent = idom.get(node);
            if (parent == UNREACHABLE) {
                continue;
            }
            offset.increment((parent == SUPER_ROOT ? objectCount : parent) + 1);
        }
        offset.hint(AccessHint.SEQUENTIAL);
        int running = 0;
        for (int i = 0; i < objectCount + 1; i++) {
            running += offset.get(i + 1);
            offset.set(i + 1, running);
        }
        IntVector list = arrays.ints("childList", running, AccessHint.RANDOM);
        IntVector cursor = arrays.ints("childCursor", (long) objectCount + 2, AccessHint.RANDOM);
        offset.hint(AccessHint.SEQUENTIAL);
        for (int i = 0; i < objectCount + 2; i++) {
            cursor.set(i, offset.get(i));
        }
        offset.hint(AccessHint.RANDOM);
        for (int node = 0; node < objectCount; node++) {
            int parent = idom.get(node);
            if (parent == UNREACHABLE) {
                continue;
            }
            int slot = parent == SUPER_ROOT ? objectCount : parent;
            int at = cursor.get(slot);
            cursor.set(slot, at + 1);
            list.set(at, node);
        }
        arrays.release(cursor);
        this.childOffset = offset;
        this.childList = list;
    }

    /** Number of reachable objects in the heap. */
    public int reachableCount() {
        return reachableCount;
    }

    /** Total Shallow Size of all reachable objects in bytes. */
    public long totalReachableSize() {
        return totalReachableSize;
    }

    /** Multi-line per-phase timing breakdown. */
    public String phaseReport() {
        return phaseReport;
    }

    /** Number of CHK fixed-point passes executed before convergence. */
    public int iterationPasses() {
        return iterationPasses;
    }

    /** Returns whether work arrays are spilled to disk. */
    public boolean spilling() {
        return spilling;
    }

    /** Reference strength options used to compute this Dominator Tree. */
    public RetainedOptions options() {
        return options;
    }

    /** Returns {@code true} if loaded from {@link DominatorTreeCache}, or {@code false} if computed directly. */
    public boolean fromCache() {
        return fromCache;
    }

    // Package-private vector accessors for DominatorTreeCache serialization (caller must hold monitor if shared).
    IntVector idomVector() {
        return idom;
    }

    LongVector retainedVector() {
        return retained;
    }

    /** Single-line summary of storage mode and page-cache statistics. */
    public String storageSummary() {
        return arrays.summary();
    }

    /**
     * Peak concurrent bytes allocated across live work arrays during computation
     * (see {@link WorkArrays#peakArrayBytes()}).
     */
    public long peakWorkArrayBytes() {
        return arrays.peakArrayBytes();
    }

    /**
     * Returns up to {@code n} object IDs with the largest Retained Sizes in descending order,
     * selected in a single pass via a size-{@code n} min-heap.
     */
    public int[] topDominators(int n) {
        if (n <= 0) {
            return new int[0];
        }
        int capacity = Math.min(n, objectCount);
        int[] heapObj = new int[capacity];
        long[] heapVal = new long[capacity];
        int size = 0;
        synchronized (this) {
            for (int oid = 0; oid < objectCount; oid++) {
                long value = retained.get(oid);
                if (value <= 0) {
                    continue;
                }
                if (size < capacity) {
                    heapObj[size] = oid;
                    heapVal[size] = value;
                    siftUp(heapObj, heapVal, size);
                    size++;
                } else if (value > heapVal[0]) {
                    heapObj[0] = oid;
                    heapVal[0] = value;
                    siftDown(heapObj, heapVal, 0, size);
                }
            }
        }
        int[] result = Arrays.copyOf(heapObj, size);
        sortByRetainedDesc(result, 0, size - 1);
        return result;
    }

    /**
     * Iteratively visits every object in {@code objectId}'s Dominator Tree subtree (including
     * {@code objectId} itself) using an explicit stack.
     */
    public void forEachInSubtree(int objectId, IntConsumer visitor) {
        int[] stack = new int[64];
        int sp = 0;
        stack[sp++] = objectId;
        while (sp > 0) {
            int node = stack[--sp];
            visitor.accept(node);
            int from;
            int to;
            synchronized (this) {
                ensureChildIndex();
                from = childOffset.get(node);
                to = childOffset.get(node + 1);
                int need = sp + (to - from);
                if (need > stack.length) {
                    stack = Arrays.copyOf(stack, Math.max(need, stack.length * 2));
                }
                for (int i = from; i < to; i++) {
                    stack[sp++] = childList.get(i);
                }
            }
        }
    }

    /** Releases underlying work arrays and deletes disk-spilled temporary files immediately. */
    @Override
    public void close() {
        cleanable.clean();
    }

    // ---------------- Sorting & Min-Heap Helpers ----------------

    private long retainedForSort(int objectId) {
        return retainedSize(objectId);
    }

    /** In-place primitive quicksort + insertion sort by descending Retained Size. */
    private void sortByRetainedDesc(int[] a, int lo, int hi) {
        while (lo < hi) {
            if (hi - lo < 16) {
                for (int i = lo + 1; i <= hi; i++) {
                    int v = a[i];
                    long key = retainedForSort(v);
                    int j = i - 1;
                    while (j >= lo && retainedForSort(a[j]) < key) {
                        a[j + 1] = a[j];
                        j--;
                    }
                    a[j + 1] = v;
                }
                return;
            }
            int mid = lo + ((hi - lo) >> 1);
            long pivot = medianOfThree(retainedForSort(a[lo]), retainedForSort(a[mid]),
                    retainedForSort(a[hi]));
            int i = lo;
            int j = hi;
            while (i <= j) {
                while (retainedForSort(a[i]) > pivot) {
                    i++;
                }
                while (retainedForSort(a[j]) < pivot) {
                    j--;
                }
                if (i <= j) {
                    int t = a[i];
                    a[i] = a[j];
                    a[j] = t;
                    i++;
                    j--;
                }
            }
            // Recurse on the smaller partition and tail-loop on the larger one to bound stack depth to O(log n).
            if (j - lo < hi - i) {
                sortByRetainedDesc(a, lo, j);
                lo = i;
            } else {
                sortByRetainedDesc(a, i, hi);
                hi = j;
            }
        }
    }

    private static long medianOfThree(long a, long b, long c) {
        if (a > b) {
            long t = a;
            a = b;
            b = t;
        }
        if (b > c) {
            b = c;
        }
        return Math.max(a, b);
    }

    private static void siftUp(int[] heapObj, long[] heapVal, int index) {
        while (index > 0) {
            int parent = (index - 1) >>> 1;
            if (heapVal[parent] <= heapVal[index]) {
                break;
            }
            swap(heapObj, heapVal, parent, index);
            index = parent;
        }
    }

    private static void siftDown(int[] heapObj, long[] heapVal, int index, int size) {
        while (true) {
            int left = index * 2 + 1;
            if (left >= size) {
                return;
            }
            int smallest = left;
            int right = left + 1;
            if (right < size && heapVal[right] < heapVal[left]) {
                smallest = right;
            }
            if (heapVal[index] <= heapVal[smallest]) {
                return;
            }
            swap(heapObj, heapVal, index, smallest);
            index = smallest;
        }
    }

    private static void swap(int[] heapObj, long[] heapVal, int a, int b) {
        int o = heapObj[a];
        heapObj[a] = heapObj[b];
        heapObj[b] = o;
        long v = heapVal[a];
        heapVal[a] = heapVal[b];
        heapVal[b] = v;
    }
}
