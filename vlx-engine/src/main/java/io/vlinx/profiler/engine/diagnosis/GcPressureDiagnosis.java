package io.vlinx.profiler.engine.diagnosis;

import io.vlinx.profiler.snapshot.GcEventCursor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * GC Pressure diagnosis: evaluates whether garbage collection overhead, individual pause latency,
 * or repeated low-reclaim Full GCs exceed healthy thresholds.
 *
 * <h2>Three Distinct Criteria</h2>
 *
 * <p>Because throughput overhead, tail-latency pauses, and heap exhaustion require different
 * remedies, they are evaluated and reported separately rather than merged into a generic "GC issue":
 *
 * <ol>
 *   <li><b>High pause share</b>: cumulative GC pause time exceeds a target share of recording
 *       duration (a throughput issue).
 *   <li><b>Long individual pause</b>: a single stop-the-world pause exceeds the pause target (a
 *       tail-latency issue that cumulative GC time charts can obscure).
 *   <li><b>Repeated Full GCs / ineffective reclamation</b>: multiple Full GCs occur, and post-GC
 *       heap occupancy barely drops — indicating live-set exhaustion or a memory leak that GC flag
 *       tuning cannot fix.
 * </ol>
 *
 * <h2>Provenance of the Default Thresholds</h2>
 *
 * <ul>
 *   <li>Pause share 7.7% comes from HotSpot {@code GCTimeRatio} (application-to-GC time ratio),
 *       which defaults to 12 under G1 ({@code 1 / (1 + 12) ~= 7.7%}).
 *   <li>Single pause 200 ms comes from HotSpot {@code MaxGCPauseMillis}, which defaults to 200 ms
 *       under G1.
 * </ul>
 *
 * <p>Both defaults were verified on JDK 21 via {@code java -XX:+PrintFlagsFinal -version} and apply
 * specifically to G1 (Parallel GC defaults to {@code GCTimeRatio = 99} and unbounded
 * {@code MaxGCPauseMillis}), so collector names are included in the evidence.
 */
public final class GcPressureDiagnosis implements Diagnosis {

    public static final String ID = "gc-pressure";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String title() {
        return "GC Pressure";
    }

    @Override
    public String summary() {
        return "GC pause time share, long individual pauses, and repeated low-reclaim Full GCs";
    }

    @Override
    public String unavailableReason(DiagnosisContext context) {
        if (context.gcEvents().count() == 0) {
            // Never suggest adding gc=true: the native agent has no such option and rejects unknown
            // keys at startup. JVMTI GC callbacks are always enabled unconditionally in vlx_agent.cpp,
            // so zero events means no stop-the-world GC occurred during the recording window.
            return "No GC events in this snapshot. JVMTI GC callbacks are always enabled without "
                    + "extra flags, so zero events means no stop-the-world collection occurred "
                    + "during recording - either the recording was too short or allocation rate "
                    + "was low. Record over a longer window.";
        }
        if (context.durationNanos() <= 0) {
            return "Recording duration is unknown in this snapshot; cannot compute GC pause share.";
        }
        return "";
    }

    @Override
    public List<Conclusion> run(DiagnosisContext context) {
        Stats stats = Stats.of(context.gcEvents());
        DiagnosisOptions options = context.options();
        long duration = context.durationNanos();
        List<Conclusion> out = new ArrayList<>(3);

        double share = (double) stats.totalPauseNanos / duration;
        Confidence base = stats.count >= options.gcMinEvents() ? Confidence.MEDIUM : Confidence.LOW;
        String baseReason = stats.count >= options.gcMinEvents()
                ? "Observed " + stats.count + " GC events during this recording window, sufficient to estimate pause share."
                : "Only " + stats.count + " GC events occurred in this window (fewer than "
                        + options.gcMinEvents()
                        + "); pause share computed from a few collections has high variance, so treat the exact figure as directional only.";

        // ---- 1. Cumulative pause share ----
        if (share >= options.gcMaxPauseShare()) {
            out.add(Conclusion.builder(ID)
                    .title("GC pauses accounted for " + Evidence.formatPercent(share)
                            + " of recording duration, exceeding the "
                            + Evidence.formatPercent(options.gcMaxPauseShare()) + " target")
                    .detail("Recording lasted " + Evidence.formatNanos(duration) + ", of which "
                            + Evidence.formatNanos(stats.totalPauseNanos) + " was spent in "
                            + stats.count + " GC pauses. " + collectorNote(stats))
                    .basis("Threshold " + Evidence.formatPercent(options.gcMaxPauseShare())
                            + " is derived from HotSpot GCTimeRatio (application-to-GC time ratio): "
                            + "G1 defaults to 12, targeting GC time at or below 1/(1+12) ~= 7.7% "
                            + "(verified on JDK 21 via java -XX:+PrintFlagsFinal -version). "
                            + "Parallel GC defaults to 99 (1% target), where a lower threshold applies. "
                            + "Key: gc.maxPauseShare.")
                    .confidence(base, baseReason)
                    .impact(stats.totalPauseNanos, Conclusion.ImpactUnit.NANOS,
                            "Sum of all GC pause durations.")
                    .duration("Total Pause", stats.totalPauseNanos)
                    .duration("Recording Duration", duration)
                    .percent("Pause Share", share)
                    .evidence("GC Count", stats.count)
                    .evidence("Collectors", stats.collectorSummary())
                    .verify("Inspect individual pauses in the GC view, or query /api/sessions/{id}/gc.")
                    .build());
        }

        // ---- 2. Long individual pause ----
        if (stats.maxPauseNanos >= options.gcMaxSinglePauseNanos()) {
            long overCount = stats.pausesOver(options.gcMaxSinglePauseNanos());
            out.add(Conclusion.builder(ID)
                    .title("Longest single GC pause was " + Evidence.formatNanos(stats.maxPauseNanos)
                            + " (" + overCount + " pauses >= "
                            + Evidence.formatNanos(options.gcMaxSinglePauseNanos()) + ")")
                    .detail("All application threads pause during stop-the-world GC, stalling in-flight "
                            + "requests simultaneously. Even when overall GC share is low, occasional "
                            + "long pauses cause tail-latency spikes.")
                    .basis("Threshold " + Evidence.formatNanos(options.gcMaxSinglePauseNanos())
                            + " is derived from HotSpot MaxGCPauseMillis, G1's default 200 ms pause "
                            + "target (verified on JDK 21 via java -XX:+PrintFlagsFinal -version). "
                            + "Parallel GC leaves MaxGCPauseMillis unbounded by default; tune this "
                            + "threshold to your latency SLA. Key: gc.maxSinglePauseNanos.")
                    .confidence(Confidence.HIGH,
                            "Maximum pause duration is measured directly from individual GC events rather than estimated from sampling.")
                    .impact(stats.maxPauseNanos, Conclusion.ImpactUnit.NANOS,
                            "Duration of the single longest GC pause.")
                    .duration("Max Pause", stats.maxPauseNanos)
                    .evidence("Pauses Over Threshold", overCount)
                    .evidence("Max Pause Cause",
                            stats.maxPauseCause.isEmpty() ? "not recorded" : stats.maxPauseCause)
                    .evidence("Max Pause Collector",
                            stats.maxPauseCollector.isEmpty() ? "not recorded" : stats.maxPauseCollector)
                    .duration("Max Pause Offset", stats.maxPauseAtNanos)
                    .verify("Sort GC events by pause duration in the GC view to locate this event, "
                            + "or query /api/sessions/{id}/gc.")
                    .build());
        }

        // ---- 3. Repeated Full GCs and low reclamation ----
        if (stats.fullCount >= options.gcMinFullCount()) {
            double reclaimShare = stats.fullBeforeBytes > 0
                    ? (double) stats.fullReclaimedBytes / stats.fullBeforeBytes : -1;
            boolean stuck = reclaimShare >= 0 && reclaimShare < options.gcMinReclaimShare();
            String title = stuck
                    ? "Full GC occurred " + stats.fullCount + " times, reclaiming only "
                            + Evidence.formatPercent(reclaimShare)
                            + " of the heap on average (heap appears nearly exhausted)"
                    : "Full GC occurred " + stats.fullCount + " times";
            Conclusion.Builder builder = Conclusion.builder(ID)
                    .title(title)
                    .detail(stuck
                            ? "Full GCs stop all threads yet barely reduced heap occupancy, indicating "
                              + "that most objects on the heap remain reachable. GC flag tuning will not "
                              + "resolve this; inspect retained objects in Heap Walker."
                            : "Full GCs stop all threads. An isolated Full GC can happen during startup "
                              + "or explicit invocation, whereas repeated Full GCs warrant checking the trigger cause.")
                    .basis("Thresholds: Full GC count >= " + options.gcMinFullCount()
                            + " (key: gc.minFullCount) and ineffective reclamation when average "
                            + "reclaimed share is below "
                            + Evidence.formatPercent(options.gcMinReclaimShare())
                            + " (key: gc.minReclaimShare). Both are project-selected heuristics.")
                    .confidence(base, baseReason)
                    .impact(stats.fullPauseNanos, Conclusion.ImpactUnit.NANOS,
                            "Sum of pause durations across all Full GC events.")
                    .evidence("Full GC Count", stats.fullCount)
                    .duration("Total Full GC Pause", stats.fullPauseNanos)
                    .evidence("Most Frequent Cause", stats.topCause())
                    .verify("Filter for Full GC events in the GC view and inspect before/after heap sizes, "
                            + "or query /api/sessions/{id}/gc.");
            if (reclaimShare >= 0) {
                builder.evidence("Total Heap Before Full GCs", Evidence.formatBytes(stats.fullBeforeBytes))
                        .evidence("Total Reclaimed", Evidence.formatBytes(stats.fullReclaimedBytes))
                        .percent("Average Reclaim Share", reclaimShare);
            } else {
                builder.evidence("Average Reclaim Share",
                        "Heap occupancy before/after GC was not recorded in this snapshot");
            }
            out.add(builder.build());
        }

        return out;
    }

    private static String collectorNote(Stats stats) {
        if (stats.byCollector.isEmpty()) {
            return "Collector names were not recorded in this snapshot (JVMTI emits pause callbacks "
                    + "independently of Java-level GarbageCollectorMXBean notifications).";
        }
        return "Collectors: " + stats.collectorSummary() + ".";
    }

    /** Aggregated statistics scanned from {@link GcEventCursor}. */
    private static final class Stats {
        long count;
        long totalPauseNanos;
        long maxPauseNanos;
        long maxPauseAtNanos;
        String maxPauseCause = "";
        String maxPauseCollector = "";
        long fullCount;
        long fullPauseNanos;
        long fullBeforeBytes;
        long fullReclaimedBytes;
        final Map<String, long[]> byCollector = new LinkedHashMap<>();
        final Map<String, long[]> byCause = new LinkedHashMap<>();
        long[] pauses = new long[0];

        static Stats of(GcEventCursor gc) {
            Stats stats = new Stats();
            stats.pauses = new long[gc.count()];
            gc.reset();
            int i = 0;
            while (gc.next()) {
                long pause = gc.durationNanos();
                stats.pauses[i++] = pause;
                stats.count++;
                stats.totalPauseNanos += pause;
                if (pause > stats.maxPauseNanos) {
                    stats.maxPauseNanos = pause;
                    stats.maxPauseAtNanos = gc.timeNanos();
                    stats.maxPauseCause = gc.cause();
                    stats.maxPauseCollector = gc.collectorName();
                }
                String collector = gc.collectorName();
                if (!collector.isEmpty()) {
                    stats.byCollector.computeIfAbsent(collector, k -> new long[2])[0]++;
                    stats.byCollector.get(collector)[1] += pause;
                }
                String cause = gc.cause();
                if (!cause.isEmpty()) {
                    stats.byCause.computeIfAbsent(cause, k -> new long[1])[0]++;
                }
                if (gc.isFullGc()) {
                    stats.fullCount++;
                    stats.fullPauseNanos += pause;
                    // Zero when before/after heap sizes were not recorded
                    stats.fullBeforeBytes += Math.max(0, gc.heapUsedBefore());
                    stats.fullReclaimedBytes += Math.max(0, gc.reclaimedBytes());
                }
            }
            gc.reset();
            return stats;
        }

        long pausesOver(long threshold) {
            long n = 0;
            for (long pause : pauses) {
                if (pause >= threshold) {
                    n++;
                }
            }
            return n;
        }

        String collectorSummary() {
            if (byCollector.isEmpty()) {
                return "not recorded";
            }
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, long[]> e : byCollector.entrySet()) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(e.getKey()).append(" (").append(e.getValue()[0]).append(')');
            }
            return sb.toString();
        }

        String topCause() {
            String best = "";
            long bestCount = -1;
            for (Map.Entry<String, long[]> e : byCause.entrySet()) {
                long n = e.getValue()[0];
                // Break ties lexicographically for deterministic output
                if (n > bestCount || (n == bestCount && e.getKey().compareTo(best) < 0)) {
                    bestCount = n;
                    best = e.getKey();
                }
            }
            return best.isEmpty() ? "not recorded" : best + " (" + bestCount + ")";
        }
    }
}
