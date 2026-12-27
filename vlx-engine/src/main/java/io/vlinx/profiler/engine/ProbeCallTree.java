package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.ProbeEventCursor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

/**
 * Two-level probe call tree: outer split contexts (e.g. HTTP endpoints) at the top level and
 * nested probe payloads (e.g. JDBC SQL templates) executed within each split underneath.
 *
 * <p>When a splitting probe (such as HTTP) is active, downstream probe events recorded during a
 * request carry that request's split context, isolating shared queries by endpoint:
 *
 * <pre>
 *   GET /reports/top            2 requests, 100 ms total
 *     select count(*) ...       2 calls, 80 ms total
 *     select name from users    2 calls, 2 ms total
 *   (outside any endpoint)
 *     select count(*) ...       1 call, 7 ms total
 * </pre>
 *
 * <p><b>Top-level duration measures the outer request itself, not the sum of its nested calls.</b>
 * A request also spends time in serialization, template rendering, or lock contention; the sum of
 * nested probe durations is tracked separately in {@link Node#nestedNanos()} so users can tell
 * whether a slow endpoint is database-bound or application-bound.
 *
 * <p>Events recorded outside any split context (schema setup, scheduled jobs, or orphan splits)
 * are grouped under {@link #OUTSIDE} as the final root node so totals reconcile with raw event
 * counts.
 */
public final class ProbeCallTree {

    /** Label for the fallback root grouping events not attributed to any split context. */
    public static final String OUTSIDE = "(outside any endpoint)";

    private ProbeCallTree() {
    }

    /**
     * A node in the two-level probe tree.
     *
     * @param label       split endpoint name at the root level, or probe payload at the child level
     * @param probeId     probe ID that recorded this group, or {@code -1} for {@link #OUTSIDE}
     * @param count       request count at the split level, or execution count at the child level
     * @param totalNanos  self request duration at the split level (not the sum of children)
     * @param nestedCount total nested probe events under this split ({@code 0} on child nodes)
     * @param nestedNanos sum of nested probe durations under this split ({@code 0} on child nodes)
     * @param children    child payload nodes sorted by {@code totalNanos} descending
     */
    public record Node(String label, int probeId,
                       long count, long totalNanos, long maxNanos, long threwCount,
                       long nestedCount, long nestedNanos,
                       List<Node> children) {

        public long avgNanos() {
            return totalNanos / Math.max(1, count);
        }
    }

    /**
     * Complete two-level probe tree.
     *
     * @param splits    one node per split endpoint (unsorted so callers can choose sort metric)
     * @param outside   fallback node for events outside any split, or {@code null} if empty
     * @param hasSplits whether the snapshot recorded any split context information
     */
    public record Tree(List<Node> splits, Node outside, boolean hasSplits) {

        /** Returns root nodes for tree rendering: split endpoints followed by {@code outside} if non-null. */
        public List<Node> roots() {
            if (outside == null) {
                return splits;
            }
            List<Node> all = new ArrayList<>(splits.size() + 1);
            all.addAll(splits);
            all.add(outside);
            return all;
        }
    }

    /**
     * Builds the two-level probe tree in two passes: pass 1 aggregates splitting-probe events into
     * top-level endpoint nodes, and pass 2 attaches non-splitting events to their recorded split
     * (or {@link #OUTSIDE} when unattributed).
     *
     * <p>Two passes are required because nested events finish and flush to the snapshot before
     * their enclosing outer request completes.
     *
     * @param splitProbe predicate identifying splitting probe IDs (from snapshot {@code probe.<id>.split} metadata)
     */
    public static Tree build(ProbeEventCursor events, IntPredicate splitProbe) {
        int n = events.count();

        // Pass 1: top-level split endpoints
        Map<String, Builder> byName = new HashMap<>();
        for (int i = 0; i < n; i++) {
            if (!splitProbe.test(events.probeIdAt(i))) {
                continue;
            }
            final int index = i;
            Builder split = byName.computeIfAbsent(events.payloadAt(i),
                    k -> new Builder(k, events.probeIdAt(index)));
            split.add(events.durationAt(i), events.threwAt(i));
        }

        // Pass 2: nested probe events (e.g. JDBC queries) grouped under each split
        Builder outside = new Builder(OUTSIDE, -1);
        for (int i = 0; i < n; i++) {
            if (splitProbe.test(events.probeIdAt(i))) {
                continue;
            }
            String name = events.splitAt(i);
            Builder split = name.isEmpty() ? null : byName.get(name);
            if (split == null) {
                split = outside;
            }
            split.addNested(events.payloadAt(i), events.probeIdAt(i), events.durationAt(i),
                    events.threwAt(i));
        }

        List<Node> splits = new ArrayList<>(byName.size());
        for (Builder split : byName.values()) {
            splits.add(split.freeze());
        }
        return new Tree(splits, outside.nestedCount > 0 ? outside.freeze() : null,
                events.hasSplits());
    }

    /** Mutable accumulator for a split or child payload node. */
    private static final class Builder {
        final String label;
        final int probeId;
        long count;
        long totalNanos;
        long maxNanos;
        long threwCount;
        long nestedCount;
        long nestedNanos;
        final Map<String, Builder> children = new HashMap<>();

        Builder(String label, int probeId) {
            this.label = label;
            this.probeId = probeId;
        }

        void add(long duration, boolean threw) {
            count++;
            totalNanos += duration;
            maxNanos = Math.max(maxNanos, duration);
            if (threw) {
                threwCount++;
            }
        }

        void addNested(String payload, int probeId, long duration, boolean threw) {
            nestedCount++;
            nestedNanos += duration;
            children.computeIfAbsent(payload, k -> new Builder(k, probeId))
                    .add(duration, threw);
        }

        Node freeze() {
            List<Node> kids = new ArrayList<>(children.size());
            for (Builder child : children.values()) {
                kids.add(child.freeze());
            }
            kids.sort(Comparator.comparingLong((Node c) -> -c.totalNanos())
                    .thenComparing(Node::label));
            return new Node(label, probeId, count, totalNanos, maxNanos, threwCount,
                    nestedCount, nestedNanos, List.copyOf(kids));
        }
    }
}
