package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Class histogram summarizing instance counts, Shallow Sizes, and Retained Sizes per class.
 *
 * <p>Note on Retained Size: summing the Retained Size of every instance of a class produces an
 * <b>upper bound</b> rather than an exact value because nested instances (for example, one
 * {@code HashMap} retaining another {@code HashMap}) have overlapping retained sets. Accordingly,
 * {@link Entry#retainedSizeSum()} is explicitly named {@code retainedSizeSum} and is intended for
 * ranking suspects; call {@link #retainedSetSize(int)} for the exact deduplicated retained set size
 * via a Dominator Tree traversal.
 *
 * <p>When heap marking was performed prior to snapshot capture, each row also reports the number
 * and Shallow Size of instances allocated since the mark (see {@link #markPresent()}). In unmarked
 * snapshots those fields are always 0.
 */
public final class ClassHistogram {

    /**
     * Maximum combined memory budget (32 MB) for thread-private accumulators during parallel scans.
     *
     * <p>Each worker thread allocates {@code 24 * classCount} bytes ({@code 40 * classCount} when
     * heap marking is present). Typical snapshots have thousands to tens of thousands of classes
     * (~4.8 MB across 10 threads for 20,000 classes); snapshots with 100,000+ classes automatically
     * cap thread count to stay within this memory budget.
     */
    static final long PRIVATE_COUNTER_BUDGET_BYTES = 32L << 20;

    /**
     * Single class row in the histogram.
     *
     * @param retainedSizeSum simple sum of per-instance Retained Sizes (upper bound; may double-count nested instances)
     * @param newInstances    instances allocated after heap mark (0 when unmarked)
     * @param newShallowSize  total Shallow Size of instances allocated after heap mark (0 when unmarked)
     */
    public record Entry(int classId, String className, long instanceCount,
                        long shallowSize, long retainedSizeSum,
                        long newInstances, long newShallowSize) {

        /** Convenience constructor omitting heap-mark fields. */
        public Entry(int classId, String className, long instanceCount,
                     long shallowSize, long retainedSizeSum) {
            this(classId, className, instanceCount, shallowSize, retainedSizeSum, 0, 0);
        }

        /** Average Shallow Size per instance in bytes. */
        public long averageShallowSize() {
            return instanceCount == 0 ? 0 : shallowSize / instanceCount;
        }
    }

    private final HeapGraph graph;
    private final DominatorTree dominators;
    private final Entry[] entries;
    private final long totalInstances;
    private final long totalShallow;
    private final boolean markPresent;
    private final long newInstances;
    private final long newShallow;

    private ClassHistogram(HeapGraph graph, DominatorTree dominators, Entry[] entries,
                           long totalInstances, long totalShallow,
                           boolean markPresent, long newInstances, long newShallow) {
        this.graph = graph;
        this.dominators = dominators;
        this.entries = entries;
        this.totalInstances = totalInstances;
        this.totalShallow = totalShallow;
        this.markPresent = markPresent;
        this.newInstances = newInstances;
        this.newShallow = newShallow;
    }

    /** Computes instance counts and Shallow Sizes only ({@code retainedSizeSum} is 0). */
    public static ClassHistogram compute(HeapGraph graph) {
        return compute(graph, null);
    }

    /**
     * Computes instance counts, Shallow Sizes, Retained Size sums, and post-mark allocation counts
     * in a single pass over the object table (parallelized when appropriate; see {@link #accumulate}).
     */
    public static ClassHistogram compute(HeapGraph graph, DominatorTree dominators) {
        int classCount = graph.classes().size();
        long[] instances = new long[classCount];
        long[] shallow = new long[classCount];
        long[] retained = new long[classCount];
        // Only count post-mark allocations when the snapshot actually recorded a heap mark;
        // otherwise FLAG_OLD is 0 everywhere and every object would falsely appear new.
        final boolean marked = graph.markPresent();
        long[] fresh = marked ? new long[classCount] : null;
        long[] freshShallow = marked ? new long[classCount] : null;

        int n = graph.objectCount();
        long[] totals = accumulate(graph, dominators, classCount, n,
                instances, shallow, retained, fresh, freshShallow);
        long totalInstances = totals[0];
        long totalShallow = totals[1];

        ClassTable classes = graph.classes();
        List<Entry> list = new ArrayList<>();
        for (int classId = 0; classId < classCount; classId++) {
            if (instances[classId] == 0) {
                continue;   // Omit classes with zero instances to keep the histogram free of noise
            }
            list.add(new Entry(classId, classes.displayName(classId), instances[classId],
                    shallow[classId], retained[classId],
                    marked ? fresh[classId] : 0, marked ? freshShallow[classId] : 0));
        }
        Entry[] array = list.toArray(new Entry[0]);
        Arrays.sort(array, Comparator.comparingLong(Entry::shallowSize).reversed());
        return new ClassHistogram(graph, dominators, array, totalInstances, totalShallow,
                marked, totals[2], totals[3]);
    }

    /**
     * Scans the object table and accumulates per-class metrics.
     *
     * <p>Parallelism partitions contiguous object IDs across worker threads, each updating private
     * {@code long[classCount]} arrays that are summed at the end without locks, atomic operations,
     * or false sharing. Two cases fall back to single-threaded execution or reduced parallelism:
     * disk-spilling {@link DominatorTree} (whose page cache is synchronized) and snapshots with
     * very large class tables (bounded by {@link #PRIVATE_COUNTER_BUDGET_BYTES}).
     *
     * @param fresh        per-class post-mark instance counts, or null when unmarked
     * @param freshShallow per-class post-mark Shallow Sizes, or null when unmarked
     * @return four-element array: total instances, total Shallow Size, new instances, new Shallow Size
     */
    private static long[] accumulate(HeapGraph graph, DominatorTree dominators, int classCount,
                                     int n, long[] instances, long[] shallow, long[] retained,
                                     long[] fresh, long[] freshShallow) {
        int level = dominators != null && dominators.spilling() ? 1 : EngineParallelism.level();
        final long bytesPerClass = fresh != null ? 40L : 24L;
        if (classCount > 0) {
            long affordable = PRIVATE_COUNTER_BUDGET_BYTES / (bytesPerClass * classCount);
            level = (int) Math.max(1, Math.min(level, affordable));
        }
        int slots = EngineParallelism.slotsFor(n, level);
        if (slots <= 1) {
            long[] totals = new long[4];
            scan(graph, dominators, classCount, 0, n, instances, shallow, retained,
                    fresh, freshShallow, totals);
            return totals;
        }
        long[][] partInstances = new long[slots][classCount];
        long[][] partShallow = new long[slots][classCount];
        long[][] partRetained = new long[slots][classCount];
        long[][] partFresh = fresh != null ? new long[slots][classCount] : null;
        long[][] partFreshShallow = fresh != null ? new long[slots][classCount] : null;
        long[][] partTotals = new long[slots][4];
        EngineParallelism.split(0, n, slots, (slot, from, to) ->
                scan(graph, dominators, classCount, (int) from, (int) to,
                        partInstances[slot], partShallow[slot], partRetained[slot],
                        partFresh != null ? partFresh[slot] : null,
                        partFreshShallow != null ? partFreshShallow[slot] : null,
                        partTotals[slot]));
        long[] totals = new long[4];
        for (int slot = 0; slot < slots; slot++) {
            for (int c = 0; c < classCount; c++) {
                instances[c] += partInstances[slot][c];
                shallow[c] += partShallow[slot][c];
                retained[c] += partRetained[slot][c];
                if (fresh != null) {
                    fresh[c] += partFresh[slot][c];
                    freshShallow[c] += partFreshShallow[slot][c];
                }
            }
            for (int i = 0; i < totals.length; i++) {
                totals[i] += partTotals[slot][i];
            }
        }
        return totals;
    }

    /** Accumulates metrics over object ID range {@code [from, to)}; shared by serial and parallel paths. */
    private static void scan(HeapGraph graph, DominatorTree dominators, int classCount,
                             int from, int to, long[] instances, long[] shallow,
                             long[] retained, long[] fresh, long[] freshShallow, long[] totals) {
        long totalInstances = 0;
        long totalShallow = 0;
        long totalFresh = 0;
        long totalFreshShallow = 0;
        for (int oid = from; oid < to; oid++) {
            int classId = graph.classIdOf(oid);
            if (classId < 0 || classId >= classCount) {
                continue;   // Skip out-of-range classId from malformed snapshot records
            }
            long size = graph.shallowSizeOf(oid);
            instances[classId]++;
            shallow[classId] += size;
            totalInstances++;
            totalShallow += size;
            if (dominators != null) {
                retained[classId] += dominators.retainedSize(oid);
            }
            // Check FLAG_OLD only when heap marking is present
            if (fresh != null && (graph.flagsOf(oid) & HeapGraph.FLAG_OLD) == 0) {
                fresh[classId]++;
                freshShallow[classId] += size;
                totalFresh++;
                totalFreshShallow += size;
            }
        }
        totals[0] = totalInstances;
        totals[1] = totalShallow;
        totals[2] = totalFresh;
        totals[3] = totalFreshShallow;
    }

    /** All entries ordered by descending Shallow Size. */
    public List<Entry> entries() {
        return List.of(entries);
    }

    public List<Entry> topByShallow(int limit) {
        return List.of(Arrays.copyOf(entries, Math.min(limit, entries.length)));
    }

    public List<Entry> topByRetained(int limit) {
        Entry[] copy = entries.clone();
        Arrays.sort(copy, Comparator.comparingLong(Entry::retainedSizeSum).reversed());
        return List.of(Arrays.copyOf(copy, Math.min(limit, copy.length)));
    }

    /** Finds the entry for {@code classId}, or returns null if the class has no instances. */
    public Entry ofClass(int classId) {
        for (Entry e : entries) {
            if (e.classId() == classId) {
                return e;
            }
        }
        return null;
    }

    /** Finds the entry matching dotted {@code displayName}, or returns null if absent. */
    public Entry ofClassName(String displayName) {
        for (Entry e : entries) {
            if (e.className().equals(displayName)) {
                return e;
            }
        }
        return null;
    }

    public long totalInstances() {
        return totalInstances;
    }

    public long totalShallowSize() {
        return totalShallow;
    }

    /**
     * Returns whether heap marking was active before this heap snapshot was captured.
     *
     * <p>When {@code false}, {@link Entry#newInstances()} and {@link #newInstances()} are 0 because
     * no baseline mark exists rather than because zero allocations occurred.
     */
    public boolean markPresent() {
        return markPresent;
    }

    /** Total objects allocated after heap mark (0 when unmarked). */
    public long newInstances() {
        return newInstances;
    }

    /** Total Shallow Size of objects allocated after heap mark (0 when unmarked). */
    public long newShallowSize() {
        return newShallow;
    }

    /** Entries having at least one post-mark instance, ordered by descending Shallow Size. */
    public List<Entry> entriesWithNewInstances() {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (e.newInstances() > 0) {
                out.add(e);
            }
        }
        return out;
    }

    /**
     * Exact deduplicated Retained Size of all instances of {@code classId} combined.
     *
     * <p>Unlike {@link Entry#retainedSizeSum()}, this walks the Dominator Tree top-down and counts
     * each object's Shallow Size once if either the object itself or any dominator ancestor belongs
     * to {@code classId}. Invoke on demand rather than across every class in the table.
     */
    public long retainedSetSize(int classId) {
        if (dominators == null) {
            throw new IllegalStateException(
                    "DominatorTree is required to compute exact retained set size");
        }
        long total = 0;
        // Top-down Dominator Tree traversal encoding (nodeId, ancestorMatched) in a single int:
        // negative values (-node - 1) indicate an ancestor already matched classId.
        int[] stack = new int[64];
        int sp = 0;
        int superRoot = dominators.superRootIndex();
        for (int i = dominators.childRangeStart(superRoot); i < dominators.childRangeEnd(superRoot); i++) {
            stack = push(stack, sp++, dominators.childAt(i));
        }
        while (sp > 0) {
            int packed = stack[--sp];
            boolean ancestorHit = packed < 0;
            int node = ancestorHit ? -packed - 1 : packed;
            boolean hit = ancestorHit || graph.classIdOf(node) == classId;
            if (hit) {
                total += graph.shallowSizeOf(node);
            }
            for (int i = dominators.childRangeStart(node); i < dominators.childRangeEnd(node); i++) {
                int child = dominators.childAt(i);
                stack = push(stack, sp++, hit ? -child - 1 : child);
            }
        }
        return total;
    }

    private static int[] push(int[] stack, int index, int value) {
        if (index >= stack.length) {
            stack = Arrays.copyOf(stack, stack.length * 2);
        }
        stack[index] = value;
        return stack;
    }
}
