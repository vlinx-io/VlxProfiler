package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Random;

/**
 * Builds synthetic snapshots with known structure and hand-verified expected metrics, shared across
 * snapshot and analysis engine unit tests.
 *
 * <p>Every dataset constructed here has exact hand-calculated expected values documented on its
 * builder method so tests verify numerical correctness rather than merely checking for crashes.
 */
public final class TestSnapshotFactory {

    private TestSnapshotFactory() {
    }

    // ================= CPU Sampling Section =================

    /*
     * Synthetic Call Tree (four distinct stacks):
     *
     *   App.main
     *     +- Service.handle
     *          +- Repo.query
     *          |    +- Socket.read
     *          +- Json.parse
     *
     * Five samples (timestamps in ns, weights in ns):
     *   #0 thread 0(main)   stack S1=[query,handle,main]      state RUNNABLE weight 10ms
     *   #1 thread 0(main)   stack S2=[parse,handle,main]      state RUNNABLE weight 20ms
     *   #2 thread 1(worker) stack S3=[read,query,handle,main] state NET_IO   weight 30ms
     *   #3 thread 1(worker) stack S1                          state RUNNABLE weight 40ms
     *   #4 thread 0(main)   stack S4=[handle,main]            state RUNNABLE weight 5ms
     *
     * Expected all-states totals:
     *   App.main       total=105ms self=0
     *   Service.handle total=105ms self=5ms
     *   Repo.query     total=80ms  self=50ms
     *   Json.parse     total=20ms  self=20ms
     *   Socket.read    total=30ms  self=30ms
     */

    public static final long MS = 1_000_000L;

    /** Method IDs matching the registration order in {@link #writeCpuSnapshot}. */
    public static final int METHOD_MAIN = 0;
    public static final int METHOD_HANDLE = 1;
    public static final int METHOD_QUERY = 2;
    public static final int METHOD_PARSE = 3;
    public static final int METHOD_READ = 4;

    public static final int THREAD_MAIN = 0;
    public static final int THREAD_WORKER = 1;

    /** Probe ID of the single JDBC probe in the synthetic snapshot. */
    public static final int PROBE_JDBC = 0;

    /** Writes a snapshot containing CPU, allocation, telemetry, GC, monitor, and probe data. */
    public static Path writeCpuSnapshot(Path file) throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            fillCpu(w);
        }
        return file;
    }

    /** Populates {@code w} with the synthetic CPU and runtime profiling dataset documented above. */
    public static void fillCpu(SnapshotWriter w) throws IOException {
        w.putMeta("jvm.version", "21.0.1");
        w.putMeta("process.pid", "4242");
        w.putMeta("process.name", "synthetic-app");
        w.putMeta("sampling.intervalNanos", "10000000");
        w.putMeta("recording.durationNanos", "1000000000");
        w.setBaseNanos(1_000_000_000L);

        int main = w.internMethod("com/example/App", "main", "([Ljava/lang/String;)V", "App.java", 0);
        int handle = w.internMethod("com/example/Service", "handle", "()V", "Service.java", 0);
        int query = w.internMethod("com/example/Repo", "query", "()Ljava/util/List;", "Repo.java", 0);
        int parse = w.internMethod("com/example/util/Json", "parse", "()V", "Json.java", 0);
        int read = w.internMethod("java/net/SocketInputStream", "read", "()I", null,
                MethodTable.FLAG_NATIVE);

        w.addThread("main", "main", 1001, 0, 0);
        w.addThread("worker-1", "pool", 1002, 0, ThreadTable.FLAG_DAEMON);

        int s1 = w.internStack(new int[]{query, handle, main}, new int[]{40, 20, 10});
        int s2 = w.internStack(new int[]{parse, handle, main}, new int[]{7, 21, 10});
        int s3 = w.internStack(new int[]{read, query, handle, main}, new int[]{-1, 41, 20, 10});
        int s4 = w.internStack(new int[]{handle, main}, new int[]{25, 10});

        try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
            cpu.add(10 * MS, THREAD_MAIN, s1, VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
            cpu.add(20 * MS, THREAD_MAIN, s2, VlxFormat.THREAD_STATE_RUNNABLE, 20 * MS);
            cpu.add(30 * MS, THREAD_WORKER, s3, VlxFormat.THREAD_STATE_NET_IO, 30 * MS);
            cpu.add(40 * MS, THREAD_WORKER, s1, VlxFormat.THREAD_STATE_RUNNABLE, 40 * MS);
            cpu.add(50 * MS, THREAD_MAIN, s4, VlxFormat.THREAD_STATE_RUNNABLE, 5 * MS);
        }

        int strCls = w.internClass("java/lang/String", null, 24, -1, 0);
        int listCls = w.internClass("java/util/ArrayList", null, 40, -1, 0);
        try (SnapshotWriter.AllocSampleWriter alloc = w.beginAllocSamples()) {
            // Two allocation samples: String sampled once representing 100 allocations; ArrayList representing 2.
            alloc.add(11 * MS, THREAD_MAIN, s1, strCls, 24, 100, 0);
            alloc.add(21 * MS, THREAD_MAIN, s2, listCls, 40, 2, AllocSampleCursor.FLAG_OUTSIDE_TLAB);
        }

        try (SnapshotWriter.TelemetryWriter tel = w.beginTelemetry()) {
            tel.add(VlxFormat.TELEMETRY_HEAP_USED, 0, 100L << 20);
            tel.add(VlxFormat.TELEMETRY_HEAP_USED, 10 * MS, 140L << 20);
            tel.add(VlxFormat.TELEMETRY_HEAP_USED, 20 * MS, 90L << 20);
            tel.add(VlxFormat.TELEMETRY_THREAD_COUNT, 0, 8);
            tel.add(VlxFormat.TELEMETRY_THREAD_COUNT, 20 * MS, 9);
        }

        try (SnapshotWriter.GcEventWriter gc = w.beginGcEvents()) {
            gc.add(15 * MS, 3 * MS, "G1 Young Generation", "Allocation Failure",
                    140L << 20, 90L << 20, 0);
        }

        // Two exception throw sites (one caught, one uncaught) with distinct counts to avoid accidental ties.
        int nfeCls = w.internClass("java/lang/NumberFormatException", null, 16, -1, 0);
        int useCls = w.internClass("java/lang/UnsupportedOperationException", null, 16, -1, 0);
        try (SnapshotWriter.ExceptionSiteWriter exc = w.beginExceptionSites()) {
            exc.add(nfeCls, parse, 42, s2, 20000, 5 * MS, 25 * MS, 0);
            exc.add(useCls, handle, 7, -1, 3, 6 * MS, 8 * MS, 3);
        }

        try (SnapshotWriter.MonitorEventWriter mon = w.beginMonitorEvents()) {
            mon.add(12 * MS, VlxFormat.MONITOR_EVENT_BLOCKED, THREAD_WORKER, THREAD_MAIN,
                    listCls, 3, 2 * MS, s1);
        }

        // Probe events: two SQL queries (one normal, one throwing) plus one stackless event.
        w.putMeta("probe.0.name", "jdbc");
        w.putMeta("probe.0.displayName", "JDBC");
        int sqlSelect = w.internString("select name from users where id = 42");
        int sqlUpdate = w.internString("update orders set amount = amount + 1");
        int endpoint = w.internString("GET /orders/{}");
        try (SnapshotWriter.ProbeEventWriter probe = w.beginProbeEvents()) {
            // First two belong to the same HTTP endpoint; the third has no endpoint (e.g. background job).
            probe.add(13 * MS, PROBE_JDBC, THREAD_MAIN, s1, 4 * MS, sqlSelect, -1, 0, endpoint);
            probe.add(18 * MS, PROBE_JDBC, THREAD_WORKER, s2, 7 * MS, sqlUpdate, -1,
                    1 | ProbeEventCursor.FLAG_THREW, endpoint);
            probe.add(22 * MS, PROBE_JDBC, THREAD_MAIN, -1, 1 * MS, sqlSelect, -1,
                    ProbeEventCursor.FLAG_NO_STACK);
        }

        // Control objects: two JDBC connections, one closed and one left open (leaked).
        int jdbcUrl = w.internString("jdbc:h2:mem:demo");
        try (SnapshotWriter.ControlObjectWriter co = w.beginControlObjects()) {
            co.add(1, PROBE_JDBC, jdbcUrl, 5 * MS, 30 * MS, s1, THREAD_MAIN);
            co.add(2, PROBE_JDBC, jdbcUrl, 8 * MS, 0, s2, THREAD_WORKER);
        }

        try (SnapshotWriter.ThreadStateWriter ts = w.beginThreadStates()) {
            ts.add(0, THREAD_MAIN, VlxFormat.THREAD_STATE_RUNNABLE);
            ts.add(25 * MS, THREAD_WORKER, VlxFormat.THREAD_STATE_NET_IO);
        }
    }

    // ================= Thread Dumps Section =================

    /*
     * Two hand-calculated thread dumps reusing stacks S1..S4 from fillCpu plus four extra threads.
     *
     * Dump 1 (100 ms, label "first"):
     *   main(0)         stack S4  RUNNABLE  holds ArrayList#3
     *   worker(1)       stack S1  BLOCKED   waiting on ArrayList#3 owned by main
     *   pool-1(2)       stack S2  WAITING
     *   pool-2(3)       stack S2  WAITING
     *   pool-3(4)       stack S2  WAITING
     *   short-lived(5)  stack S3  RUNNABLE
     *   -> Grouped by stack: 4 groups (S2 x3, S4 x1, S1 x1, S3 x1)
     *
     * Dump 2 (200 ms, label "second"):
     *   main(0)         stack S4  RUNNABLE  holds ArrayList#3
     *   worker(1)       stack S2  WAITING   <- stack changed
     *   pool-1(2)       stack S2  WAITING
     *   pool-2(3)       stack S2  WAITING
     *   pool-3(4)       stack S2  WAITING
     *   newcomer(6)     stack S1  RUNNABLE  <- added
     *   -> Diff against dump 1: 1 ended, 1 new, 1 changed, 4 unchanged
     */

    public static final int THREAD_POOL1 = 2;
    public static final int THREAD_SHORT_LIVED = 5;
    public static final int THREAD_NEWCOMER = 6;

    /** Writes a snapshot containing both the synthetic CPU data and two thread dumps. */
    public static Path writeThreadDumpSnapshot(Path file) throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            fillCpu(w);
            fillThreadDumps(w);
        }
        return file;
    }

    public static void fillThreadDumps(SnapshotWriter w) throws IOException {
        // Method and stack interning are idempotent; passing the same arguments returns the existing IDs.
        int main = w.internMethod("com/example/App", "main", "([Ljava/lang/String;)V", "App.java", 0);
        int handle = w.internMethod("com/example/Service", "handle", "()V", "Service.java", 0);
        int query = w.internMethod("com/example/Repo", "query", "()Ljava/util/List;", "Repo.java", 0);
        int parse = w.internMethod("com/example/util/Json", "parse", "()V", "Json.java", 0);
        int read = w.internMethod("java/net/SocketInputStream", "read", "()I", null,
                MethodTable.FLAG_NATIVE);
        int s1 = w.internStack(new int[]{query, handle, main}, new int[]{40, 20, 10});
        int s2 = w.internStack(new int[]{parse, handle, main}, new int[]{7, 21, 10});
        int s3 = w.internStack(new int[]{read, query, handle, main}, new int[]{-1, 41, 20, 10});
        int s4 = w.internStack(new int[]{handle, main}, new int[]{25, 10});
        int listCls = w.internClass("java/util/ArrayList", null, 40, -1, 0);

        w.addThread("pool-1", "pool", 1003, 0, ThreadTable.FLAG_DAEMON);
        w.addThread("pool-2", "pool", 1004, 0, ThreadTable.FLAG_DAEMON);
        w.addThread("pool-3", "pool", 1005, 0, ThreadTable.FLAG_DAEMON);
        w.addThread("short-lived", "main", 1006, 0, 0);
        w.addThread("newcomer", "main", 1007, 0, 0);

        int labelFirst = w.internString("first");
        int labelSecond = w.internString("second");
        long[] heldByMain = {3};
        int[] heldClass = {listCls};

        try (SnapshotWriter.ThreadDumpWriter dumps = w.beginThreadDumps()) {
            dumps.beginDump(100 * MS, labelFirst, ThreadDumps.DUMP_FLAG_HAS_LOCKS, 7);
            dumps.addEntry(THREAD_MAIN, s4, VlxFormat.THREAD_STATE_RUNNABLE, 0,
                    0, -1, -1, heldByMain, heldClass);
            dumps.addEntry(THREAD_WORKER, s1, VlxFormat.THREAD_STATE_BLOCKED,
                    ThreadDumps.ENTRY_FLAG_DAEMON, 3, listCls, THREAD_MAIN, null, null);
            dumps.addEntry(THREAD_POOL1, s2, VlxFormat.THREAD_STATE_WAITING,
                    ThreadDumps.ENTRY_FLAG_DAEMON, 0, -1, -1, null, null);
            dumps.addEntry(THREAD_POOL1 + 1, s2, VlxFormat.THREAD_STATE_WAITING,
                    ThreadDumps.ENTRY_FLAG_DAEMON, 0, -1, -1, null, null);
            dumps.addEntry(THREAD_POOL1 + 2, s2, VlxFormat.THREAD_STATE_WAITING,
                    ThreadDumps.ENTRY_FLAG_DAEMON, 0, -1, -1, null, null);
            dumps.addEntry(THREAD_SHORT_LIVED, s3, VlxFormat.THREAD_STATE_RUNNABLE, 0,
                    0, -1, -1, null, null);
            dumps.endDump();

            dumps.beginDump(200 * MS, labelSecond, ThreadDumps.DUMP_FLAG_HAS_LOCKS, 9);
            dumps.addEntry(THREAD_MAIN, s4, VlxFormat.THREAD_STATE_RUNNABLE, 0,
                    0, -1, -1, heldByMain, heldClass);
            dumps.addEntry(THREAD_WORKER, s2, VlxFormat.THREAD_STATE_WAITING,
                    ThreadDumps.ENTRY_FLAG_DAEMON, 0, -1, -1, null, null);
            dumps.addEntry(THREAD_POOL1, s2, VlxFormat.THREAD_STATE_WAITING,
                    ThreadDumps.ENTRY_FLAG_DAEMON, 0, -1, -1, null, null);
            dumps.addEntry(THREAD_POOL1 + 1, s2, VlxFormat.THREAD_STATE_WAITING,
                    ThreadDumps.ENTRY_FLAG_DAEMON, 0, -1, -1, null, null);
            dumps.addEntry(THREAD_POOL1 + 2, s2, VlxFormat.THREAD_STATE_WAITING,
                    ThreadDumps.ENTRY_FLAG_DAEMON, 0, -1, -1, null, null);
            dumps.addEntry(THREAD_NEWCOMER, s1, VlxFormat.THREAD_STATE_RUNNABLE, 0,
                    0, -1, -1, null, null);
            dumps.endDump();
        }
    }

    // ================= Heap Section =================

    /**
     * Specification of a synthetic heap graph. Object IDs correspond to array indices, and outgoing
     * edges are grouped by source object as required by the snapshot wire format.
     *
     * @param classNames   class names indexed by class ID
     * @param classOf      class ID of each object
     * @param shallowSize  shallow size in bytes of each object
     * @param outRefs      outgoing reference targets (object IDs) for each object
     * @param roots        object IDs marked as GC roots
     */
    public record HeapSpec(String[] classNames, int[] classOf, long[] shallowSize,
                           int[][] outRefs, int[] roots) {

        public int objectCount() {
            return classOf.length;
        }
    }

    /*
     * Hand-calculated small heap graph (arrows show reference direction, shallow sizes in parens):
     *
     *   [root] -> 0(16) -+-> 1(32) -+-> 3(128) -> 5(512) -+
     *                    |          +-> 4(256) ----------++-> 6(1024) -> 7(2048)
     *                    +-> 2(64) --> 3
     *                      8(8) unreferenced and not a GC root -- unreachable
     *
     * Dominators (super-root denoted R):
     *   idom(0)=R  idom(1)=0  idom(2)=0  idom(3)=0   <- 3 is reachable via 1 and 2, LCA is 0
     *   idom(4)=1  idom(5)=3  idom(6)=0              <- 6 is reachable via 4 and 5, LCA falls back to 0
     *   idom(7)=6  8 is unreachable
     *
     * Retained sizes:
     *   7=2048  6=3072  5=512  4=256  3=640  2=64  1=288  0=4080
     */
    public static final int[] EXPECTED_IDOM = {-1, 0, 0, 0, 1, 3, 0, 6, -2};
    public static final long[] EXPECTED_RETAINED = {4080, 288, 64, 640, 256, 512, 3072, 2048, 0};

    /** Returns the hand-verified small heap graph documented above. */
    public static HeapSpec sampleHeap() {
        String[] classNames = {"com/example/Node", "com/example/Big", "com/example/Orphan"};
        int[] classOf = {0, 0, 0, 0, 0, 0, 1, 1, 2};
        long[] shallow = {16, 32, 64, 128, 256, 512, 1024, 2048, 8};
        int[][] refs = {
                {1, 2},     // 0
                {3, 4},     // 1
                {3},        // 2
                {5},        // 3
                {6},        // 4
                {6},        // 5
                {7},        // 6
                {},         // 7
                {}          // 8
        };
        return new HeapSpec(classNames, classOf, shallow, refs, new int[]{0});
    }

    /** Writes a heap-only snapshot for {@code spec}. */
    public static Path writeHeapSnapshot(Path file, HeapSpec spec) throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.1");
            fillHeap(w, spec);
        }
        return file;
    }

    /** Writes a full snapshot containing both CPU profiling data and the sample heap graph. */
    public static Path writeFullSnapshot(Path file) throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            fillCpu(w);
            fillHeap(w, sampleHeap());
        }
        return file;
    }

    public static void fillHeap(SnapshotWriter w, HeapSpec spec) throws IOException {
        int[] classIds = new int[spec.classNames().length];
        for (int i = 0; i < classIds.length; i++) {
            classIds[i] = w.internClass(spec.classNames()[i], null, 0, -1, 0);
        }
        int fieldName = w.internString("next");

        int n = spec.objectCount();
        long totalRefs = 0;
        for (int[] refs : spec.outRefs()) {
            totalRefs += refs.length;
        }

        boolean[] isRoot = new boolean[n];
        for (int r : spec.roots()) {
            isRoot[r] = true;
        }

        try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(n)) {
            long refStart = 0;
            for (int i = 0; i < n; i++) {
                int count = spec.outRefs()[i].length;
                ow.add(classIds[spec.classOf()[i]], spec.shallowSize()[i], refStart, count,
                        isRoot[i] ? HeapGraph.FLAG_GC_ROOT : 0);
                refStart += count;
            }
        }
        try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(totalRefs)) {
            for (int i = 0; i < n; i++) {
                for (int target : spec.outRefs()[i]) {
                    rw.add(target, VlxFormat.REF_FIELD, fieldName);
                }
            }
        }
        try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
            for (int r : spec.roots()) {
                rr.add(r, VlxFormat.ROOT_JAVA_FRAME, 0, -1);
            }
        }
    }

    /**
     * Generates a random large heap graph for performance benchmarks.
     *
     * <p>Two structural invariants hold: object {@code i} always references {@code i + 1} so every
     * object is reachable from root 0, and additional random cross-edges simulate realistic heap
     * entanglement so dominator tree computation does not degenerate into a simple chain.
     *
     * @param extraRefsPerObject number of random outgoing edges per object beyond the spine edge
     */
    public static Path writeRandomHeapSnapshot(Path file, int objectCount,
                                               int extraRefsPerObject, long seed) throws IOException {
        Random random = new Random(seed);
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            int classCount = 16;
            int[] classIds = new int[classCount];
            for (int i = 0; i < classCount; i++) {
                classIds[i] = w.internClass("com/example/Gen" + i, null, 32, -1, 0);
            }
            int fieldName = w.internString("ref");

            // Precompute per-object outgoing edge counts to determine refStart before streaming targets.
            long totalRefs = 0;
            int[] refCounts = new int[objectCount];
            for (int i = 0; i < objectCount; i++) {
                refCounts[i] = (i + 1 < objectCount ? 1 : 0) + extraRefsPerObject;
                totalRefs += refCounts[i];
            }

            try (SnapshotWriter.HeapObjectWriter ow = w.beginHeapObjects(objectCount)) {
                long refStart = 0;
                for (int i = 0; i < objectCount; i++) {
                    ow.add(classIds[i % classCount], 16 + (i % 64), refStart, refCounts[i],
                            i == 0 ? HeapGraph.FLAG_GC_ROOT : 0);
                    refStart += refCounts[i];
                }
            }
            try (SnapshotWriter.HeapRefWriter rw = w.beginHeapRefs(totalRefs)) {
                for (int i = 0; i < objectCount; i++) {
                    if (i + 1 < objectCount) {
                        rw.add(i + 1, VlxFormat.REF_FIELD, fieldName);
                    }
                    for (int k = 0; k < extraRefsPerObject; k++) {
                        rw.add(random.nextInt(objectCount), VlxFormat.REF_FIELD, fieldName);
                    }
                }
            }
            try (SnapshotWriter.HeapRootWriter rr = w.beginHeapRoots()) {
                rr.add(0, VlxFormat.ROOT_STICKY_CLASS, -1, -1);
            }
        }
        return file;
    }
}
