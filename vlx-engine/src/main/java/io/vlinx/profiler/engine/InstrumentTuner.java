package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.InstrumentCallCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.StackTree;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Automatic instrumentation scope tuner: identifies classes whose instrumentation overhead
 * outweighs their execution time and suggests {@code ignored:} filter rules.
 *
 * <p>Users enabling instrumentation on a broad package often include trivial getters or helpers
 * invoked millions of times per second. The resulting slowdown is dominated by instrumentation
 * hooks rather than application logic, skewing call tree timings.
 *
 * <h2>Criterion: Instrumentation Overhead vs. Self Time</h2>
 *
 * <p>The agent measures per-call hook cost at startup and records it in snapshot metadata under
 * {@code instrument.nanosPerCall}. A method's estimated instrumentation overhead is
 * {@code invocations * nanosPerCall}. Comparing that overhead against self time:
 *
 * <ul>
 *   <li>Overhead much smaller than self time: worth instrumenting; measurement distortion is low.</li>
 *   <li>Overhead comparable to or exceeding self time: counterproductive; hook cost dominates the
 *       observed duration.</li>
 * </ul>
 *
 * <p>An absolute savings floor ({@link #MIN_SAVING_NANOS}) filters out low-volume methods whose
 * overhead share is high in percentage terms but negligible in wall-clock impact.
 *
 * <h2>Class-Level Granularity</h2>
 *
 * <p>{@link MethodFilter} operates on class names rather than individual methods, so metrics are
 * aggregated per class and each recommendation formats directly as an {@code instrfilter=} rule.
 *
 * <p>If no measured {@code nanosPerCall} is present in the snapshot, {@link Result#usable()} is
 * {@code false} and no advice is emitted rather than guessing a constant that could hide real hot
 * spots.
 */
public final class InstrumentTuner {

    /**
     * Minimum ratio of {@code overhead / (selfTime + overhead)} required to flag a class.
     */
    private static final double SHARE_THRESHOLD = 1.0 / 3;

    /** Minimum estimated overhead savings (1 ms) required to emit a recommendation. */
    private static final long MIN_SAVING_NANOS = 1_000_000L;

    private InstrumentTuner() {
    }

    /**
     * Tuning recommendation for a single class.
     *
     * @param className     class suggested for exclusion
     * @param invocations   total invocations across all instrumented methods of this class
     * @param selfNanos     total self time across those invocations (excluding callees)
     * @param overheadNanos estimated instrumentation overhead ({@code invocations * nanosPerCall})
     * @param methodCount   number of distinct instrumented methods in this class
     * @param hottestMethod method with the highest invocation count in this class
     */
    public record Advice(String className, long invocations, long selfNanos, long overheadNanos,
                         int methodCount, String hottestMethod) {

        /** Ratio of instrumentation overhead to {@code selfNanos + overheadNanos}. */
        public double overheadShare() {
            long denominator = selfNanos + overheadNanos;
            return denominator <= 0 ? 0 : overheadNanos / (double) denominator;
        }

        /** Rule string ready to paste into {@code instrfilter=}. */
        public String suggestedRule() {
            return "ignored:" + className;
        }
    }

    /** Output of an instrumentation tuning analysis pass. */
    public record Result(double nanosPerCall, long totalInvocations, long totalOverheadNanos,
                         long totalSelfNanos, List<Advice> advice) {

        /** Returns {@code true} when a measured {@code nanosPerCall} was available. */
        public boolean usable() {
            return nanosPerCall > 0;
        }

        /** Ratio of total instrumentation overhead to total self time plus overhead. */
        public double overheadShare() {
            long denominator = totalSelfNanos + totalOverheadNanos;
            return denominator <= 0 ? 0 : totalOverheadNanos / (double) denominator;
        }

        /** Joins all suggested rules into a semicolon-separated {@code instrfilter=} string. */
        public String suggestedFilter() {
            StringBuilder sb = new StringBuilder();
            for (Advice a : advice) {
                if (sb.length() > 0) {
                    sb.append(';');
                }
                sb.append(a.suggestedRule());
            }
            return sb.toString();
        }
    }

    public static Result analyze(SnapshotReader reader) throws IOException {
        double nanosPerCall = 0;
        String measured = reader.meta().get("instrument.nanosPerCall");
        if (measured != null) {
            try {
                nanosPerCall = Double.parseDouble(measured);
            } catch (NumberFormatException e) {
                nanosPerCall = 0;
            }
        }
        return analyze(reader.instrumentCalls(), reader.methods(), reader.stacks(), nanosPerCall);
    }

    /**
     * @param nanosPerCall measured per-call instrumentation overhead in nanoseconds; if {@code <= 0},
     *                     totals are still computed but no recommendations are emitted
     */
    public static Result analyze(InstrumentCallCursor calls, MethodTable methods, StackTree stacks,
                                 double nanosPerCall) {
        // Compute per-record self time by subtracting direct children's cumulative durations.
        Map<Long, Integer> byNode = new HashMap<>(Math.max(16, calls.size() * 2));
        long[] self = new long[calls.size()];
        for (int i = 0; i < calls.size(); i++) {
            self[i] = calls.totalNanosAt(i);
            byNode.put((((long) calls.stackIdAt(i)) << 32) | (calls.threadIdAt(i) & 0xFFFFFFFFL), i);
        }
        for (int i = 0; i < calls.size(); i++) {
            int parentNode = stacks.parentOf(calls.stackIdAt(i));
            if (parentNode < 0) {
                continue;
            }
            Integer parent = byNode.get(
                    (((long) parentNode) << 32) | (calls.threadIdAt(i) & 0xFFFFFFFFL));
            if (parent != null) {
                self[parent] -= calls.totalNanosAt(i);
            }
        }

        Map<String, Bucket> byClass = new HashMap<>();
        long totalInvocations = 0;
        long totalSelf = 0;
        for (int i = 0; i < calls.size(); i++) {
            int methodId = stacks.topMethod(calls.stackIdAt(i));
            if (methodId < 0) {
                continue;
            }
            long invocations = calls.invocationsAt(i);
            long selfNanos = Math.max(0, self[i]);
            totalInvocations += invocations;
            totalSelf += selfNanos;

            String className = methods.className(methodId);
            Bucket bucket = byClass.computeIfAbsent(className, k -> new Bucket());
            bucket.invocations += invocations;
            bucket.selfNanos += selfNanos;
            bucket.methods.add(methodId);
            if (invocations > bucket.hottestInvocations) {
                bucket.hottestInvocations = invocations;
                bucket.hottestMethod = methods.methodName(methodId);
            }
        }

        long totalOverhead = (long) (totalInvocations * nanosPerCall);
        List<Advice> advice = new ArrayList<>();
        if (nanosPerCall > 0) {
            for (Map.Entry<String, Bucket> entry : byClass.entrySet()) {
                Bucket b = entry.getValue();
                long overhead = (long) (b.invocations * nanosPerCall);
                if (overhead < MIN_SAVING_NANOS) {
                    continue;
                }
                Advice candidate = new Advice(entry.getKey(), b.invocations, b.selfNanos, overhead,
                        b.methods.size(), b.hottestMethod);
                if (candidate.overheadShare() >= SHARE_THRESHOLD) {
                    advice.add(candidate);
                }
            }
            // Sort by estimated overhead savings descending, then className ascending for stability.
            advice.sort(Comparator.comparingLong(Advice::overheadNanos).reversed()
                    .thenComparing(Advice::className));
        }
        return new Result(nanosPerCall, totalInvocations, totalOverhead, totalSelf, advice);
    }

    private static final class Bucket {
        long invocations;
        long selfNanos;
        long hottestInvocations;
        String hottestMethod = "";
        final java.util.HashSet<Integer> methods = new java.util.HashSet<>();
    }
}
