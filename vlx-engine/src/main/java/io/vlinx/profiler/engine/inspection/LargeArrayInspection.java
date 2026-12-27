package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;

import java.util.ArrayList;
import java.util.List;

/**
 * Large arrays: array instances whose shallow size meets or exceeds the configured threshold.
 *
 * <h2>Why Report Large Arrays Separately</h2>
 *
 * <p>A class histogram showing 800 MB of {@code byte[]} cannot distinguish 80 million 10-byte
 * arrays from eight 100 MB buffers, yet the fixes are completely different: the former calls for
 * data-structure redesign, whereas the latter usually comes down to tuning a buffer or cache size.
 *
 * <p>Large arrays also require contiguous heap regions, making them a common cause of
 * fragmentation-induced {@code OutOfMemoryError} even when aggregate free heap appears sufficient.
 *
 * <h2>Grouping</h2>
 *
 * <p>Findings are grouped by array class (one finding per array type), since large arrays of the
 * same type typically originate from the same allocation site.
 */
public final class LargeArrayInspection implements Inspection {

    @Override
    public String id() {
        return "large-arrays";
    }

    @Override
    public String title() {
        return "Large Arrays";
    }

    @Override
    public String summary() {
        return "Arrays whose shallow size exceeds the threshold. "
                + "A few multi-megabyte buffers require a very different fix from millions of tiny arrays.";
    }

    @Override
    public List<Finding> run(InspectionContext context) {
        HeapGraph graph = context.graph();
        ClassTable classes = context.classes();
        long threshold = context.options().largeArrayBytes();
        int classCount = context.classCount();

        // Accumulate object count, shallow bytes, and object IDs per array class.
        List<int[]> idsPerClass = new ArrayList<>(classCount);
        long[] shallowPerClass = new long[classCount];
        long[] countPerClass = new long[classCount];
        int[] sizePerClass = new int[classCount];
        for (int i = 0; i < classCount; i++) {
            idsPerClass.add(null);
        }

        int objectCount = context.objectCount();
        for (int oid = 0; oid < objectCount; oid++) {
            int cid = graph.classIdOf(oid);
            if (cid < 0 || cid >= classCount || !classes.isArray(cid)) {
                continue;
            }
            long shallow = graph.shallowSizeOf(oid);
            if (shallow < threshold) {
                continue;
            }
            countPerClass[cid]++;
            shallowPerClass[cid] += shallow;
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
            long retained = context.retainedOf(ids);
            String name = context.className(cid);
            long count = countPerClass[cid];
            long shallow = shallowPerClass[cid];
            String title = name + ": " + count + " array(s) exceeding " + human(threshold)
                    + ", totaling " + human(shallow);
            String detail = "Largest array is " + human(maxShallow(graph, ids))
                    + ". Large arrays require contiguous heap memory and can trigger fragmentation OOMs "
                    + "even when free heap remains. Inspect incoming references to check for oversized buffers or caches.";
            findings.add(new Finding(id(), 0, title, detail, count, shallow, retained,
                    retained, "Retained size: bytes freed by removing these arrays together with objects they exclusively retain",
                    ids, count > ids.length));
        }
        return findings;
    }

    private static long maxShallow(HeapGraph graph, int[] ids) {
        long max = 0;
        for (int oid : ids) {
            max = Math.max(max, graph.shallowSizeOf(oid));
        }
        return max;
    }

    private static int[] trim(int[] ids, int size) {
        if (ids == null) {
            return new int[0];
        }
        int[] out = new int[size];
        System.arraycopy(ids, 0, out, 0, size);
        return out;
    }

    static String human(long bytes) {
        if (bytes < 1024) {
            return bytes + " bytes";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format("%.1f MB", bytes / (1024.0 * 1024));
        }
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
