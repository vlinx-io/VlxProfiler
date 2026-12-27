package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.HeapPrimitives;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Empty collections: collection instances holding zero elements while consuming heap memory.
 *
 * <h2>Problem</h2>
 *
 * <p>Eagerly initializing a {@code List} or {@code Map} field on every domain object "just in case"
 * often leaves the vast majority of instances unused. A single empty {@code ArrayList} takes
 * 24 bytes and an empty {@code HashMap} takes 48 bytes; across millions of domain objects, empty
 * collections can easily waste hundreds of megabytes.
 *
 * <p>Common fixes include lazy initialization (leaving the field {@code null} until first write),
 * sharing immutable empty instances such as {@code Collections.emptyList()}, or removing rarely
 * populated collection fields from per-instance state.
 *
 * <h2>Why Collection Sizes Must Be Recorded at Capture Time</h2>
 *
 * <p>The reference graph alone cannot distinguish empty collections from populated ones. An empty
 * {@code ArrayList} still has an outgoing {@code elementData} reference pointing to the shared
 * empty backing array, looking structurally identical to a non-empty list. Distinguishing them
 * requires inspecting the {@code size} field captured with {@code heap.primitives=true}.
 *
 * <p>Even for {@code HashMap}, where a freshly constructed instance has a {@code null} backing
 * {@code table}, calling {@code clear()} leaves the backing array allocated while {@code size}
 * drops to zero. Using the recorded {@code size} field handles all cases uniformly.
 *
 * <h2>Supported Classes</h2>
 *
 * <p>{@link #KNOWN} must stay strictly aligned with {@code kSizeFields} in {@code heap_dumper.cpp}
 * (snapshot format specification section 3.21). Classes omitted here are excluded intentionally:
 * {@code ArrayDeque} computes its size from {@code head} and {@code tail}, and {@code HashSet}
 * delegates storage to an internal {@code HashMap} (which is already covered directly).
 */
public final class EmptyCollectionInspection implements Inspection {

    /**
     * Collection classes whose element count is recorded during heap capture.
     *
     * <p>Order does not matter, but the set of names must match {@code kSizeFields} in
     * {@code heap_dumper.cpp}: classes recorded there but omitted here would be ignored, while
     * classes listed here without native support would always return {@code NOT_RECORDED} and
     * silently produce zero findings.
     */
    static final String[] KNOWN = {
            "java/util/ArrayList",
            "java/util/LinkedList",
            "java/util/HashMap",
            "java/util/LinkedHashMap",
            "java/util/TreeMap",
            "java/util/IdentityHashMap",
            "java/util/WeakHashMap",
            "java/util/PriorityQueue",
            "java/util/Vector",
            "java/util/Hashtable",
    };

    /**
     * Returns whether the heap dumper records the element count for the given class.
     *
     * <p>Used by object detail views to decide whether to label the primitive value as an element
     * count; unrecognized classes do not record size metadata.
     *
     * @param jvmClassName internal JVM class name with slashes, e.g. {@code java/util/ArrayList}
     */
    public static boolean recordsSize(String jvmClassName) {
        for (String name : KNOWN) {
            if (name.equals(jvmClassName)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String id() {
        return "empty-collections";
    }

    @Override
    public String title() {
        return "Empty Collections";
    }

    @Override
    public String summary() {
        return "Collections holding zero elements that still consume heap memory. "
                + "Leave fields null until needed or share immutable empty collections.";
    }

    @Override
    public String unavailableReason(InspectionContext context) {
        if (context.primitives().isEmpty()) {
            return "Collection sizes were not recorded in this snapshot. "
                    + "Re-record with agent option heap.primitives=true.";
        }
        for (String name : KNOWN) {
            if (context.classIdOf(name) >= 0) {
                return "";
            }
        }
        return "No recognized collection classes found in this heap.";
    }

    @Override
    public List<Finding> run(InspectionContext context) {
        HeapPrimitives primitives = context.primitives();
        if (primitives.isEmpty()) {
            return List.of();
        }
        HeapGraph graph = context.graph();
        int classCount = context.classCount();

        // Direct boolean table indexed by class ID for fast per-object lookup in the scan loop.
        boolean[] wanted = new boolean[classCount];
        boolean any = false;
        for (String name : KNOWN) {
            int cid = context.classIdOf(name);
            if (cid >= 0 && cid < classCount) {
                wanted[cid] = true;
                any = true;
            }
        }
        if (!any) {
            return List.of();
        }

        long[] countPerClass = new long[classCount];
        long[] totalPerClass = new long[classCount];
        int[] sizePerClass = new int[classCount];
        List<int[]> idsPerClass = new ArrayList<>(classCount);
        for (int i = 0; i < classCount; i++) {
            idsPerClass.add(null);
        }

        int objectCount = context.objectCount();
        for (int oid = 0; oid < objectCount; oid++) {
            int cid = graph.classIdOf(oid);
            if (cid < 0 || cid >= classCount || !wanted[cid]) {
                continue;
            }
            totalPerClass[cid]++;
            int size = primitives.valueOf(oid);
            // Skip unrecorded entries (NOT_RECORDED is -1, so size != 0 skips both non-empty and unrecorded).
            if (size != 0) {
                continue;
            }
            countPerClass[cid]++;
            if (sizePerClass[cid] >= Finding.MAX_OBJECTS) {
                continue;
            }
            int[] ids = idsPerClass.get(cid);
            if (ids == null) {
                ids = new int[16];
                idsPerClass.set(cid, ids);
            } else if (sizePerClass[cid] == ids.length) {
                ids = Arrays.copyOf(ids, ids.length * 2);
                idsPerClass.set(cid, ids);
            }
            ids[sizePerClass[cid]++] = oid;
        }

        List<Finding> findings = new ArrayList<>();
        for (int cid = 0; cid < classCount; cid++) {
            if (countPerClass[cid] == 0) {
                continue;
            }
            int[] ids = idsPerClass.get(cid) == null
                    ? new int[0] : Arrays.copyOf(idsPerClass.get(cid), sizePerClass[cid]);
            long shallow = context.shallowOf(ids);
            long retained = context.retainedOf(ids);
            // Extrapolate retained bytes proportionally when the object ID list was capped at MAX_OBJECTS.
            double scale = ids.length == 0 ? 0 : (double) countPerClass[cid] / ids.length;
            long savings = Math.round(retained * scale);
            double share = (double) countPerClass[cid] / totalPerClass[cid];

            String title = context.className(cid) + ": " + countPerClass[cid]
                    + " empty instances (" + String.format("%.0f%%", share * 100) + " of class), occupying "
                    + LargeArrayInspection.human(savings);
            String detail = "This class has " + totalPerClass[cid] + " total instances. "
                    + "Leave fields null until needed or share an immutable empty collection to eliminate this overhead.";
            findings.add(new Finding(id(), 0, title, detail, countPerClass[cid], shallow, retained,
                    savings, "Retained size: bytes freed by removing these empty collections together with their exclusively retained internal structures",
                    ids, countPerClass[cid] > ids.length));
        }
        return findings;
    }
}
