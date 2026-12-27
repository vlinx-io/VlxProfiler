package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.engine.objectset.ClassNames;
import io.vlinx.profiler.engine.objectset.RefEdgeCodec;
import io.vlinx.profiler.engine.objectset.RetainedSize;
import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.HeapPrimitives;

import java.util.Arrays;
import java.util.function.IntConsumer;

/**
 * Shared execution context for heap inspections: heap graph, dominator tree, reference edge codec,
 * thresholds, and common helper operations.
 *
 * <p>Passing a shared context avoids repeating expensive one-time setup across inspections on the
 * same snapshot, specifically reference edge layout detection ({@link RefEdgeCodec}) and reference
 * array header/element-width calibration ({@link ArrayShape}).
 */
public final class InspectionContext {

    private final HeapGraph graph;
    private final DominatorTree dominators;
    private final RefEdgeCodec codec;
    private final InspectionOptions options;
    private final HeapPrimitives primitives;
    private final int objectCount;
    private final int classCount;
    private ArrayShape arrayShape;

    /** Creates a context without captured primitive/size metadata; structural inspections still run. */
    public InspectionContext(HeapGraph graph, DominatorTree dominators,
                             RefEdgeCodec codec, InspectionOptions options) {
        this(graph, dominators, codec, options, HeapPrimitives.empty());
    }

    public InspectionContext(HeapGraph graph, DominatorTree dominators, RefEdgeCodec codec,
                             InspectionOptions options, HeapPrimitives primitives) {
        this.graph = graph;
        this.dominators = dominators;
        this.codec = codec;
        this.options = options;
        this.primitives = primitives;
        this.objectCount = graph.objectCount();
        this.classCount = graph.classes().size();
    }

    public HeapGraph graph() {
        return graph;
    }

    public DominatorTree dominators() {
        return dominators;
    }

    public RefEdgeCodec codec() {
        return codec;
    }

    public InspectionOptions options() {
        return options;
    }

    public ClassTable classes() {
        return graph.classes();
    }

    public int objectCount() {
        return objectCount;
    }

    public int classCount() {
        return classCount;
    }

    /** Captured primitive metadata (array lengths, collection sizes, string hashes); empty if unrecorded, never null. */
    public HeapPrimitives primitives() {
        return primitives;
    }

    /**
     * Returns the element capacity of the array object.
     *
     * <p>Uses the exact recorded length when {@code heap.primitives} was captured; otherwise estimates
     * capacity from the shallow size via {@link ArrayShape} (which may overcount odd-length reference
     * arrays by 1 slot due to 8-byte object alignment).
     */
    public long arrayCapacityOf(int objectId) {
        int recorded = primitives.valueOf(objectId);
        if (recorded != HeapPrimitives.NOT_RECORDED) {
            return recorded;
        }
        return arrayShape().capacityOf(graph.shallowSizeOf(objectId));
    }

    /** Returns whether array lengths come from exact capture data rather than shallow-size estimation. */
    public boolean arrayLengthIsExact() {
        return !primitives.isEmpty();
    }

    /** Returns the calibrated reference array header size and element width, computing it lazily. */
    public synchronized ArrayShape arrayShape() {
        if (arrayShape == null) {
            arrayShape = ArrayShape.calibrate(this);
        }
        return arrayShape;
    }

    /** Human-readable class name for UI display (e.g. {@code byte[]} instead of {@code [B}). */
    public String className(int classId) {
        return classId >= 0 && classId < classCount
                ? ClassNames.pretty(classes().name(classId)) : "UnknownClass#" + classId;
    }

    /** Looks up a class ID by internal JVM name, or {@code -1} if absent. */
    public int classIdOf(String jvmName) {
        return classes().findByName(jvmName);
    }

    /** Counts outgoing {@code REF_ARRAY_ELEMENT} edges, which equals the number of non-null array slots. */
    public int arrayElementCount(int objectId) {
        long start = graph.refStartOf(objectId);
        int count = graph.refCountOf(objectId);
        int elements = 0;
        for (int i = 0; i < count; i++) {
            if (codec.kindAt(start + i) == io.vlinx.profiler.protocol.VlxFormat.REF_ARRAY_ELEMENT) {
                elements++;
            }
        }
        return elements;
    }

    /** Returns the sum of shallow sizes across {@code objectIds}. */
    public long shallowOf(int[] objectIds) {
        long total = 0;
        for (int oid : objectIds) {
            total += graph.shallowSizeOf(oid);
        }
        return total;
    }

    /** Returns the combined retained size across {@code objectIds}, counting nested subtrees only once. */
    public long retainedOf(int[] objectIds) {
        return RetainedSize.of(graph, dominators, new IdArraySet(objectIds));
    }

    /**
     * Compact sorted-array {@link RetainedSize.Set} implementation.
     *
     * <p>Uses binary search over a sorted {@code int[]} rather than a full-heap bitmap: on a
     * 100M-object heap a full bitmap costs 12 MB per finding, whereas findings typically contain
     * at most a few thousand object IDs.
     */
    static final class IdArraySet implements RetainedSize.Set {
        private final int[] sorted;

        IdArraySet(int[] ids) {
            this.sorted = ids.clone();
            Arrays.sort(this.sorted);
        }

        @Override
        public long cardinality() {
            return sorted.length;
        }

        @Override
        public boolean contains(int objectId) {
            return Arrays.binarySearch(sorted, objectId) >= 0;
        }

        @Override
        public void forEach(IntConsumer visitor) {
            for (int id : sorted) {
                visitor.accept(id);
            }
        }
    }
}
