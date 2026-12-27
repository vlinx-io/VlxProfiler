package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.SnapshotComparator.Presence;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compares probe hot spots and two-level probe call trees across two snapshots to pinpoint database
 * or I/O regressions.
 *
 * <p>Separates execution count deltas from per-call latency deltas so N+1 query regressions (same
 * per-call latency, higher count) are clearly distinguished from query-plan regressions (same
 * count, slower per-call latency).
 *
 * <p>Groups are matched by exact payload text because string-pool indices are snapshot-local.
 * {@link SnapshotComparator#normalizeLabel} is intentionally <b>not</b> applied to probe payloads
 * because SQL templates do not contain JVM lambda addresses and hex literals such as
 * {@code where hash = 0xabc} must remain intact.
 *
 * <p>Payloads appearing in only one snapshot are preserved with zeros on the missing side and
 * tagged via {@link SnapshotComparator.Presence}.
 */
public final class ProbeComparator {

    private ProbeComparator() {
    }

    /**
     * Delta for a single probe payload group across two snapshots.
     *
     * @param probeName human-readable probe name resolved from snapshot metadata (probe IDs are snapshot-local)
     */
    public record GroupDelta(String payload, String probeName, Presence presence,
                             long countBefore, long countAfter,
                             long totalBefore, long totalAfter,
                             long maxBefore, long maxAfter) {

        public long countDelta() {
            return countAfter - countBefore;
        }

        public long totalDelta() {
            return totalAfter - totalBefore;
        }

        public long avgBefore() {
            return totalBefore / Math.max(1, countBefore);
        }

        public long avgAfter() {
            return totalAfter / Math.max(1, countAfter);
        }

        /** Per-call average duration delta, distinguishing slow queries from N+1 call inflation. */
        public long avgDelta() {
            return avgAfter() - avgBefore();
        }
    }

    /**
     * Delta for a node in a two-level {@link ProbeCallTree}, with {@code children} sorted by
     * {@code |totalDelta()|} descending.
     *
     * @param nestedCountBefore nested probe calls under this split in the baseline ({@code 0} on child nodes)
     */
    public record NodeDelta(String label, Presence presence,
                            long countBefore, long countAfter,
                            long totalBefore, long totalAfter,
                            long nestedCountBefore, long nestedCountAfter,
                            long nestedNanosBefore, long nestedNanosAfter,
                            List<NodeDelta> children) {

        public long countDelta() {
            return countAfter - countBefore;
        }

        public long totalDelta() {
            return totalAfter - totalBefore;
        }

        public long nestedCountDelta() {
            return nestedCountAfter - nestedCountBefore;
        }

        public long nestedNanosDelta() {
            return nestedNanosAfter - nestedNanosBefore;
        }
    }

    // ---------------- Probe Hot Spots ----------------

    /** Compares probe hot spot groups without probe display names. */
    public static List<GroupDelta> compareHotSpots(List<ProbeHotSpots.Group> before,
                                                   List<ProbeHotSpots.Group> after) {
        return compareHotSpots(before, after, Map.of(), Map.of());
    }

    /**
     * Compares two probe hot spot lists sorted by {@code |totalDelta()|} descending.
     *
     * @param namesBefore payload-to-probe-name map for the baseline snapshot
     * @param namesAfter  payload-to-probe-name map for the comparison snapshot
     */
    public static List<GroupDelta> compareHotSpots(List<ProbeHotSpots.Group> before,
                                                   List<ProbeHotSpots.Group> after,
                                                   Map<String, String> namesBefore,
                                                   Map<String, String> namesAfter) {
        Map<String, Sum> beforeMap = sumByPayload(before);
        Map<String, Sum> afterMap = sumByPayload(after);

        List<GroupDelta> deltas = new ArrayList<>(beforeMap.size() + afterMap.size());
        for (Map.Entry<String, Sum> e : beforeMap.entrySet()) {
            String payload = e.getKey();
            Sum a = e.getValue();
            Sum b = afterMap.get(payload);
            deltas.add(new GroupDelta(payload, pickName(payload, namesBefore, namesAfter),
                    Presence.of(true, b != null),
                    a.count, b == null ? 0 : b.count,
                    a.totalNanos, b == null ? 0 : b.totalNanos,
                    a.maxNanos, b == null ? 0 : b.maxNanos));
        }
        for (Map.Entry<String, Sum> e : afterMap.entrySet()) {
            String payload = e.getKey();
            if (beforeMap.containsKey(payload)) {
                continue;
            }
            Sum b = e.getValue();
            deltas.add(new GroupDelta(payload, pickName(payload, namesAfter, namesBefore),
                    Presence.AFTER_ONLY, 0, b.count, 0, b.totalNanos, 0, b.maxNanos));
        }
        deltas.sort(Comparator.comparingLong((GroupDelta d) -> Math.abs(d.totalDelta())).reversed()
                .thenComparing(GroupDelta::payload));
        return deltas;
    }

    /** Sums groups by payload text so duplicate string-pool entries merge cleanly. */
    private static Map<String, Sum> sumByPayload(List<ProbeHotSpots.Group> groups) {
        Map<String, Sum> out = new LinkedHashMap<>();
        for (ProbeHotSpots.Group g : groups) {
            out.computeIfAbsent(g.payload(), k -> new Sum()).add(g);
        }
        return out;
    }

    private static String pickName(String payload, Map<String, String> first,
                                   Map<String, String> second) {
        String name = first.get(payload);
        if (name != null && !name.isEmpty()) {
            return name;
        }
        name = second.get(payload);
        return name == null ? "" : name;
    }

    private static final class Sum {
        long count;
        long totalNanos;
        long maxNanos;

        void add(ProbeHotSpots.Group g) {
            count += g.count();
            totalNanos += g.totalNanos();
            maxNanos = Math.max(maxNanos, g.maxNanos());
        }
    }

    // ---------------- Two-Level Probe Tree ----------------

    /**
     * Compares two {@link ProbeCallTree.Tree} instances and returns a synthetic root wrapping the
     * merged split deltas.
     *
     * <p>Matches level-by-level: split endpoints at the top level and SQL payloads within each
     * split, keeping identical queries under different endpoints isolated.
     *
     * @param minNanos prunes branches whose weight ({@code max(totalNanos, nestedNanos)}) is below
     *                 {@code minNanos} in both snapshots ({@code 0} disables pruning)
     */
    public static NodeDelta compareTrees(ProbeCallTree.Tree before, ProbeCallTree.Tree after,
                                         long minNanos) {
        Map<String, Pair> merged = new LinkedHashMap<>();
        for (ProbeCallTree.Node node : before.roots()) {
            merged.computeIfAbsent(node.label(), Pair::new).before = node;
        }
        for (ProbeCallTree.Node node : after.roots()) {
            merged.computeIfAbsent(node.label(), Pair::new).after = node;
        }

        List<NodeDelta> roots = new ArrayList<>(merged.size());
        long totalBefore = 0;
        long totalAfter = 0;
        for (Pair pair : merged.values()) {
            if (weightOf(pair.before) < minNanos && weightOf(pair.after) < minNanos) {
                continue;
            }
            roots.add(toDelta(pair, minNanos));
            totalBefore += totalOf(pair.before);
            totalAfter += totalOf(pair.after);
        }
        sortByDelta(roots);
        return new NodeDelta("(all)", Presence.BOTH, 0, 0, totalBefore, totalAfter,
                0, 0, 0, 0, List.copyOf(roots));
    }

    private static NodeDelta toDelta(Pair pair, long minNanos) {
        Map<String, Pair> merged = new LinkedHashMap<>();
        if (pair.before != null) {
            for (ProbeCallTree.Node child : pair.before.children()) {
                merged.computeIfAbsent(child.label(), Pair::new).before = child;
            }
        }
        if (pair.after != null) {
            for (ProbeCallTree.Node child : pair.after.children()) {
                merged.computeIfAbsent(child.label(), Pair::new).after = child;
            }
        }
        List<NodeDelta> children = new ArrayList<>(merged.size());
        for (Pair child : merged.values()) {
            if (weightOf(child.before) < minNanos && weightOf(child.after) < minNanos) {
                continue;
            }
            children.add(leafOf(child));
        }
        sortByDelta(children);
        return new NodeDelta(pair.label, Presence.of(pair.before != null, pair.after != null),
                countOf(pair.before), countOf(pair.after),
                totalOf(pair.before), totalOf(pair.after),
                nestedCountOf(pair.before), nestedCountOf(pair.after),
                nestedNanosOf(pair.before), nestedNanosOf(pair.after),
                List.copyOf(children));
    }

    private static NodeDelta leafOf(Pair pair) {
        return new NodeDelta(pair.label, Presence.of(pair.before != null, pair.after != null),
                countOf(pair.before), countOf(pair.after),
                totalOf(pair.before), totalOf(pair.after),
                0, 0, 0, 0, List.of());
    }

    private static void sortByDelta(List<NodeDelta> nodes) {
        nodes.sort(Comparator.comparingLong((NodeDelta d) -> Math.abs(d.totalDelta())).reversed()
                .thenComparing(NodeDelta::label));
    }

    /** Pruning weight uses {@code max(totalNanos, nestedNanos)} so async endpoints with heavy nested SQL survive. */
    private static long weightOf(ProbeCallTree.Node node) {
        return node == null ? 0 : Math.max(node.totalNanos(), node.nestedNanos());
    }

    private static long totalOf(ProbeCallTree.Node node) {
        return node == null ? 0 : node.totalNanos();
    }

    private static long countOf(ProbeCallTree.Node node) {
        return node == null ? 0 : node.count();
    }

    private static long nestedCountOf(ProbeCallTree.Node node) {
        return node == null ? 0 : node.nestedCount();
    }

    private static long nestedNanosOf(ProbeCallTree.Node node) {
        return node == null ? 0 : node.nestedNanos();
    }

    private static final class Pair {
        final String label;
        ProbeCallTree.Node before;
        ProbeCallTree.Node after;

        Pair(String label) {
            this.label = label;
        }
    }

    // ---------------- Plain-Text Report ----------------

    /** Formats a plain-text summary of the top {@code limit} probe group deltas. */
    public static String reportHotSpots(List<GroupDelta> deltas, int limit) {
        StringBuilder sb = new StringBuilder("Probe group duration deltas (sorted by total duration delta):\n");
        int count = Math.min(limit, deltas.size());
        for (int i = 0; i < count; i++) {
            GroupDelta d = deltas.get(i);
            sb.append(String.format("  %-50s count %+,d, total %+,d ns", d.payload(),
                    d.countDelta(), d.totalDelta()));
            if (d.presence() == Presence.AFTER_ONLY) {
                sb.append(" (new)");
            } else if (d.presence() == Presence.BEFORE_ONLY) {
                sb.append(" (gone)");
            }
            sb.append('\n');
        }
        return sb.toString();
    }
}
