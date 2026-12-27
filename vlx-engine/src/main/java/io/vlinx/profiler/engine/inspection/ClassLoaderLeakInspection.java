package io.vlinx.profiler.engine.inspection;

import io.vlinx.profiler.snapshot.ClassTable;
import io.vlinx.profiler.snapshot.HeapGraph;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Class Loader Leak inspection: flags class loader classes that have multiple live instances.
 *
 * <h2>Problem Pattern</h2>
 *
 * <p>During application hot-redeployment, containers create a fresh class loader for the new
 * version while the previous loader and all its loaded classes should become unreachable. Any
 * lingering reference — an unregistered {@code ThreadLocal}, a surviving timer thread, or a JDBC
 * driver registered in a global JDK table — pins the old class loader along with every class and
 * static field it loaded.
 *
 * <h2>Scope and Caveats of the Criterion</h2>
 *
 * <p>This inspection reports class loader classes whose live instance count meets
 * {@link #MIN_INSTANCES}. Plugin frameworks, scripting engines, and bytecode proxies legitimately
 * instantiate multiple class loaders simultaneously, so findings highlight <b>candidates worth
 * inspecting</b> rather than guaranteed leaks; confirm by checking whether instance counts grow
 * across redeployments and inspecting incoming GC-root paths.
 *
 * <h2>Identifying Class Loader Classes</h2>
 *
 * <p>Native snapshots do not always populate {@code ClassTable.superClassId} (only HPROF imports
 * guarantee full superclass chains), so walking upward to {@code java.lang.ClassLoader} is not
 * universally available. Instead, every class in {@link ClassTable} records the class name of the
 * loader that defined it: deduplicating that column yields all active non-bootstrap class loader
 * types in the heap.
 */
public final class ClassLoaderLeakInspection implements Inspection {

    /** Minimum live instances of a class loader class before reporting. */
    static final int MIN_INSTANCES = 3;

    @Override
    public String id() {
        return "class-loaders";
    }

    @Override
    public String title() {
        return "Class Loaders";
    }

    @Override
    public String summary() {
        return "Multiple live instances of the same class loader class. If an old class loader is "
                + "retained after redeployment, every class and static field it loaded remains in the heap.";
    }

    @Override
    public String unavailableReason(InspectionContext context) {
        return context.classCount() > 0 ? "" : "No heap data in this snapshot";
    }

    @Override
    public List<Finding> run(InspectionContext context) {
        int classCount = context.classCount();
        ClassTable classes = context.classes();

        // Collect all non-bootstrap class loader type names referenced in the class table,
        // counting how many classes are attributed to each loader type.
        Map<String, Integer> classesPerLoader = new HashMap<>();
        for (int cid = 0; cid < classCount; cid++) {
            String loader = classes.classLoader(cid);
            // "bootstrap" is a placeholder for the VM bootstrap loader, not an object class in the heap
            if (loader != null && !loader.isEmpty() && !"bootstrap".equals(loader)) {
                classesPerLoader.merge(loader, 1, Integer::sum);
            }
        }
        if (classesPerLoader.isEmpty()) {
            return List.of();
        }
        Set<String> loaderNames = classesPerLoader.keySet();

        // Precompute a boolean lookup indexed by classId for O(1) checks in the object scan loop.
        boolean[] isLoader = new boolean[classCount];
        boolean any = false;
        for (int cid = 0; cid < classCount; cid++) {
            // ClassTable.name uses JVM internal slashes while classLoader uses dotted names
            if (loaderNames.contains(classes.name(cid).replace('/', '.'))) {
                isLoader[cid] = true;
                any = true;
            }
        }
        if (!any) {
            return List.of();
        }

        HeapGraph graph = context.graph();
        int objectCount = context.objectCount();
        int[] countPerClass = new int[classCount];
        List<int[]> idsPerClass = new ArrayList<>(classCount);
        int[] sizePerClass = new int[classCount];
        for (int i = 0; i < classCount; i++) {
            idsPerClass.add(null);
        }

        for (int oid = 0; oid < objectCount; oid++) {
            int cid = graph.classIdOf(oid);
            if (cid < 0 || cid >= classCount || !isLoader[cid]) {
                continue;
            }
            countPerClass[cid]++;
            if (sizePerClass[cid] >= Finding.MAX_OBJECTS) {
                continue;
            }
            int[] ids = idsPerClass.get(cid);
            if (ids == null) {
                ids = new int[8];
                idsPerClass.set(cid, ids);
            } else if (sizePerClass[cid] == ids.length) {
                ids = Arrays.copyOf(ids, ids.length * 2);
                idsPerClass.set(cid, ids);
            }
            ids[sizePerClass[cid]++] = oid;
        }

        List<Finding> findings = new ArrayList<>();
        for (int cid = 0; cid < classCount; cid++) {
            if (countPerClass[cid] < MIN_INSTANCES) {
                continue;
            }
            int[] ids = idsPerClass.get(cid) == null
                    ? new int[0] : Arrays.copyOf(idsPerClass.get(cid), sizePerClass[cid]);
            long shallow = context.shallowOf(ids);
            long retained = context.retainedOf(ids);
            // At least one loader instance is actively serving current code; estimate savings from
            // reclaiming the (N - 1) extra instances.
            long perInstance = countPerClass[cid] > 0 ? retained / countPerClass[cid] : 0;
            long savings = perInstance * (countPerClass[cid] - 1);

            int loadedClasses = classesPerLoader.getOrDefault(
                    classes.name(cid).replace('/', '.'), 0);

            String title = context.className(cid) + " has " + countPerClass[cid]
                    + " live instances (" + loadedClasses + " loaded classes)";
            String detail = "A leaked class loader pins every class it defined along with its static fields. "
                    + "These loader instances retain " + LargeArrayInspection.human(retained)
                    + " directly (" + LargeArrayInspection.human(perInstance) + " per instance on average). "
                    + "Plugin frameworks and scripting engines legitimately run multiple loaders; "
                    + "to confirm a leak, check whether this count grows across redeployments and "
                    + "inspect paths to GC roots. Note that this byte total is a conservative lower "
                    + "bound: heap references point from Class to ClassLoader, so the loader does "
                    + "not dominate its loaded classes and their static fields in the Dominator Tree.";
            findings.add(new Finding(id(), 0, title, detail, countPerClass[cid], shallow, retained,
                    savings,
                    "Retained size of the (N - 1) extra class loader instances (excluding loaded classes and static fields not dominated by the loader)",
                    ids, countPerClass[cid] > ids.length));
        }
        return findings;
    }
}
