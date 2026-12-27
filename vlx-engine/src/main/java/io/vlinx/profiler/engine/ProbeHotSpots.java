package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.ProbeEventCursor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Aggregates probe events into Hot Spots grouped by normalized payload (e.g. SQL template or HTTP
 * route), tracking execution count, total/min/max duration, exception count, and the slowest sample
 * event ID.
 *
 * <p>Provides two entry points differing only in grouping key:
 * <ul>
 *   <li>{@link #byPayloadIndex}: groups by string-pool index for fast single-snapshot queries
 *       (strings are deduplicated when writing a snapshot).</li>
 *   <li>{@link #byPayloadText}: groups by payload text for cross-snapshot comparisons where
 *       string-pool indices differ between snapshots.</li>
 * </ul>
 */
public final class ProbeHotSpots {

    private ProbeHotSpots() {
    }

    /** Sort order for aggregated probe groups. */
    public enum Sort {
        /** Total duration descending (default). */
        TOTAL,
        /** Execution count descending. */
        COUNT,
        /** Maximum single-call duration descending. */
        MAX,
        /** Average duration descending. */
        AVG;

        /** Parses a sort key, defaulting unrecognized values to {@link #TOTAL}. */
        public static Sort parse(String text) {
            if ("count".equals(text)) {
                return COUNT;
            }
            if ("max".equals(text)) {
                return MAX;
            }
            if ("avg".equals(text)) {
                return AVG;
            }
            return TOTAL;
        }
    }

    /**
     * Aggregated statistics for a single normalized probe payload.
     *
     * @param payload       normalized payload string identifying this group
     * @param probeId       probe ID of the first event in this group
     * @param payloadIdx    snapshot-local string-pool index (used to look up sample text metadata)
     * @param minNanos      fastest single execution in nanoseconds
     * @param sampleEventId event index of the slowest execution in this group for stack inspection
     */
    public record Group(String payload, int probeId, int payloadIdx,
                        long count, long totalNanos, long minNanos, long maxNanos,
                        long threwCount, int sampleEventId) {

        public long avgNanos() {
            return totalNanos / Math.max(1, count);
        }
    }

    /**
     * Sorted, untruncated probe hot spot result so callers can report total matching group count
     * before applying pagination limits.
     *
     * @param totalNanos sum of durations across all matching events (percentage denominator)
     */
    public record Result(List<Group> groups, long totalNanos) {
    }

    /**
     * Groups matching probe events by string-pool index for single-snapshot queries.
     *
     * @param probe probe ID filter, or {@code -1} for all probes
     * @param split exact split context filter, or {@code ""} for all splits
     */
    public static Result byPayloadIndex(ProbeEventCursor events, int probe, String split,
                                        Sort sort) {
        return group(events, probe, split, sort, false);
    }

    /**
     * Groups matching probe events by payload text for cross-snapshot comparisons.
     *
     * @param probe snapshot-local probe ID filter, or {@code -1} for all probes
     * @param split exact split context filter, or {@code ""} for all splits
     */
    public static Result byPayloadText(ProbeEventCursor events, int probe, String split,
                                       Sort sort) {
        return group(events, probe, split, sort, true);
    }

    private static Result group(ProbeEventCursor events, int probe, String split, Sort sort,
                                boolean byText) {
        Map<Object, Builder> groups = new HashMap<>();
        boolean filterSplit = !split.isEmpty();
        long grandTotal = 0;
        int n = events.count();
        for (int i = 0; i < n; i++) {
            if (probe >= 0 && events.probeIdAt(i) != probe) {
                continue;
            }
            if (filterSplit && !split.equals(events.splitAt(i))) {
                continue;
            }
            final int index = i;
            Object key = byText ? events.payloadAt(i) : Integer.valueOf(events.payloadIdxAt(i));
            Builder g = groups.computeIfAbsent(key, k -> new Builder(events.payloadAt(index),
                    events.probeIdAt(index), events.payloadIdxAt(index)));
            long duration = events.durationAt(i);
            g.count++;
            g.totalNanos += duration;
            g.maxNanos = Math.max(g.maxNanos, duration);
            if (g.minNanos < 0 || duration < g.minNanos) {
                g.minNanos = duration;
            }
            if (events.threwAt(i)) {
                g.threwCount++;
            }
            if (g.sampleEventId < 0 || duration > g.sampleNanos) {
                // Retain the first-seen slowest event as the representative stack sample.
                g.sampleEventId = i;
                g.sampleNanos = duration;
            }
            grandTotal += duration;
        }

        List<Group> list = new ArrayList<>(groups.size());
        for (Builder g : groups.values()) {
            list.add(g.freeze());
        }
        list.sort(comparatorOf(sort));
        return new Result(list, grandTotal);
    }

    private static Comparator<Group> comparatorOf(Sort sort) {
        return switch (sort) {
            case COUNT -> (a, b) -> Long.compare(b.count(), a.count());
            case MAX -> (a, b) -> Long.compare(b.maxNanos(), a.maxNanos());
            case AVG -> (a, b) -> Long.compare(b.avgNanos(), a.avgNanos());
            case TOTAL -> (a, b) -> Long.compare(b.totalNanos(), a.totalNanos());
        };
    }

    private static final class Builder {
        final String payload;
        final int probeId;
        final int payloadIdx;
        long count;
        long totalNanos;
        long minNanos = -1;
        long maxNanos;
        long threwCount;
        int sampleEventId = -1;
        long sampleNanos;

        Builder(String payload, int probeId, int payloadIdx) {
            this.payload = payload;
            this.probeId = probeId;
            this.payloadIdx = payloadIdx;
        }

        Group freeze() {
            return new Group(payload, probeId, payloadIdx, count, totalNanos, minNanos, maxNanos,
                    threwCount, sampleEventId);
        }
    }
}
