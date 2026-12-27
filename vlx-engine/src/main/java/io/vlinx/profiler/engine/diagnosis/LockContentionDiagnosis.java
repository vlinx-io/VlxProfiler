package io.vlinx.profiler.engine.diagnosis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lock Contention diagnosis: identifies monitors that waste significant cumulative thread time.
 *
 * <h2>Contended Blocks Only, Never Voluntary Waits</h2>
 *
 * <p>Monitor events fall into two kinds: <b>blocked</b> events occur when a thread attempts to
 * enter a {@code synchronized} block held by another thread, whereas <b>waited</b> events occur
 * when a thread voluntarily calls {@code Object.wait()} to await notification. Idle worker or
 * consumer threads parked in {@code wait()} are normal by design; counting them would misreport
 * every producer-consumer queue as severe lock contention. Only blocked events are counted here.
 *
 * <h2>Criteria</h2>
 *
 * <p>A monitor is reported only when both conditions hold:
 *
 * <ol>
 *   <li>Cumulative blocked thread time reaches at least
 *       {@link DiagnosisOptions#lockMinBlockedShare()} (default 5%) of recording duration;
 *   <li>Blocked event count reaches at least {@link DiagnosisOptions#lockMinEvents()} (default 20).
 * </ol>
 *
 * <p><b>The blocked share can legitimately exceed 100%</b>: ten threads simultaneously blocked on
 * one monitor for one second lose ten thread-seconds of execution time within one wall-clock second.
 *
 * <h2>When Unavailable</h2>
 *
 * <p>If monitor events were recorded without blocked durations (all durations zero), the primary
 * criterion cannot be evaluated; the analyzer reports itself unavailable rather than ranking by
 * event count alone (a lock acquired 10,000 times with sub-microsecond waits is not a bottleneck).
 */
public final class LockContentionDiagnosis implements Diagnosis {

    public static final String ID = "lock-contention";

    /** Maximum contending/holding threads listed inline per conclusion. */
    private static final int TOP_THREADS = 3;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String title() {
        return "Lock Contention";
    }

    @Override
    public String summary() {
        return "Monitors blocking the most thread time, contending threads, and hottest call sites";
    }

    @Override
    public String unavailableReason(DiagnosisContext context) {
        if (context.locks().count() == 0) {
            return "No monitor events in this snapshot. Re-record with locks=true.";
        }
        if (!context.locks().hasDuration()) {
            return "Monitor events in this snapshot do not include blocked duration, so contended "
                    + "hotspots cannot be ranked reliably. Counting events alone would misreport "
                    + "frequently acquired short-hold locks as hotspots.";
        }
        if (context.durationNanos() <= 0) {
            return "Recording duration is unknown in this snapshot; cannot compute blocked time share.";
        }
        return "";
    }

    @Override
    public List<Conclusion> run(DiagnosisContext context) {
        DiagnosisContext.Locks locks = context.locks();
        DiagnosisOptions options = context.options();
        long duration = context.durationNanos();

        // Group per monitor identity when recorded, falling back to monitor class ID per event.
        // Presence of identity must be checked per event rather than globally via locks.hasIdentity():
        // a single snapshot can mix events with and without identity. Grouping all identity==0 events
        // under key 0 would merge unrelated classes into one fabricated hotspot named after whichever
        // class happened to appear first.
        Map<Long, Group> groups = new LinkedHashMap<>();
        for (int i = 0; i < locks.count(); i++) {
            if (!locks.isBlockedAt(i)) {
                continue;
            }
            long identity = locks.monitorIdentityAt(i);
            // Bitwise complement of classId produces negative keys, disjoint from positive address-derived identities.
            long key = identity != 0 ? identity : ~((long) locks.monitorClassIdAt(i));
            Group group = groups.computeIfAbsent(key, k -> new Group());
            group.add(locks, i);
        }

        List<Conclusion> out = new ArrayList<>();
        for (Group group : groups.values()) {
            double share = (double) group.blockedNanos / duration;
            if (share < options.lockMinBlockedShare() || group.count < options.lockMinEvents()) {
                continue;
            }
            out.add(build(context, group, share));
        }

        // Order by blocked time descending, breaking ties by title (which embeds lock identity/class)
        // for deterministic URL numbering across runs.
        out.sort(Comparator.comparingLong(Conclusion::impact).reversed()
                .thenComparing(Conclusion::title));
        if (out.size() > options.lockMaxConclusions()) {
            out = new ArrayList<>(out.subList(0, options.lockMaxConclusions()));
        }
        return out;
    }

    private Conclusion build(DiagnosisContext context, Group group, double share) {
        DiagnosisOptions options = context.options();
        boolean byIdentity = group.identity != 0;
        String lockName = context.className(group.classId)
                + (byIdentity ? "@" + Long.toHexString(group.identity) : " (all instances of class)");

        Confidence confidence;
        String reason;
        if (group.count >= options.highConfidenceSamples()) {
            confidence = Confidence.HIGH;
            reason = "Observed " + group.count + " blocked events, sufficient to cite cumulative blocked time directly.";
        } else if (group.count >= options.lockMinEvents() * 3L) {
            confidence = Confidence.MEDIUM;
            reason = "Observed " + group.count + " blocked events (directional; stabilizes above "
                    + options.highConfidenceSamples() + " events).";
        } else {
            confidence = Confidence.LOW;
            reason = "Observed only " + group.count + " blocked events, barely above the "
                    + options.lockMinEvents() + "-event floor; treat cumulative duration as directional only.";
        }

        String identityNote = byIdentity ? ""
                : " (Monitor identity was not recorded for these events, so all instances of this "
                + "class are aggregated into a single group.)";

        Conclusion.Builder builder = Conclusion.builder(ID)
                .title("Monitor " + lockName + " blocked " + Evidence.formatNanos(group.blockedNanos)
                        + " of thread time (" + Evidence.formatPercent(share) + " of recording duration)")
                .detail("Blocked " + group.threadCount() + " threads across " + group.count
                        + " events; longest single block was " + Evidence.formatNanos(group.maxNanos)
                        + "." + identityNote)
                .basis("Requires both: cumulative blocked thread time >= "
                        + Evidence.formatPercent(options.lockMinBlockedShare())
                        + " of recording duration (observed " + Evidence.formatPercent(share) + ") "
                        + "and blocked events >= " + options.lockMinEvents()
                        + " (observed " + group.count + "). "
                        + "Configurable via lock.minBlockedShare and lock.minEvents.")
                .confidence(confidence, reason)
                .impact(group.blockedNanos, Conclusion.ImpactUnit.NANOS,
                        "Sum of blocked durations on this monitor across all threads (can exceed wall-clock recording duration when multiple threads block concurrently).")
                .evidence("Monitor", lockName)
                .evidence("Blocked Events", group.count)
                .duration("Total Blocked Time", group.blockedNanos)
                .duration("Max Blocked Time", group.maxNanos)
                .duration("Mean Blocked Time", group.blockedNanos / Math.max(1, group.count))
                .percent("Share of Recording Duration", share)
                .verify("Inspect monitor statistics grouped by class/monitor in the Monitors view, "
                        + "or query /api/sessions/{id}/monitors/stats.");

        String threads = top(group.blockedByThread, context, group.blockedNanos);
        if (!threads.isEmpty()) {
            builder.evidence("Blocked Threads", threads);
        }
        String owners = top(group.heldByThread, context, group.blockedNanos);
        if (!owners.isEmpty()) {
            builder.evidence("Holding Threads", owners);
        }
        String hotStack = context.stackTop(group.hottestStack());
        if (!hotStack.isEmpty()) {
            builder.evidence("Hottest Call Site", hotStack);
        }
        return builder.build();
    }

    /** Formats the top threads by duration into a single summary line. */
    private static String top(Map<Integer, long[]> byThread, DiagnosisContext context, long total) {
        List<Map.Entry<Integer, long[]>> entries = new ArrayList<>(byThread.entrySet());
        // Break duration ties by thread ID for deterministic ordering
        entries.sort(Comparator.<Map.Entry<Integer, long[]>>comparingLong(e -> e.getValue()[0])
                .reversed().thenComparingInt(Map.Entry::getKey));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < entries.size() && i < TOP_THREADS; i++) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            long nanos = entries.get(i).getValue()[0];
            sb.append(context.threadName(entries.get(i).getKey()))
                    .append(' ').append(Evidence.formatNanos(nanos));
            if (total > 0) {
                sb.append(" (").append(Evidence.formatPercent((double) nanos / total)).append(')');
            }
        }
        if (entries.size() > TOP_THREADS) {
            sb.append("; +").append(entries.size() - TOP_THREADS).append(" more");
        }
        return sb.toString();
    }

    /** Aggregated contention statistics for a single monitor (or monitor class). */
    private static final class Group {
        int classId = -1;
        long identity;
        long count;
        long blockedNanos;
        long maxNanos;
        /** Thread ID -> cumulative blocked nanoseconds on this monitor. */
        final Map<Integer, long[]> blockedByThread = new LinkedHashMap<>();
        /** Owner thread ID -> cumulative nanoseconds other threads waited while this thread held the monitor. */
        final Map<Integer, long[]> heldByThread = new LinkedHashMap<>();
        /** Stack node ID -> cumulative blocked nanoseconds at this call site. */
        final Map<Integer, long[]> byStack = new LinkedHashMap<>();

        void add(DiagnosisContext.Locks locks, int i) {
            if (classId < 0) {
                classId = locks.monitorClassIdAt(i);
                identity = locks.monitorIdentityAt(i);
            }
            long nanos = locks.durationAt(i);
            count++;
            blockedNanos += nanos;
            maxNanos = Math.max(maxNanos, nanos);
            blockedByThread.computeIfAbsent(locks.threadIdAt(i), k -> new long[1])[0] += nanos;
            int owner = locks.ownerThreadIdAt(i);
            if (owner >= 0) {
                heldByThread.computeIfAbsent(owner, k -> new long[1])[0] += nanos;
            }
            int stack = locks.stackIdAt(i);
            if (stack >= 0) {
                byStack.computeIfAbsent(stack, k -> new long[1])[0] += nanos;
            }
        }

        /** Returns the stack node ID with the highest blocked time, or -1 if no stacks were recorded. */
        int hottestStack() {
            int best = -1;
            long bestNanos = -1;
            for (Map.Entry<Integer, long[]> e : byStack.entrySet()) {
                long nanos = e.getValue()[0];
                // Break ties by smaller stack node ID for determinism
                if (nanos > bestNanos || (nanos == bestNanos && e.getKey() < best)) {
                    bestNanos = nanos;
                    best = e.getKey();
                }
            }
            return best;
        }

        int threadCount() {
            return blockedByThread.size();
        }
    }
}
