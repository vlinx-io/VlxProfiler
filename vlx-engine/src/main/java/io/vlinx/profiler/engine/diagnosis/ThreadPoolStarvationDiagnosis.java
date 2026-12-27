package io.vlinx.profiler.engine.diagnosis;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.ThreadDumps;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thread Pool Starvation diagnosis: detects thread pools whose workers are completely occupied and
 * stalled waiting rather than making CPU progress.
 *
 * <h2>Saturation vs. Starvation</h2>
 *
 * <p>When all worker threads in a fixed-size pool are executing tasks and actively running on CPU,
 * the pool is CPU-saturated while still draining work. <b>Starvation</b> occurs when all worker
 * threads are occupied by tasks that are blocked waiting (on a monitor, network I/O, or a child
 * task submitted back to the same pool), preventing queued tasks from making progress while CPU
 * stays idle and request latency climbs.
 *
 * <h2>Identifying Pool Workers from Thread Dumps</h2>
 *
 * <p>Thread dumps capture the instantaneous call stack and state of every thread (unlike CPU
 * sampling, which barely observes parked/waiting threads):
 *
 * <ul>
 *   <li>A thread whose stack contains {@code java.util.concurrent.ThreadPoolExecutor.runWorker} is
 *       a JDK thread-pool worker;
 *   <li>If its stack also contains {@code ThreadPoolExecutor.getTask}, the worker is <b>idle</b>
 *       waiting for work from the queue; otherwise it is <b>busy</b> executing a task.
 * </ul>
 *
 * <p>Workers are then grouped into logical pools by stripping trailing digits from their thread
 * names (e.g. {@code pool-1-thread-1..8} -> {@code pool-1-thread-*}).
 *
 * <h2>Criteria</h2>
 *
 * <p>A pool is reported only when all three conditions hold:
 *
 * <ol>
 *   <li>Worker count is at least {@link DiagnosisOptions#poolMinWorkers()} (default 2; single-thread
 *       executors serialize work by design);
 *   <li>Busy worker fraction reaches {@link DiagnosisOptions#poolBusyRatio()} (default 100%) in at
 *       least {@link DiagnosisOptions#poolMinDumps()} thread dumps (default 2);
 *   <li>Across those saturated dumps, at least {@link DiagnosisOptions#poolStalledRatio()} (default
 *       50%) of busy workers are in a non-{@code RUNNABLE} state.
 * </ol>
 *
 * <p>Note that task queue backlog length is not recorded in snapshots (reading executor queue sizes
 * via reflection at capture time would intrude on the target JVM), so conclusions report worker
 * saturation and stall ratios rather than queued task counts.
 */
public final class ThreadPoolStarvationDiagnosis implements Diagnosis {

    public static final String ID = "pool-starvation";

    private static final String EXECUTOR_CLASS = "java/util/concurrent/ThreadPoolExecutor";
    private static final String RUN_WORKER = "runWorker";
    private static final String GET_TASK = "getTask";

    /** Maximum stall locations / states listed inline per conclusion. */
    private static final int TOP_THREADS = 3;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String title() {
        return "Thread Pool Starvation";
    }

    @Override
    public String summary() {
        return "Thread pools where all worker threads are occupied and stalled waiting";
    }

    @Override
    public String unavailableReason(DiagnosisContext context) {
        ThreadDumps dumps = context.threadDumps();
        if (dumps.count() == 0) {
            return "No thread dumps in this snapshot, so active versus idle pool workers at a point "
                    + "in time cannot be inspected. Add a periodic thread dump trigger when "
                    + "recording, e.g. trigger=name=dump;on=timer;interval=3s;limit=4;do=threadDump().";
        }
        if (dumps.count() < context.options().poolMinDumps()) {
            return "Only " + dumps.count() + " thread dump(s) in this snapshot, fewer than the "
                    + "required " + context.options().poolMinDumps()
                    + ". A single thread dump captures only one instant and can easily coincide "
                    + "with a brief busy spike. Increase the trigger limit and re-record.";
        }
        if (context.findMethod(EXECUTOR_CLASS, RUN_WORKER) < 0) {
            return "ThreadPoolExecutor.runWorker was not found in the method table, indicating no "
                    + "captured thread stack ran inside a standard JDK ThreadPoolExecutor worker "
                    + "loop (either ThreadPoolExecutor is unused or call stacks were not recorded).";
        }
        return "";
    }

    @Override
    public List<Conclusion> run(DiagnosisContext context) {
        int runWorker = context.findMethod(EXECUTOR_CLASS, RUN_WORKER);
        int getTask = context.findMethod(EXECUTOR_CLASS, GET_TASK);
        if (runWorker < 0) {
            return List.of();
        }
        ThreadDumps dumps = context.threadDumps();
        DiagnosisOptions options = context.options();

        Map<String, Pool> pools = new LinkedHashMap<>();
        for (int d = 0; d < dumps.count(); d++) {
            ThreadDumps.Dump dump = dumps.get(d);
            Map<String, Snapshot> perPool = new LinkedHashMap<>();
            for (ThreadDumps.Entry entry : dump.entries()) {
                if (!context.stackContains(entry.stackId(), runWorker)) {
                    continue;
                }
                String poolName = poolNameOf(context.threadName(entry.threadId()));
                Snapshot snapshot = perPool.computeIfAbsent(poolName, k -> new Snapshot());
                snapshot.workers++;
                boolean idle = getTask >= 0 && context.stackContains(entry.stackId(), getTask);
                if (idle) {
                    snapshot.idle++;
                    continue;
                }
                snapshot.busy++;
                if (entry.state() != VlxFormat.THREAD_STATE_RUNNABLE) {
                    snapshot.stalled++;
                    snapshot.note(context, entry);
                }
            }
            for (Map.Entry<String, Snapshot> e : perPool.entrySet()) {
                pools.computeIfAbsent(e.getKey(), Pool::new)
                        .add(dump, e.getValue(), options.poolBusyRatio());
            }
        }

        List<Conclusion> out = new ArrayList<>();
        for (Pool pool : pools.values()) {
            if (pool.maxWorkers < options.poolMinWorkers()) {
                continue;
            }
            if (pool.saturatedDumps < options.poolMinDumps()) {
                continue;
            }
            double stalledShare = pool.saturatedBusy == 0 ? 0
                    : (double) pool.saturatedStalled / pool.saturatedBusy;
            if (stalledShare < options.poolStalledRatio()) {
                continue;
            }
            out.add(build(context, pool, stalledShare));
        }

        // Order by cumulative stalled worker count descending, breaking ties by pool name.
        out.sort(Comparator.comparingLong(Conclusion::impact).reversed()
                .thenComparing(Conclusion::title));
        return out;
    }

    private Conclusion build(DiagnosisContext context, Pool pool, double stalledShare) {
        DiagnosisOptions options = context.options();
        int totalDumps = context.threadDumps().count();

        Confidence confidence;
        String reason;
        if (pool.saturatedDumps == totalDumps && totalDumps >= 3) {
            confidence = Confidence.HIGH;
            reason = "Pool was saturated in every one of the " + totalDumps
                    + " captured thread dumps, ruling out an isolated transient spike.";
        } else if (pool.saturatedDumps >= options.poolMinDumps() + 1) {
            confidence = Confidence.MEDIUM;
            reason = "Pool was saturated in " + pool.saturatedDumps + " of " + totalDumps
                    + " thread dumps, indicating intermittent saturation.";
        } else {
            confidence = Confidence.LOW;
            reason = "Pool was saturated in only " + pool.saturatedDumps + " of " + totalDumps
                    + " thread dumps, barely meeting the " + options.poolMinDumps()
                    + "-dump minimum; capture more thread dumps to confirm persistence.";
        }

        return Conclusion.builder(ID)
                .title("All " + pool.maxWorkers + " workers in thread pool " + pool.name
                        + " were occupied, with " + Evidence.formatPercent(stalledShare)
                        + " stalled waiting (possible starvation)")
                .detail("During saturated dumps, most occupied workers were blocked on locks or I/O "
                        + "rather than running on CPU, stalling task progression while CPU stays idle "
                        + "(commonly caused by tasks awaiting sub-tasks submitted to the same pool). "
                        + "Note that task queue length is not recorded in snapshots, so this "
                        + "conclusion reports pool saturation and worker stall state rather than queue depth.")
                .basis("Requires all three: worker count >= " + options.poolMinWorkers()
                        + " (observed " + pool.maxWorkers + "); busy worker ratio >= "
                        + Evidence.formatPercent(options.poolBusyRatio()) + " across at least "
                        + options.poolMinDumps() + " dumps (observed " + pool.saturatedDumps
                        + "); and non-RUNNABLE share among busy workers >= "
                        + Evidence.formatPercent(options.poolStalledRatio()) + " (observed "
                        + Evidence.formatPercent(stalledShare) + "). "
                        + "Project heuristics configurable via pool.minWorkers, pool.minDumps, "
                        + "pool.busyRatio, and pool.stalledRatio.")
                .confidence(confidence, reason)
                .impact(pool.saturatedStalled, Conclusion.ImpactUnit.COUNT,
                        "Sum of stalled worker observations across saturated thread dumps (one thread stalled across three dumps counts as three occurrences).")
                .evidence("Thread Pool", pool.name)
                .evidence("Worker Threads", pool.maxWorkers + " threads")
                .evidence("Saturated Dumps", pool.saturatedDumps + " of " + totalDumps + " dumps")
                .percent("Stalled Share When Saturated", stalledShare)
                .evidence("First Saturated Offset", Evidence.formatNanos(pool.firstSaturatedNanos))
                .evidence("Top Stall Locations", pool.topStacks())
                .evidence("Stalled Thread States", pool.states())
                .verify("Inspect those thread dumps filtered by thread name in the Thread Dumps view, "
                        + "or query /api/sessions/{id}/threads/dumps.")
                .build();
    }

    /**
     * Derives a pool pattern from a worker thread name by replacing trailing digits with {@code *}.
     *
     * <p>{@code pool-1-thread-7} becomes {@code pool-1-thread-*}; {@code http-nio-8080-exec-3}
     * becomes {@code http-nio-8080-exec-*}. Names without trailing digits (or all-digit names) are
     * returned unchanged.
     */
    static String poolNameOf(String threadName) {
        int end = threadName.length();
        while (end > 0 && Character.isDigit(threadName.charAt(end - 1))) {
            end--;
        }
        if (end == threadName.length() || end == 0) {
            return threadName;
        }
        return threadName.substring(0, end) + "*";
    }

    /** Single-dump worker state breakdown for one pool. */
    private static final class Snapshot {
        int workers;
        int busy;
        int idle;
        int stalled;
        final Map<String, long[]> stackTops = new LinkedHashMap<>();
        final Map<String, long[]> states = new LinkedHashMap<>();

        void note(DiagnosisContext context, ThreadDumps.Entry entry) {
            String top = context.stackTop(entry.stackId());
            if (!top.isEmpty()) {
                stackTops.computeIfAbsent(top, k -> new long[1])[0]++;
            }
            states.computeIfAbsent(VlxFormat.threadStateName(entry.state()),
                    k -> new long[1])[0]++;
        }
    }

    /** Multi-dump aggregate for one pool. */
    private static final class Pool {
        final String name;
        int maxWorkers;
        int saturatedDumps;
        long saturatedBusy;
        long saturatedStalled;
        long firstSaturatedNanos = -1;
        final Map<String, long[]> stackTops = new LinkedHashMap<>();
        final Map<String, long[]> states = new LinkedHashMap<>();

        Pool(String name) {
            this.name = name;
        }

        void add(ThreadDumps.Dump dump, Snapshot snapshot, double busyRatio) {
            maxWorkers = Math.max(maxWorkers, snapshot.workers);
            if (snapshot.workers == 0) {
                return;
            }
            if ((double) snapshot.busy / snapshot.workers >= busyRatio) {
                saturatedDumps++;
                saturatedBusy += snapshot.busy;
                saturatedStalled += snapshot.stalled;
                if (firstSaturatedNanos < 0) {
                    firstSaturatedNanos = dump.timeNanos();
                }
                merge(stackTops, snapshot.stackTops);
                merge(states, snapshot.states);
            }
        }

        private static void merge(Map<String, long[]> into, Map<String, long[]> from) {
            for (Map.Entry<String, long[]> e : from.entrySet()) {
                into.computeIfAbsent(e.getKey(), k -> new long[1])[0] += e.getValue()[0];
            }
        }

        String topStacks() {
            return top(stackTops, TOP_THREADS, "no call stacks recorded in thread dumps");
        }

        String states() {
            return top(states, TOP_THREADS, "no thread states recorded in thread dumps");
        }

        private static String top(Map<String, long[]> counts, int limit, String whenEmpty) {
            if (counts.isEmpty()) {
                return whenEmpty;
            }
            List<Map.Entry<String, long[]>> entries = new ArrayList<>(counts.entrySet());
            // Break count ties lexicographically for deterministic output
            entries.sort(Comparator.<Map.Entry<String, long[]>>comparingLong(e -> e.getValue()[0])
                    .reversed().thenComparing(Map.Entry::getKey));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < entries.size() && i < limit; i++) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                sb.append(entries.get(i).getKey()).append(" (")
                        .append(entries.get(i).getValue()[0]).append(')');
            }
            return sb.toString();
        }
    }
}
