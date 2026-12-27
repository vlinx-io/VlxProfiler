package io.vlinx.profiler.engine.objectset;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.HeapGraph;

import java.util.HashMap;
import java.util.Map;

/**
 * Resolves which class a {@code java.lang.Class} heap object represents.
 *
 * <h2>Problem</h2>
 *
 * <p>Objects retained by static fields are referenced in the heap graph from a
 * {@code java.lang.Class} object. Rendering that holder merely as {@code java.lang.Class #11} hides
 * which class owns the static field, because the object record only records its own runtime type
 * ({@code java.lang.Class}), not the class it represents.
 *
 * <h2>Resolution Strategy</h2>
 *
 * <p>Every instance object emits a {@code REF_CLASS} edge pointing to its own {@code Class} object.
 * If an object {@code O} of class {@code C} has a {@code REF_CLASS} edge to {@code K}, then {@code K}
 * is the {@code Class} object representing {@code C}. A single pass over all reference edges builds
 * this mapping.
 *
 * <p>Classes with zero live instances (such as static-only utility classes) have no incoming
 * {@code REF_CLASS} edges and therefore cannot be inferred from edges alone; those are labeled
 * generically as an unknown {@code Class} object rather than guessing.
 */
public final class ClassObjectIndex {

    /** Object ID of a java.lang.Class instance -> class table ID of the class it represents. */
    private final Map<Integer, Integer> represents;

    private ClassObjectIndex(Map<Integer, Integer> represents) {
        this.represents = represents;
    }

    /**
     * Builds the index by scanning all reference edges once.
     *
     * <p>Sequential edge scanning completes in a few seconds even on multi-hundred-million-edge
     * heaps and is cached per snapshot.
     */
    public static ClassObjectIndex build(HeapGraph graph, RefEdgeCodec codec) {
        Map<Integer, Integer> represents = new HashMap<>();
        int objectCount = graph.objectCount();
        for (int oid = 0; oid < objectCount; oid++) {
            long start = graph.refStartOf(oid);
            int count = graph.refCountOf(oid);
            for (int i = 0; i < count; i++) {
                long edge = start + i;
                if (codec.kindAt(edge) != VlxFormat.REF_CLASS) {
                    continue;
                }
                int target = graph.refTargetAt(edge);
                if (target < 0 || target >= objectCount) {
                    continue;
                }
                int classId = graph.classIdOf(oid);
                if (classId >= 0) {
                    represents.putIfAbsent(target, classId);
                }
            }
        }
        return new ClassObjectIndex(represents);
    }

    /** Returns an empty index when no heap graph is present or edge scanning is skipped. */
    public static ClassObjectIndex empty() {
        return new ClassObjectIndex(Map.of());
    }

    /** Returns the represented class ID for {@code objectId}, or {@code -1} if unknown or not a Class object. */
    public int classOf(int objectId) {
        Integer classId = represents.get(objectId);
        return classId == null ? -1 : classId;
    }

    /** Number of resolved {@code Class} objects (for diagnostics and testing). */
    public int size() {
        return represents.size();
    }

    /**
     * Formats the display label for an object.
     *
     * <p>Resolved {@code Class} objects render as {@code java.util.ArrayList (Class object)} so
     * static-field reference chains immediately identify the owning class.
     */
    public String describe(HeapGraph graph, int objectId, String fallbackClassName) {
        boolean isClassObject = (graph.flagsOf(objectId) & HeapGraph.FLAG_CLASS) != 0;
        int represented = classOf(objectId);
        if (represented >= 0 && represented < graph.classes().size()) {
            return ClassNames.pretty(graph.classes().name(represented)) + " (Class object)";
        }
        return isClassObject ? fallbackClassName + " (unknown Class object)" : fallbackClassName;
    }
}
