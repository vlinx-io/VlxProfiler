package io.vlinx.profiler.engine.diagnosis;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.ThreadDumps;
import io.vlinx.profiler.snapshot.ThreadTable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Boundary tests for {@link ThreadPoolStarvationDiagnosis}.
 *
 * <p>The critical distinction verified by {@link #cpuBusyWorkersDoNotTriggerStarvation} is between
 * CPU-saturated workers (all {@code RUNNABLE} and making progress) and starved workers (occupied
 * yet parked/blocked and unable to drain queued work).
 */
class ThreadPoolStarvationDiagnosisTest {

    private static final long SECOND = 1_000_000_000L;

    /** Shared stack-tree node IDs modeling realistic ThreadPoolExecutor worker stacks. */
    private static final int NODE_THREAD_RUN = 0;
    private static final int NODE_RUN_WORKER = 1;
    /** Idle worker parked inside ThreadPoolExecutor.getTask awaiting the next task. */
    private static final int NODE_IDLE = 2;
    /** Busy worker stalled waiting on a lock/condition inside a task. */
    private static final int NODE_STALLED = 3;
    /** Busy worker actively computing on CPU. */
    private static final int NODE_WORKING = 4;

    private final DiagnosisFixture fixture = new DiagnosisFixture();
    private final ThreadPoolStarvationDiagnosis diagnosis = new ThreadPoolStarvationDiagnosis();

    private MethodTable methods() {
        return fixture.methods(
                "java/lang/Thread#run",
                "java/util/concurrent/ThreadPoolExecutor#runWorker",
                "java/util/concurrent/ThreadPoolExecutor#getTask",
                "jdk/internal/misc/Unsafe#park",
                "com/demo/Task#compute");
    }

    private static StackTree stacks() {
        // Parent pointers: Thread.run is root, runWorker is its child, leaf frames hang under runWorker
        return DiagnosisFixture.stacks(
                new int[]{-1, NODE_THREAD_RUN, NODE_RUN_WORKER, NODE_RUN_WORKER, NODE_RUN_WORKER},
                new int[]{0, 1, 2, 3, 4});
    }

    /** State of a single worker thread within one thread dump. */
    private record Worker(int threadId, int stackNode, int state) {
    }

    static Worker idle(int threadId) {
        return new Worker(threadId, NODE_IDLE, VlxFormat.THREAD_STATE_WAITING);
    }

    static Worker stalled(int threadId) {
        return new Worker(threadId, NODE_STALLED, VlxFormat.THREAD_STATE_WAITING);
    }

    static Worker working(int threadId) {
        return new Worker(threadId, NODE_WORKING, VlxFormat.THREAD_STATE_RUNNABLE);
    }

    private ThreadDumps dumps(List<List<Worker>> perDump) {
        List<ThreadDumps.Dump> all = new ArrayList<>(perDump.size());
        for (int d = 0; d < perDump.size(); d++) {
            List<ThreadDumps.Entry> entries = new ArrayList<>();
            for (Worker w : perDump.get(d)) {
                entries.add(new ThreadDumps.Entry(w.threadId(), w.stackNode(), w.state(), 0,
                        0, -1, -1, List.of()));
            }
            all.add(new ThreadDumps.Dump((d + 1) * SECOND, fixture.intern("dump"), 0, 0, entries));
        }
        return new ThreadDumps(fixture.pool(), all);
    }

    private DiagnosisContext context(List<List<Worker>> perDump, int poolThreads,
                                     DiagnosisOptions options) {
        String[] names = new String[poolThreads];
        for (int i = 0; i < poolThreads; i++) {
            names[i] = "pool-1-thread-" + (i + 1);
        }
        ThreadTable threads = fixture.threads(names);
        MethodTable methods = methods();
        return fixture.dumpContext(dumps(perDump), threads, methods, stacks(),
                10 * SECOND, options);
    }

    private static List<Worker> allStalled(int n) {
        List<Worker> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(stalled(i));
        }
        return out;
    }

    @Test
    void reportsWhenAllWorkersAreOccupiedAndStalledAcrossDumps() {
        List<Conclusion> out = diagnosis.run(context(
                List.of(allStalled(4), allStalled(4)), 4, DiagnosisOptions.defaults()));
        assertEquals(1, out.size(), "Pool saturated and stalled across two dumps must report");
        assertTrue(out.get(0).title().contains("pool-1-thread-*"),
                "Conclusion must identify the pool: " + out.get(0).title());
        assertEquals(Conclusion.ImpactUnit.COUNT, out.get(0).impactUnit(),
                "Starvation impact unit is stalled worker COUNT");
    }

    @Test
    void cpuBusyWorkersDoNotTriggerStarvation() {
        // All 4 workers are busy executing tasks and RUNNABLE on CPU -> CPU saturation, not starvation.
        List<Worker> busy = List.of(working(0), working(1), working(2), working(3));
        assertTrue(diagnosis.run(context(List.of(busy, busy), 4,
                DiagnosisOptions.defaults())).isEmpty(),
                "Actively computing RUNNABLE pools must not be reported as starved");
    }

    @Test
    void spareIdleWorkerPreventsSaturationReport() {
        // 3 stalled workers + 1 idle worker in getTask -> incoming tasks can still run immediately
        List<Worker> partial = List.of(stalled(0), stalled(1), stalled(2), idle(3));
        assertTrue(diagnosis.run(context(List.of(partial, partial), 4,
                DiagnosisOptions.defaults())).isEmpty(),
                "Pool with an idle worker is not saturated");
    }

    @Test
    void singleSaturatedDumpDoesNotReport() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        List<Worker> loose = List.of(stalled(0), stalled(1), stalled(2), idle(3));
        assertTrue(diagnosis.run(context(List.of(allStalled(4), loose, loose), 4, options))
                .isEmpty(), "Only 1 of 3 dumps saturated is below the 2-dump minimum");

        assertEquals(1, diagnosis.run(context(List.of(allStalled(4), allStalled(4), loose), 4,
                options)).size(), "2 saturated dumps meets the threshold");
    }

    @Test
    void singleThreadExecutorsAreExcluded() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        List<Worker> one = List.of(stalled(0));
        assertTrue(diagnosis.run(context(List.of(one, one), 1, options)).isEmpty(),
                "Single-thread pools serialize tasks by design and must be excluded");
    }

    @Test
    void suppressesReportWhenStalledRatioIsBelowThreshold() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        // 4 busy workers: 1 stalled, 3 RUNNABLE -> 25% stalled, below default 50%
        List<Worker> mostly = List.of(stalled(0), working(1), working(2), working(3));
        assertTrue(diagnosis.run(context(List.of(mostly, mostly), 4, options)).isEmpty(),
                "25% stalled workers is below the 50% threshold");

        List<Worker> half = List.of(stalled(0), stalled(1), working(2), working(3));
        assertEquals(1, diagnosis.run(context(List.of(half, half), 4, options)).size(),
                "50% stalled workers meets the threshold");
    }

    @Test
    void insufficientDumpsExplainTriggerConfiguration() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        DiagnosisContext one = context(List.of(allStalled(4)), 4, options);
        String reason = diagnosis.unavailableReason(one);
        assertFalse(reason.isEmpty(), "Single thread dump must mark diagnosis unavailable");
        assertTrue(reason.contains("limit"), "Reason must mention increasing trigger limit: " + reason);

        DiagnosisContext none = fixture.dumpContext(dumps(List.of()), fixture.threads("main"),
                methods(), stacks(), 10 * SECOND, options);
        assertTrue(diagnosis.unavailableReason(none).contains("threadDump"),
                "Zero dumps must show threadDump() trigger syntax");
    }

    @Test
    void confidenceScalesWithFractionOfSaturatedDumps() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        List<Worker> loose = List.of(stalled(0), stalled(1), stalled(2), idle(3));
        Conclusion partial = diagnosis.run(context(
                List.of(allStalled(4), allStalled(4), allStalled(4), loose, loose), 4, options))
                .get(0);
        assertEquals(Confidence.MEDIUM, partial.confidence(),
                "3 of 5 dumps saturated indicates intermittent saturation -> MEDIUM");

        Conclusion justEnough = diagnosis.run(context(
                List.of(allStalled(4), allStalled(4), loose, loose), 4, options)).get(0);
        assertEquals(Confidence.LOW, justEnough.confidence(),
                "2 of 4 dumps barely meets threshold -> LOW");

        Conclusion always = diagnosis.run(context(
                List.of(allStalled(4), allStalled(4), allStalled(4)), 4, options)).get(0);
        assertEquals(Confidence.HIGH, always.confidence(),
                "All 3 dumps saturated -> HIGH");
    }

    @Test
    void stripsTrailingWorkerIndexToDerivePoolName() {
        assertEquals("pool-1-thread-*",
                ThreadPoolStarvationDiagnosis.poolNameOf("pool-1-thread-7"));
        assertEquals("http-nio-8080-exec-*",
                ThreadPoolStarvationDiagnosis.poolNameOf("http-nio-8080-exec-3"));
        assertEquals("scheduler", ThreadPoolStarvationDiagnosis.poolNameOf("scheduler"));
        assertEquals("12345", ThreadPoolStarvationDiagnosis.poolNameOf("12345"));
    }

    @Test
    void conclusionCarriesVerifiableEvidenceAndQueueCaveat() {
        Conclusion c = diagnosis.run(context(List.of(allStalled(4), allStalled(4)), 4,
                DiagnosisOptions.defaults())).get(0);
        assertTrue(hasEvidence(c, "Thread Pool"), "Must identify thread pool");
        assertTrue(hasEvidence(c, "Worker Threads"), "Must report worker count");
        assertTrue(hasEvidence(c, "Saturated Dumps"), "Must report saturated dump count");
        assertTrue(hasEvidence(c, "Top Stall Locations"), "Must report top stall locations");
        assertTrue(c.basis().contains("pool.stalledRatio"),
                "Basis must cite threshold key: " + c.basis());
        assertTrue(c.detail().contains("queue"),
                "Detail must note that task queue length is not captured: " + c.detail());
    }

    @Test
    void thresholdCanBeOverridden() {
        List<Worker> mostly = List.of(stalled(0), working(1), working(2), working(3));
        assertTrue(diagnosis.run(context(List.of(mostly, mostly), 4,
                DiagnosisOptions.defaults())).isEmpty(), "25% stalled is below default 50%");
        DiagnosisOptions loose = DiagnosisOptions.defaults().with("pool.stalledRatio", 0.2);
        assertEquals(1, diagnosis.run(context(List.of(mostly, mostly), 4, loose)).size(),
                "Lowering threshold to 20% must report");
    }

    private static boolean hasEvidence(Conclusion c, String label) {
        return c.evidence().stream().anyMatch(e -> e.label().equals(label));
    }
}
