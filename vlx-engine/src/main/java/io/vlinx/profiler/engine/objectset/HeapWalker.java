package io.vlinx.profiler.engine.objectset;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.ReverseRefIndex;
import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.engine.store.WorkArrays;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Heap Walker: iteratively refines and navigates object sets step by step with full backtracking.
 *
 * <h2>Purpose</h2>
 *
 * <p>Investigating a heap dump follows an interactive chain of selections: noticing {@code byte[]}
 * occupies half the heap in the class histogram -> inspecting incoming references -> finding a cache
 * class -> following its holders -> tracing up to a static field. Every step takes the previous
 * step's object set as input, and users must be able to step back and branch in another direction.
 *
 * <p>Object sets are modeled as first-class bitmaps ({@link ObjectSet}), and navigation steps as
 * {@link SelectionStep} specifications serialized into URL-safe pipe-delimited chains such as
 * {@code class:12|in|ofclass:45}. Refreshing, bookmarking, or sharing a URL reproduces the exact
 * chain, and backtracking simply truncates trailing segments.
 *
 * <h2>Caching</h2>
 *
 * <p>Each step's result is cached by its full chain prefix. Stepping back from step 5 to step 3
 * or branching to a different step 4 reuses cached prefixes without recomputation. Least-recently
 * used steps are evicted when full, while steps belonging to the active chain are pinned.
 *
 * <h2>Memory Management</h2>
 *
 * <p>Bitmaps and scratch vectors are allocated through {@link WorkArrays}. On a 100M-object heap
 * each bitmap takes 12 MB; spilling to paged disk storage keeps JVM heap usage bounded alongside
 * the dominator tree and reverse reference index.
 *
 * <h2>Thread Safety</h2>
 *
 * <p>All public methods are synchronized and never expose mutable {@link ObjectSet} instances,
 * returning immutable records instead so underlying paged vectors and page caches are never accessed
 * concurrently.
 */
public final class HeapWalker implements Closeable {

    /** Maximum number of cached selection step prefixes. */
    private static final int STEP_CACHE_CAPACITY = 48;

    /** Maximum number of sample field names collected per class in merged reference views. */
    private static final int FIELD_NAMES_PER_CLASS = 4;

    /**
     * Resolves {@code inspection:<id>/<index>} steps into object IDs.
     *
     * <p>Defined here and implemented by {@code Inspections} to avoid a cyclic dependency while
     * keeping URLs compact instead of inlining tens of thousands of object IDs.
     */
    public interface FindingResolver {
        /**
         * Emits every object ID belonging to the specified finding.
         *
         * @param arg step argument, e.g. {@code large-arrays/0}
         * @throws IllegalArgumentException if {@code arg} cannot be resolved
         */
        void resolve(String arg, java.util.function.IntConsumer out);

        /** Display title for this finding in the step breadcrumb; returns a fallback title instead of throwing. */
        String titleOf(String arg);
    }

    /** Reference aggregation direction for merged reference views. */
    public enum Direction {
        /** Outgoing references from the current object set, grouped by target class. */
        OUT,
        /** Incoming references into the current object set, grouped by referrer class. */
        IN,
        /** Immediate dominators of objects in the current set, grouped by dominator class. */
        DOMINATING
    }

    /** Summary of one step in the selection chain for UI breadcrumb rendering. */
    public record ChainStep(int index, String spec, String kind, String title,
                            long objectCount, long shallowSize, long retainedSize) {
    }

    /** Per-class summary row within the current object set. */
    public record ClassRow(int classId, String className, long objectCount,
                           long shallowSize, long retainedSizeSum) {
    }

    /**
     * Aggregated row in a merged reference view.
     *
     * @param objectCount     number of distinct objects of this class participating
     * @param edgeCount       total reference edges (or dominated objects in {@link Direction#DOMINATING})
     * @param retainedSizeSum simple sum of individual retained sizes (an upper bound when subtrees nest)
     * @param fields          up to {@link #FIELD_NAMES_PER_CLASS} sampled field names for identification
     */
    public record MergedRefRow(int classId, String className, long objectCount, long edgeCount,
                               long shallowSize, long retainedSizeSum, List<String> fields) {
    }

    /** Class loader summary row. */
    public record LoaderRow(String name, int classCount, long instanceCount) {
    }

    /** Single object row in a paginated object list. */
    public record ObjectRow(int objectId, int classId, String className,
                            long shallowSize, long retainedSize) {
    }

    private static final class Step {
        final String spec;
        final SelectionStep step;
        final String title;
        final ObjectSet set;
        final long shallowSize;
        final long retainedSize;

        Step(String spec, SelectionStep step, String title, ObjectSet set,
             long shallowSize, long retainedSize) {
            this.spec = spec;
            this.step = step;
            this.title = title;
            this.set = set;
            this.shallowSize = shallowSize;
            this.retainedSize = retainedSize;
        }
    }

    private final HeapGraph graph;
    private final DominatorTree dominators;
    private final ReverseRefIndex reverse;
    /** Reference edge bit-order and field-name decoder; see {@link RefEdgeCodec}. */
    private final RefEdgeCodec edges;
    /** Reverse lookup for java.lang.Class instances, built lazily on first use. */
    private ClassObjectIndex classObjects;
    /** Optional resolver for {@code inspection:} selection steps. */
    private FindingResolver findings;
    private final WorkArrays arrays;
    private final int objectCount;
    private final int classCount;

    /** Access-ordered LRU cache keyed by chain prefix spec. */
    private final Map<String, Step> stepCache = new LinkedHashMap<>(16, 0.75f, true);

    /** Per-class total instance counts across the entire heap, computed lazily. */
    private long[] instancesPerClass;
    /** Per-class container-internal classification cache: 0 = unknown, 1 = internal, 2 = non-internal. */
    private final byte[] containerInternal;

    private boolean closed;

    public HeapWalker(HeapGraph graph, DominatorTree dominators, ReverseRefIndex reverse) {
        this(graph, dominators, reverse, StorageMode.AUTO);
    }

    public HeapWalker(HeapGraph graph, DominatorTree dominators, ReverseRefIndex reverse,
                      StorageMode mode) {
        this.graph = graph;
        this.dominators = dominators;
        this.reverse = reverse;
        this.edges = RefEdgeCodec.detect(graph);
        this.objectCount = graph.objectCount();
        this.classCount = graph.classes().size();
        this.arrays = WorkArrays.open(objectCount, mode);
        this.containerInternal = new byte[classCount];
    }

    /** Storage backend summary for diagnostics and tests. */
    public synchronized String storageSummary() {
        return arrays.summary();
    }

    /**
     * Installs a resolver for {@code inspection:} steps and clears any cached steps so previously
     * unresolved prefixes are recomputed cleanly.
     */
    public synchronized void findingResolver(FindingResolver resolver) {
        this.findings = resolver;
        for (Step step : stepCache.values()) {
            step.set.close();
        }
        stepCache.clear();
    }

    // ---------------- Public Queries ----------------

    /**
     * Evaluates a selection chain and returns metadata and statistics for each step.
     *
     * <p>An empty or blank {@code spec} returns an empty list ("nothing selected yet").
     */
    public synchronized List<ChainStep> describe(String spec) {
        List<Step> chain = buildChain(spec);
        List<ChainStep> out = new ArrayList<>(chain.size());
        for (int i = 0; i < chain.size(); i++) {
            Step s = chain.get(i);
            out.add(new ChainStep(i, s.spec, s.step.kind().tag(), s.title,
                    s.set.cardinality(), s.shallowSize, s.retainedSize));
        }
        return out;
    }

    /** Groups the current object set by class, sorted by retained size sum descending. */
    public synchronized List<ClassRow> classBreakdown(String spec, int limit) {
        ObjectSet set = currentOf(spec);
        if (set == null) {
            return List.of();
        }
        long[] count = new long[classCount];
        long[] shallow = new long[classCount];
        long[] retained = new long[classCount];
        set.forEach(oid -> {
            int cid = graph.classIdOf(oid);
            if (cid < 0 || cid >= classCount) {
                return;
            }
            count[cid]++;
            shallow[cid] += graph.shallowSizeOf(oid);
            retained[cid] += dominators.retainedSize(oid);
        });
        List<ClassRow> rows = new ArrayList<>();
        ClassTable classes = graph.classes();
        for (int cid = 0; cid < classCount; cid++) {
            if (count[cid] == 0) {
                continue;
            }
            rows.add(new ClassRow(cid, ClassNames.pretty(classes.name(cid)), count[cid],
                    shallow[cid], retained[cid]));
        }
        rows.sort(Comparator.comparingLong(ClassRow::retainedSizeSum).reversed());
        return limit > 0 && rows.size() > limit ? List.copyOf(rows.subList(0, limit)) : List.copyOf(rows);
    }

    /**
     * Returns a paginated page of objects from the current object set.
     *
     * @param sort {@code retained}, {@code shallow}, or {@code id}
     */
    public synchronized List<ObjectRow> objects(String spec, int offset, int limit, String sort) {
        ObjectSet set = currentOf(spec);
        if (set == null || set.isEmpty()) {
            return List.of();
        }
        int from = Math.max(0, offset);
        int want = limit > 0 ? limit : 200;
        int[] ids;
        if ("id".equals(sort)) {
            ids = new int[want];
            int n = 0;
            int cursor = set.nextSetBit(0);
            int skipped = 0;
            while (cursor >= 0 && n < want) {
                if (skipped++ >= from) {
                    ids[n++] = cursor;
                }
                cursor = set.nextSetBit(cursor + 1);
            }
            ids = Arrays.copyOf(ids, n);
        } else {
            boolean byRetained = !"shallow".equals(sort);
            // Bound top-k selection to 20,000 items so deep pagination requests cannot force a
            // full sort across tens of millions of objects.
            int take = Math.min(from + want, 20_000);
            int[] top = topOf(set, take, byRetained);
            if (from >= top.length) {
                return List.of();
            }
            ids = Arrays.copyOfRange(top, from, Math.min(top.length, from + want));
        }
        List<ObjectRow> rows = new ArrayList<>(ids.length);
        for (int oid : ids) {
            rows.add(new ObjectRow(oid, graph.classIdOf(oid), classNameOf(oid),
                    graph.shallowSizeOf(oid), dominators.retainedSize(oid)));
        }
        return rows;
    }

    /** Returns the top {@code n} objects by retained size from the current selection (used for GC root path picking). */
    public synchronized int[] topObjects(String spec, int n) {
        ObjectSet set = currentOf(spec);
        if (set == null || set.isEmpty()) {
            return new int[0];
        }
        return topOf(set, n, true);
    }

    /**
     * Merged references view: aggregates references for the entire current object set by class.
     *
     * <p>When 20,000 {@code byte[]} objects are selected, inspecting individual referrers one by one
     * is impractical; aggregating incoming/outgoing/dominating objects by class surfaces which holder
     * classes own the set as a whole.
     */
    public synchronized List<MergedRefRow> mergedRefs(String spec, Direction direction, int limit) {
        ObjectSet set = currentOf(spec);
        if (set == null || set.isEmpty()) {
            return List.of();
        }
        long[] count = new long[classCount];
        long[] edgeCount = new long[classCount];
        long[] shallow = new long[classCount];
        long[] retained = new long[classCount];
        Map<Integer, Set<String>> fields = new LinkedHashMap<>();
        // Top-level dominators have SUPER_ROOT as idom rather than a real object; bucket them explicitly.
        long[] rootBucket = new long[3];

        ObjectSet seen = ObjectSet.allocate(arrays, "walker-merged-seen", objectCount);
        try {
            switch (direction) {
                case OUT -> set.forEach(oid -> {
                    long start = graph.refStartOf(oid);
                    int outCount = graph.refCountOf(oid);
                    for (int i = 0; i < outCount; i++) {
                        long edge = start + i;
                        int to = graph.refTargetAt(edge);
                        if (to < 0 || to >= objectCount) {
                            continue;
                        }
                        int cid = graph.classIdOf(to);
                        if (cid < 0 || cid >= classCount) {
                            continue;
                        }
                        edgeCount[cid]++;
                        if (needsField(fields, cid)) {
                            noteField(fields, cid, edge);
                        }
                        if (seen.add(to)) {
                            count[cid]++;
                            shallow[cid] += graph.shallowSizeOf(to);
                            retained[cid] += dominators.retainedSize(to);
                        }
                    }
                });
                case IN -> set.forEach(oid -> {
                    long start = reverse.predecessorStart(oid);
                    long end = reverse.predecessorEnd(oid);
                    for (long i = start; i < end; i++) {
                        int src = reverse.predecessorAt(i);
                        int cid = graph.classIdOf(src);
                        if (cid < 0 || cid >= classCount) {
                            continue;
                        }
                        edgeCount[cid]++;
                        // Reverse edges do not store field names; scan the source object's outgoing edges
                        // only until FIELD_NAMES_PER_CLASS sample names have been collected for that class.
                        if (needsField(fields, cid)) {
                            long edge = graph.findEdge(src, oid);
                            if (edge >= 0) {
                                noteField(fields, cid, edge);
                            }
                        }
                        if (seen.add(src)) {
                            count[cid]++;
                            shallow[cid] += graph.shallowSizeOf(src);
                            retained[cid] += dominators.retainedSize(src);
                        }
                    }
                });
                case DOMINATING -> set.forEach(oid -> {
                    int idom = dominators.idomOf(oid);
                    if (idom == DominatorTree.UNREACHABLE) {
                        return;
                    }
                    if (idom == DominatorTree.SUPER_ROOT) {
                        rootBucket[0]++;
                        rootBucket[1] += graph.shallowSizeOf(oid);
                        rootBucket[2] += dominators.retainedSize(oid);
                        return;
                    }
                    int cid = graph.classIdOf(idom);
                    if (cid < 0 || cid >= classCount) {
                        return;
                    }
                    edgeCount[cid]++;
                    if (seen.add(idom)) {
                        count[cid]++;
                        shallow[cid] += graph.shallowSizeOf(idom);
                        retained[cid] += dominators.retainedSize(idom);
                    }
                });
            }
        } finally {
            seen.close();
        }

        List<MergedRefRow> rows = new ArrayList<>();
        ClassTable classes = graph.classes();
        for (int cid = 0; cid < classCount; cid++) {
            if (count[cid] == 0) {
                continue;
            }
            Set<String> names = fields.get(cid);
            rows.add(new MergedRefRow(cid, ClassNames.pretty(classes.name(cid)), count[cid], edgeCount[cid],
                    shallow[cid], retained[cid], names == null ? List.of() : List.copyOf(names)));
        }
        if (rootBucket[0] > 0) {
            rows.add(new MergedRefRow(-1, "(Held directly by GC root)", rootBucket[0], rootBucket[0],
                    rootBucket[1], rootBucket[2], List.of()));
        }
        rows.sort(Comparator.comparingLong(MergedRefRow::retainedSizeSum).reversed());
        return limit > 0 && rows.size() > limit ? List.copyOf(rows.subList(0, limit)) : List.copyOf(rows);
    }

    /** Lists all class loaders present in the heap, sorted by total loaded instance count descending. */
    public synchronized List<LoaderRow> loaders() {
        long[] instances = instancesPerClass();
        ClassTable classes = graph.classes();
        Map<String, long[]> byLoader = new LinkedHashMap<>();
        for (int cid = 0; cid < classCount; cid++) {
            String loader = loaderNameOf(classes, cid);
            long[] acc = byLoader.computeIfAbsent(loader, k -> new long[2]);
            acc[0]++;
            acc[1] += instances[cid];
        }
        List<LoaderRow> rows = new ArrayList<>();
        for (Map.Entry<String, long[]> e : byLoader.entrySet()) {
            rows.add(new LoaderRow(e.getKey(), (int) e.getValue()[0], e.getValue()[1]));
        }
        rows.sort(Comparator.comparingLong(LoaderRow::instanceCount).reversed());
        return List.copyOf(rows);
    }

    // ---------------- Chain Evaluation & Caching ----------------

    private ObjectSet currentOf(String spec) {
        List<Step> chain = buildChain(spec);
        return chain.isEmpty() ? null : chain.get(chain.size() - 1).set;
    }

    private List<Step> buildChain(String spec) {
        if (closed) {
            throw new IllegalStateException("HeapWalker is already closed");
        }
        List<SelectionStep> parsed = SelectionStep.parse(spec);
        List<Step> chain = new ArrayList<>(parsed.size());
        StringBuilder prefix = new StringBuilder();
        ObjectSet previous = null;
        for (SelectionStep selection : parsed) {
            if (prefix.length() > 0) {
                prefix.append('|');
            }
            prefix.append(selection.toSpec());
            String key = prefix.toString();
            Step step = stepCache.get(key);
            if (step == null) {
                ObjectSet set = apply(previous, selection);
                step = new Step(key, selection, titleOf(selection), set,
                        shallowSizeOf(set), retainedSizeOf(set));
                stepCache.put(key, step);
            }
            chain.add(step);
            previous = step.set;
        }
        evictExcept(chain);
        return chain;
    }

    /**
     * Evicts least-recently used cached steps while keeping every step in the active chain pinned.
     */
    private void evictExcept(List<Step> keep) {
        if (stepCache.size() <= STEP_CACHE_CAPACITY) {
            return;
        }
        Set<String> protectedKeys = new LinkedHashSet<>();
        for (Step s : keep) {
            protectedKeys.add(s.spec);
        }
        List<String> order = new ArrayList<>(stepCache.keySet());
        for (String key : order) {
            if (stepCache.size() <= STEP_CACHE_CAPACITY) {
                break;
            }
            if (protectedKeys.contains(key)) {
                continue;
            }
            Step removed = stepCache.remove(key);
            if (removed != null) {
                removed.set.close();
            }
        }
    }

    // ---------------- Selection Step Execution ----------------

    private ObjectSet apply(ObjectSet previous, SelectionStep selection) {
        ObjectSet result = ObjectSet.allocate(arrays, "walker-" + selection.kind().tag(), objectCount);
        try {
            switch (selection.kind()) {
                case CLASS -> selectInstances(result, classFilterById(selection.classId()));
                case CLASS_NAME -> selectInstances(result, classFilterByName(selection.arg()));
                case OBJECTS -> {
                    for (int oid : selection.objectIds()) {
                        result.add(oid);
                    }
                }
                case LOADER -> selectInstances(result, classFilterByLoader(selection.arg()));
                case NEW -> selectNewSinceMark(result);
                case INSPECTION -> {
                    if (findings == null) {
                        throw new IllegalArgumentException(
                                "Inspections resolver is not configured on this session; cannot resolve inspection:"
                                        + selection.arg());
                    }
                    findings.resolve(selection.arg(), result::add);
                }
                case IN -> selectIncoming(result, previous, selection.classId());
                case OUT -> selectOutgoing(result, previous, selection.classId());
                case DOM -> selectDominators(result, previous, selection.classId());
                case TYPE -> selectClassObjects(result, previous);
                case RETAINED -> selectRetained(result, previous);
                case ELEMENTS -> selectElements(result, previous);
                case OF_CLASS -> {
                    int cid = selection.classId();
                    previous.forEach(oid -> {
                        if (graph.classIdOf(oid) == cid) {
                            result.add(oid);
                        }
                    });
                }
            }
        } catch (RuntimeException e) {
            result.close();
            throw e;
        }
        return result;
    }

    /**
     * Selects objects allocated since the heap mark.
     *
     * <p>Throws immediately when the snapshot was not marked rather than silently returning the
     * entire heap as "new".
     */
    private void selectNewSinceMark(ObjectSet result) {
        if (!graph.markPresent()) {
            throw new IllegalArgumentException(
                    "This snapshot has no heap mark, so newly allocated objects cannot be identified. "
                    + "Configure a trigger with the markHeap action before capturing a heap snapshot.");
        }
        for (int oid = 0; oid < objectCount; oid++) {
            if (graph.isNewSinceMark(oid)) {
                result.add(oid);
            }
        }
    }

    private void selectInstances(ObjectSet result, boolean[] wanted) {
        for (int oid = 0; oid < objectCount; oid++) {
            int cid = graph.classIdOf(oid);
            if (cid >= 0 && cid < classCount && wanted[cid]) {
                result.add(oid);
            }
        }
    }

    private void selectIncoming(ObjectSet result, ObjectSet previous, int classFilter) {
        previous.forEach(oid -> {
            long start = reverse.predecessorStart(oid);
            long end = reverse.predecessorEnd(oid);
            for (long i = start; i < end; i++) {
                int src = reverse.predecessorAt(i);
                if (classFilter < 0 || graph.classIdOf(src) == classFilter) {
                    result.add(src);
                }
            }
        });
    }

    private void selectOutgoing(ObjectSet result, ObjectSet previous, int classFilter) {
        previous.forEach(oid -> graph.forEachOutRef(oid, (from, to, kind, nameIdx) -> {
            if (to < 0 || to >= objectCount) {
                return;
            }
            if (classFilter < 0 || graph.classIdOf(to) == classFilter) {
                result.add(to);
            }
        }));
    }

    private void selectDominators(ObjectSet result, ObjectSet previous, int classFilter) {
        previous.forEach(oid -> {
            int idom = dominators.idomOf(oid);
            if (idom < 0) {
                return;   // Top-level dominators (SUPER_ROOT) and unreachable objects have no dominator object
            }
            if (classFilter < 0 || graph.classIdOf(idom) == classFilter) {
                result.add(idom);
            }
        });
    }

    private void selectClassObjects(ObjectSet result, ObjectSet previous) {
        previous.forEach(oid -> {
            long start = graph.refStartOf(oid);
            int outCount = graph.refCountOf(oid);
            for (int i = 0; i < outCount; i++) {
                long edge = start + i;
                int to = graph.refTargetAt(edge);
                if (edges.kindAt(edge) == VlxFormat.REF_CLASS && to >= 0 && to < objectCount) {
                    result.add(to);
                }
            }
        });
    }

    /**
     * Selects the full retained set (union of dominator subtrees, inclusive) of {@code previous}.
     *
     * <p>Walks the dominator tree top-down, encoding the "ancestor is in set" flag in the sign bit
     * of stack entries to avoid allocating a full-heap boolean array.
     */
    private void selectRetained(ObjectSet result, ObjectSet previous) {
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
            boolean hit = ancestorHit || previous.contains(node);
            if (hit) {
                result.add(node);
            }
            for (int i = dominators.childRangeStart(node); i < dominators.childRangeEnd(node); i++) {
                int child = dominators.childAt(i);
                stack = push(stack, sp++, hit ? -child - 1 : child);
            }
        }
    }

    /**
     * Extracts elements stored inside collection/container objects.
     *
     * <p>Traverses outgoing data references from {@code previous}, stepping through container
     * internal backing structures (reference arrays, {@code HashMap$Node}, etc.) and collecting
     * the first non-internal payload objects reached.
     */
    private void selectElements(ObjectSet result, ObjectSet previous) {
        ObjectSet visited = ObjectSet.allocate(arrays, "walker-elements-visited", objectCount);
        try {
            IntStack stack = new IntStack();
            previous.forEach(oid -> {
                if (visited.add(oid)) {
                    stack.push(oid);
                }
            });
            while (!stack.isEmpty()) {
                int container = stack.pop();
                long start = graph.refStartOf(container);
                int outCount = graph.refCountOf(container);
                for (int i = 0; i < outCount; i++) {
                    long edge = start + i;
                    int to = graph.refTargetAt(edge);
                    if (to < 0 || to >= objectCount || !isDataRef(edges.kindAt(edge))) {
                        continue;
                    }
                    if (isContainerInternal(to)) {
                        if (visited.add(to)) {
                            stack.push(to);
                        }
                    } else {
                        result.add(to);
                    }
                }
            }
        } finally {
            visited.close();
        }
    }

    // ---------------- Statistics ----------------

    private long shallowSizeOf(ObjectSet set) {
        long[] total = {0};
        set.forEach(oid -> total[0] += graph.shallowSizeOf(oid));
        return total[0];
    }

    /** Combined retained size of {@code set}; see {@link RetainedSize}. */
    private long retainedSizeOf(ObjectSet set) {
        return RetainedSize.of(graph, dominators, set);
    }

    /** Selects top {@code n} objects in descending order using a min-heap without sorting the full set. */
    private int[] topOf(ObjectSet set, int n, boolean byRetained) {
        int capacity = (int) Math.min(n, set.cardinality());
        if (capacity <= 0) {
            return new int[0];
        }
        int[] heapObj = new int[capacity];
        long[] heapVal = new long[capacity];
        int[] size = {0};
        set.forEach(oid -> {
            long value = byRetained ? dominators.retainedSize(oid) : graph.shallowSizeOf(oid);
            if (size[0] < capacity) {
                heapObj[size[0]] = oid;
                heapVal[size[0]] = value;
                siftUp(heapObj, heapVal, size[0]);
                size[0]++;
            } else if (value > heapVal[0]) {
                heapObj[0] = oid;
                heapVal[0] = value;
                siftDown(heapObj, heapVal, 0, capacity);
            }
        });
        int count = size[0];
        Integer[] boxed = new Integer[count];
        for (int i = 0; i < count; i++) {
            boxed[i] = heapObj[i];
        }
        // Only the top-n page candidates are boxed and sorted, so boxing overhead is negligible.
        Arrays.sort(boxed, Comparator.comparingLong(
                (Integer oid) -> byRetained ? dominators.retainedSize(oid) : graph.shallowSizeOf(oid)).reversed());
        int[] result = new int[count];
        for (int i = 0; i < count; i++) {
            result[i] = boxed[i];
        }
        return result;
    }

    // ---------------- Helpers ----------------

    private String titleOf(SelectionStep selection) {
        return switch (selection.kind()) {
            case CLASS -> "All instances of " + classDisplayName(selection.classId());
            case CLASS_NAME -> "All instances of " + selection.arg();
            case OBJECTS -> {
                int[] ids = selection.objectIds();
                yield ids.length == 1 ? "Object #" + ids[0] : ids.length + " selected objects";
            }
            case LOADER -> "All instances loaded by "
                    + (selection.arg().isEmpty() ? "bootstrap class loader" : selection.arg());
            case NEW -> "Objects allocated since mark";
            case INSPECTION -> findings == null
                    ? "Inspection " + selection.arg() : findings.titleOf(selection.arg());
            case IN -> selection.arg().isEmpty()
                    ? "Incoming references" : "Incoming references from " + classDisplayName(selection.classId());
            case OUT -> selection.arg().isEmpty()
                    ? "Outgoing references" : "Outgoing references to " + classDisplayName(selection.classId());
            case DOM -> selection.arg().isEmpty()
                    ? "Immediate dominators"
                    : "Immediate dominators of class " + classDisplayName(selection.classId());
            case TYPE -> "Class objects";
            case RETAINED -> "Retained objects";
            case ELEMENTS -> "Collection elements";
            case OF_CLASS -> "Instances of " + classDisplayName(selection.classId());
        };
    }

    private String classDisplayName(int classId) {
        return classId >= 0 && classId < classCount
                ? ClassNames.pretty(graph.classes().name(classId)) : "UnknownClass#" + classId;
    }

    /** Display name for an object row, resolving java.lang.Class instances to the class they represent. */
    private String classNameOf(int oid) {
        String plain = classDisplayName(graph.classIdOf(oid));
        if ((graph.flagsOf(oid) & HeapGraph.FLAG_CLASS) == 0) {
            return plain;
        }
        if (classObjects == null) {
            classObjects = ClassObjectIndex.build(graph, edges);
        }
        return classObjects.describe(graph, oid, plain);
    }

    private boolean[] classFilterById(int classId) {
        boolean[] wanted = new boolean[classCount];
        if (classId < 0 || classId >= classCount) {
            throw new IllegalArgumentException(
                    "Unknown class ID: " + classId + " (heap has " + classCount + " classes)");
        }
        wanted[classId] = true;
        return wanted;
    }

    /**
     * Builds a class filter by display or internal JVM name, matching all class IDs with that name
     * across distinct class loaders.
     */
    private boolean[] classFilterByName(String displayName) {
        boolean[] wanted = new boolean[classCount];
        ClassTable classes = graph.classes();
        boolean any = false;
        for (int cid = 0; cid < classCount; cid++) {
            String raw = classes.name(cid);
            // Accept both source notation (byte[]) and internal JVM descriptor ([B).
            if (raw.equals(displayName) || classes.displayName(cid).equals(displayName)
                    || ClassNames.pretty(raw).equals(displayName)) {
                wanted[cid] = true;
                any = true;
            }
        }
        if (!any) {
            throw new IllegalArgumentException("Class not found in heap: " + displayName);
        }
        return wanted;
    }

    private boolean[] classFilterByLoader(String loaderName) {
        boolean[] wanted = new boolean[classCount];
        ClassTable classes = graph.classes();
        boolean any = false;
        for (int cid = 0; cid < classCount; cid++) {
            if (loaderNameOf(classes, cid).equals(loaderName)) {
                wanted[cid] = true;
                any = true;
            }
        }
        if (!any) {
            throw new IllegalArgumentException("Class loader not found in heap: " + loaderName);
        }
        return wanted;
    }

    /**
     * Normalizes internal JVM class loader names (slashes to dots), using {@code "bootstrap"} for
     * the bootstrap loader so display and {@code loader:} selection step matching use one format.
     */
    private static String loaderNameOf(ClassTable classes, int classId) {
        String loader = classes.classLoader(classId);
        return loader == null || loader.isEmpty() ? "bootstrap" : ClassNames.pretty(loader);
    }

    private long[] instancesPerClass() {
        if (instancesPerClass == null) {
            long[] counts = new long[classCount];
            for (int oid = 0; oid < objectCount; oid++) {
                int cid = graph.classIdOf(oid);
                if (cid >= 0 && cid < classCount) {
                    counts[cid]++;
                }
            }
            instancesPerClass = counts;
        }
        return instancesPerClass;
    }

    /** Only instance fields, array elements, and static fields count as data references. */
    private static boolean isDataRef(int kind) {
        return kind == VlxFormat.REF_FIELD
                || kind == VlxFormat.REF_ARRAY_ELEMENT
                || kind == VlxFormat.REF_STATIC_FIELD;
    }

    /**
     * Returns whether an object is an internal collection backing structure (reference arrays or
     * map/list node types such as {@code $Node}, {@code $Entry}, {@code $Segment}). Primitive
     * arrays such as {@code byte[]} are payload values, not container internals.
     */
    private boolean isContainerInternal(int objectId) {
        int cid = graph.classIdOf(objectId);
        if (cid < 0 || cid >= classCount) {
            return false;
        }
        byte cached = containerInternal[cid];
        if (cached != 0) {
            return cached == 1;
        }
        ClassTable classes = graph.classes();
        String name = classes.name(cid);
        // Fall back to JVM array descriptor prefix check if older snapshots omitted array class flags.
        boolean array = classes.isArray(cid) || name.startsWith("[");
        boolean internal;
        if (array) {
            boolean primitive = (classes.flags(cid) & ClassTable.FLAG_PRIMITIVE_ARRAY) != 0
                    || (name.length() >= 2 && name.charAt(0) == '[' && name.charAt(1) != 'L'
                        && name.charAt(1) != '[');
            internal = !primitive;
        } else {
            internal = name.contains("$Node") || name.contains("$Entry") || name.contains("$TreeNode")
                    || name.contains("$Segment") || name.contains("$HashEntry") || name.contains("$Link");
        }
        containerInternal[cid] = (byte) (internal ? 1 : 2);
        return internal;
    }

    private boolean needsField(Map<Integer, Set<String>> fields, int classId) {
        Set<String> names = fields.get(classId);
        return names == null || names.size() < FIELD_NAMES_PER_CLASS;
    }

    private void noteField(Map<Integer, Set<String>> fields, int classId, long edge) {
        Set<String> names = fields.computeIfAbsent(classId, k -> new LinkedHashSet<>());
        if (names.size() >= FIELD_NAMES_PER_CLASS) {
            return;
        }
        String name = edges.nameAt(edge);
        if (name.isEmpty()) {
            // Fall back to bracketed reference kind label when no field name is present.
            name = kindLabel(edges.kindAt(edge));
        }
        if (!name.isEmpty()) {
            names.add(name);
        }
    }

    /** Fallback reference kind label when an edge carries no field name. */
    private static String kindLabel(int kind) {
        return switch (kind) {
            case VlxFormat.REF_FIELD -> "[field]";
            case VlxFormat.REF_ARRAY_ELEMENT -> "[array element]";
            case VlxFormat.REF_STATIC_FIELD -> "[static field]";
            case VlxFormat.REF_CLASS -> "[class]";
            case VlxFormat.REF_CLASS_LOADER -> "[class loader]";
            case VlxFormat.REF_INTERFACE -> "[interface]";
            case VlxFormat.REF_SUPERCLASS -> "[superclass]";
            case VlxFormat.REF_CONSTANT_POOL -> "[constant pool]";
            default -> "";
        };
    }

    /** Returns whether reference edge bit-order was swapped in this snapshot; see {@link RefEdgeCodec}. */
    public synchronized boolean refEdgesSwapped() {
        return edges.swapped();
    }

    private static int[] push(int[] stack, int index, int value) {
        if (index >= stack.length) {
            stack = Arrays.copyOf(stack, stack.length * 2);
        }
        stack[index] = value;
        return stack;
    }

    private static void siftUp(int[] objects, long[] values, int index) {
        while (index > 0) {
            int parent = (index - 1) >>> 1;
            if (values[parent] <= values[index]) {
                break;
            }
            swap(objects, values, parent, index);
            index = parent;
        }
    }

    private static void siftDown(int[] objects, long[] values, int index, int size) {
        while (true) {
            int left = index * 2 + 1;
            if (left >= size) {
                return;
            }
            int smallest = left;
            int right = left + 1;
            if (right < size && values[right] < values[left]) {
                smallest = right;
            }
            if (values[index] <= values[smallest]) {
                return;
            }
            swap(objects, values, index, smallest);
            index = smallest;
        }
    }

    private static void swap(int[] objects, long[] values, int a, int b) {
        int o = objects[a];
        objects[a] = objects[b];
        objects[b] = o;
        long v = values[a];
        values[a] = values[b];
        values[b] = v;
    }

    /** Growable int stack used inside lambdas during container element traversal. */
    private static final class IntStack {
        private int[] data = new int[64];
        private int size;

        void push(int value) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length * 2);
            }
            data[size++] = value;
        }

        int pop() {
            return data[--size];
        }

        boolean isEmpty() {
            return size == 0;
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        stepCache.clear();
        // Closing WorkArrays releases all bitmaps allocated from it in one step.
        arrays.close();
    }
}
