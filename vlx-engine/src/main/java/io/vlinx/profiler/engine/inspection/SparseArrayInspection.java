package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;

import java.util.ArrayList;
import java.util.List;

/**
 * Sparse arrays: reference arrays in which the vast majority of slots are {@code null}.
 *
 * <h2>Problem</h2>
 *
 * <p>Allocating {@code new ArrayList<>(10000)} and inserting only three elements leaves a
 * 10,000-slot backing array occupying ~40 KB. Hardcoded initial capacity constants that far exceed
 * typical occupancy can silently waste hundreds of megabytes across thousands of instances.
 *
 * <h2>Detection</h2>
 *
 * <p>Array capacity uses the exact length recorded at capture time when {@code heap.primitives}
 * is enabled, falling back to shallow-size estimation via {@link ArrayShape}. Populated element
 * count equals the number of outgoing {@code REF_ARRAY_ELEMENT} edges because {@code null} slots
 * emit no reference edges.
 *
 * <p>Arrays smaller than {@link InspectionOptions#sparseMinCapacity()} are ignored so tiny default
 * buffers (e.g. a 4-slot array holding 1 element, wasting 12 bytes) do not create noise.
 *
 * <h2>Estimated Savings</h2>
 *
 * <p>Unlike {@link LargeArrayInspection}, the array itself is still needed; only the unused slots
 * are wasted: {@code (capacity - filled) * elementWidth}.
 */
public final class SparseArrayInspection implements Inspection {

    @Override
    public String id() {
        return "sparse-arrays";
    }

    @Override
    public String title() {
        return "Sparse Arrays";
    }

    @Override
    public String summary() {
        return "Reference arrays where most slots are null, typically caused by oversized initial capacity constants.";
    }

    @Override
    public List<Finding> run(InspectionContext context) {
        HeapGraph graph = context.graph();
        ClassTable classes = context.classes();
        ArrayShape shape = context.arrayShape();
        InspectionOptions options = context.options();
        int classCount = context.classCount();
        int width = shape.elementWidth();

        List<int[]> idsPerClass = new ArrayList<>(classCount);
        int[] sizePerClass = new int[classCount];
        long[] countPerClass = new long[classCount];
        long[] shallowPerClass = new long[classCount];
        long[] capacityPerClass = new long[classCount];
        long[] filledPerClass = new long[classCount];
        for (int i = 0; i < classCount; i++) {
            idsPerClass.add(null);
        }

        int objectCount = context.objectCount();
        for (int oid = 0; oid < objectCount; oid++) {
            int cid = graph.classIdOf(oid);
            if (cid < 0 || cid >= classCount || !ArrayShape.isReferenceArray(classes, cid)) {
                continue;
            }
            long shallow = graph.shallowSizeOf(oid);
            long capacity = context.arrayCapacityOf(oid);
            if (capacity < options.sparseMinCapacity()) {
                continue;
            }
            int filled = context.arrayElementCount(oid);
            if (filled > capacity) {
                continue;   // Estimated capacity undercounted actual elements; skip rather than misreport
            }
            if ((double) filled / capacity >= options.sparseFillRatio()) {
                continue;
            }
            countPerClass[cid]++;
            shallowPerClass[cid] += shallow;
            capacityPerClass[cid] += capacity;
            filledPerClass[cid] += filled;
            if (sizePerClass[cid] >= Finding.MAX_OBJECTS) {
                continue;
            }
            int[] ids = idsPerClass.get(cid);
            if (ids == null) {
                ids = new int[16];
                idsPerClass.set(cid, ids);
            } else if (sizePerClass[cid] == ids.length) {
                int[] bigger = new int[ids.length * 2];
                System.arraycopy(ids, 0, bigger, 0, ids.length);
                ids = bigger;
                idsPerClass.set(cid, ids);
            }
            ids[sizePerClass[cid]++] = oid;
        }

        List<Finding> findings = new ArrayList<>();
        for (int cid = 0; cid < classCount; cid++) {
            if (countPerClass[cid] == 0) {
                continue;
            }
            int[] ids = trim(idsPerClass.get(cid), sizePerClass[cid]);
            long wasted = (capacityPerClass[cid] - filledPerClass[cid]) * width;
            long retained = context.retainedOf(ids);
            double ratio = capacityPerClass[cid] == 0
                    ? 0 : (double) filledPerClass[cid] / capacityPerClass[cid];
            String title = context.className(cid) + ": " + countPerClass[cid]
                    + " array(s) only " + String.format("%.1f%%", ratio * 100)
                    + " full, wasting " + LargeArrayInspection.human(wasted) + " in empty slots";
            String detail = "Filled " + filledPerClass[cid] + " of "
                    + capacityPerClass[cid] + " total slots. "
                    + (context.arrayLengthIsExact()
                            ? "Array lengths were recorded at capture time. "
                            : "Array lengths were estimated from shallow size (" + shape + "). ")
                    + "The arrays themselves remain needed; lower initial capacities or use grow-on-demand structures to reclaim empty slots.";
            findings.add(new Finding(id(), 0, title, detail, countPerClass[cid],
                    shallowPerClass[cid], retained, wasted,
                    "Empty slots: (capacity - filled) * element width. The arrays remain needed, so this is not full retained size",
                    ids, countPerClass[cid] > ids.length));
        }
        return findings;
    }

    private static int[] trim(int[] ids, int size) {
        if (ids == null) {
            return new int[0];
        }
        int[] out = new int[size];
        System.arraycopy(ids, 0, out, 0, size);
        return out;
    }
}
