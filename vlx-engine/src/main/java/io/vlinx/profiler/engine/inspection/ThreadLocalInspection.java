package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.engine.DominatorTree;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.HeapRoots;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Objects exclusively retained by {@code ThreadLocal} maps.
 *
 * <h2>Why ThreadLocal Retentions Frequently Turn Into Leaks</h2>
 *
 * <p>Values stored in a {@code ThreadLocal} live as long as the carrier thread. On short-lived
 * threads that is harmless, but worker threads in a thread pool survive for the lifetime of the
 * JVM: leaving a 5 MB per-request cache on a 200-thread pool without calling {@code remove()}
 * permanently pins 1 GB of heap.
 *
 * <p>These retentions are also awkward to spot from raw GC root paths because the reference chain
 * ({@code Thread -> ThreadLocalMap -> Entry[] -> Entry -> value}) passes solely through JDK classes
 * with no application owner class in between.
 *
 * <h2>Detection</h2>
 *
 * <p>Starts from all thread objects and locates outgoing references to
 * {@code java.lang.ThreadLocal$ThreadLocalMap} by target class rather than field name (so snapshots
 * without resolved field names are supported uniformly).
 *
 * <p>For each discovered {@code ThreadLocalMap}, walks its entire dominator subtree to collect
 * everything exclusively retained by that map. Using the dominator subtree naturally excludes
 * globally shared objects referenced from {@code Entry} (such as the {@code ThreadLocal} key itself
 * or shared {@code ReferenceQueue} instances).
 *
 * <h2>Grouping</h2>
 *
 * <p>Findings are aggregated by retained object class across all threads so 200 pooled threads
 * holding identical buffers appear as a single clear summary line rather than 200 duplicate rows.
 */
public final class ThreadLocalInspection implements Inspection {

    /** Internal JVM name of Thread's backing map class (used by both threadLocals and inheritableThreadLocals). */
    private static final String THREAD_LOCAL_MAP = "java/lang/ThreadLocal$ThreadLocalMap";

    private static final String THREAD = "java/lang/Thread";

    @Override
    public String id() {
        return "thread-local";
    }

    @Override
    public String title() {
        return "ThreadLocal Retained Objects";
    }

    @Override
    public String summary() {
        return "Objects retained by ThreadLocal maps. "
                + "Pooled threads live indefinitely, so unremoved ThreadLocal values are never released.";
    }

    @Override
    public String unavailableReason(InspectionContext context) {
        return context.classIdOf(THREAD_LOCAL_MAP) < 0
                ? "No instances of " + THREAD_LOCAL_MAP + " found in this heap; no thread has used ThreadLocal." : "";
    }

    @Override
    public List<Finding> run(InspectionContext context) {
        int mapClass = context.classIdOf(THREAD_LOCAL_MAP);
        if (mapClass < 0) {
            return List.of();
        }
        HeapGraph graph = context.graph();
        DominatorTree dominators = context.dominators();
        int objectCount = context.objectCount();

        Set<Integer> threads = findThreads(context);
        Set<Integer> maps = new LinkedHashSet<>();
        for (int thread : threads) {
            long start = graph.refStartOf(thread);
            int count = graph.refCountOf(thread);
            for (int i = 0; i < count; i++) {
                int to = graph.refTargetAt(start + i);
                if (to >= 0 && to < objectCount && graph.classIdOf(to) == mapClass) {
                    maps.add(to);
                }
            }
        }
        if (maps.isEmpty()) {
            return List.of();
        }

        // Each ThreadLocalMap's dominator subtree contains the objects exclusively retained by it.
        // Subtrees of distinct maps are disjoint because neither map dominates the other.
        int classCount = context.classCount();
        long[] shallowPerClass = new long[classCount];
        long[] countPerClass = new long[classCount];
        int[] sizePerClass = new int[classCount];
        List<int[]> idsPerClass = new ArrayList<>(classCount);
        for (int i = 0; i < classCount; i++) {
            idsPerClass.add(null);
        }
        for (int map : maps) {
            dominators.forEachInSubtree(map, oid -> {
                int cid = graph.classIdOf(oid);
                if (cid < 0 || cid >= classCount) {
                    return;
                }
                countPerClass[cid]++;
                shallowPerClass[cid] += graph.shallowSizeOf(oid);
                if (sizePerClass[cid] >= Finding.MAX_OBJECTS) {
                    return;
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
            });
        }

        List<Finding> findings = new ArrayList<>();
        for (int cid = 0; cid < classCount; cid++) {
            if (countPerClass[cid] == 0) {
                continue;
            }
            int[] ids = idsPerClass.get(cid) == null
                    ? new int[0] : Arrays.copyOf(idsPerClass.get(cid), sizePerClass[cid]);
            long shallow = shallowPerClass[cid];
            long retained = context.retainedOf(ids);
            String title = context.className(cid) + ": " + countPerClass[cid]
                    + " instance(s) retained by ThreadLocal, occupying " + LargeArrayInspection.human(shallow);
            String detail = maps.size() + " thread(s) use ThreadLocal and exclusively retain these objects. "
                    + "Pooled threads remain alive indefinitely, so values left without a matching remove() are never collected.";
            findings.add(new Finding(id(), 0, title, detail, countPerClass[cid], shallow, retained,
                    shallow, "Shallow size of objects in the ThreadLocal retained set; "
                            + "summing across all reported classes equals total bytes exclusively retained by ThreadLocal maps",
                    ids, countPerClass[cid] > ids.length));
        }
        return findings;
    }

    /**
     * Collects all thread objects in the heap by combining {@code ROOT_THREAD_OBJECT} GC roots
     * (which cover {@code Thread} subclasses used by thread pools) with direct instances of
     * {@code java.lang.Thread} (which cover imported snapshots that omit thread root tags).
     */
    private static Set<Integer> findThreads(InspectionContext context) {
        Set<Integer> threads = new LinkedHashSet<>();
        HeapRoots roots = context.graph().roots();
        for (int i = 0; i < roots.count(); i++) {
            if (roots.rootTypeAt(i) == VlxFormat.ROOT_THREAD_OBJECT) {
                threads.add(roots.objectIdAt(i));
            }
        }
        int threadClass = context.classIdOf(THREAD);
        if (threadClass >= 0) {
            HeapGraph graph = context.graph();
            int objectCount = context.objectCount();
            for (int oid = 0; oid < objectCount; oid++) {
                if (graph.classIdOf(oid) == threadClass) {
                    threads.add(oid);
                }
            }
        }
        return threads;
    }
}
