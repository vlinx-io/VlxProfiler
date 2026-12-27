package io.vlinx.profiler.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cross-snapshot comparator for heap Class Histograms, CPU Hot Spots, and CPU Call Trees.
 *
 * <p>Because object IDs and method IDs are local to each snapshot, comparisons align entries by
 * normalized display name: classes by class name, hot spots by method label, and call tree nodes
 * by sibling label at each level.
 *
 * <p>All labels pass through {@link #normalizeLabel(String)} prior to matching to strip
 * run-specific JVM lambda hidden-class addresses (such as {@code $$Lambda.0x0000007001000a08}),
 * ensuring call subtrees rooted beneath lambdas and class histogram lambda entries align cleanly
 * across JVM restarts.
 */
public final class SnapshotComparator {

    private SnapshotComparator() {
    }

    /**
     * Indicates whether a comparison entry appeared in both snapshots or only one side,
     * distinguishing an absent call path from a call path with zero recorded duration.
     */
    public enum Presence {
        /** Present in both baseline and comparison snapshots. */
        BOTH,
        /** Present only in the baseline snapshot. */
        BEFORE_ONLY,
        /** Present only in the comparison snapshot. */
        AFTER_ONLY;

        public static Presence of(boolean inBefore, boolean inAfter) {
            if (inBefore && inAfter) {
                return BOTH;
            }
            return inBefore ? BEFORE_ONLY : AFTER_ONLY;
        }
    }

    /**
     * Class occupancy delta between two heap snapshots (missing side defaults to 0).
     */
    public record ClassDelta(String className,
                             long instancesBefore, long instancesAfter,
                             long shallowBefore, long shallowAfter,
                             long retainedBefore, long retainedAfter) {

        public long instanceDelta() {
            return instancesAfter - instancesBefore;
        }

        public long shallowDelta() {
            return shallowAfter - shallowBefore;
        }

        public long retainedDelta() {
            return retainedAfter - retainedBefore;
        }

        /** Returns {@code true} if the class had zero instances in the baseline and {@code > 0} after. */
        public boolean isNew() {
            return instancesBefore == 0 && instancesAfter > 0;
        }

        public boolean isGone() {
            return instancesBefore > 0 && instancesAfter == 0;
        }
    }

    /**
     * Method timing delta between two Hot Spots lists.
     *
     * @param presence whether the method appeared in both lists or only one (callers should pass
     *                 untruncated or generously sized lists to avoid truncation artifacts)
     */
    public record HotSpotDelta(String label, String signature, String className,
                               Presence presence,
                               long selfBefore, long selfAfter,
                               long totalBefore, long totalAfter,
                               long countBefore, long countAfter) {

        public long selfDelta() {
            return selfAfter - selfBefore;
        }

        public long totalDelta() {
            return totalAfter - totalBefore;
        }

        public long countDelta() {
            return countAfter - countBefore;
        }
    }

    /**
     * Call tree node timing delta between two snapshots, with {@code children} sorted by
     * {@code |totalDelta()|} descending.
     */
    public record TreeDelta(String label,
                            Presence presence,
                            long selfBefore, long selfAfter,
                            long totalBefore, long totalAfter,
                            long countBefore, long countAfter,
                            List<TreeDelta> children) {

        public long selfDelta() {
            return selfAfter - selfBefore;
        }

        public long totalDelta() {
            return totalAfter - totalBefore;
        }

        public long countDelta() {
            return countAfter - countBefore;
        }
    }

    // ---------------- Class Histogram ----------------

    /**
     * Compares two {@link ClassHistogram} instances, sorted by {@code |shallowDelta()|} descending.
     *
     * <p>Sorts by shallow size delta rather than retained size sum because shallow sizes partition
     * the heap additively without nested-object double-counting.
     */
    public static List<ClassDelta> compareHistograms(ClassHistogram before, ClassHistogram after) {
        return compareClassEntries(before.entries(), after.entries());
    }

    /** Compares two pre-extracted lists of {@link ClassHistogram.Entry} rows. */
    public static List<ClassDelta> compareClassEntries(List<ClassHistogram.Entry> before,
                                                       List<ClassHistogram.Entry> after) {
        Map<String, long[]> beforeMap = sumByClass(before);
        Map<String, long[]> afterMap = sumByClass(after);

        List<ClassDelta> deltas = new ArrayList<>();
        for (Map.Entry<String, long[]> entry : beforeMap.entrySet()) {
            deltas.add(toDelta(entry.getKey(), entry.getValue(), afterMap.get(entry.getKey())));
        }
        for (Map.Entry<String, long[]> entry : afterMap.entrySet()) {
            if (!beforeMap.containsKey(entry.getKey())) {
                deltas.add(toDelta(entry.getKey(), null, entry.getValue()));
            }
        }
        deltas.sort(Comparator.comparingLong((ClassDelta d) -> Math.abs(d.shallowDelta())).reversed());
        return deltas;
    }

    /** Aggregates instance counts, shallow sizes, and retained sums by normalized class name. */
    private static Map<String, long[]> sumByClass(List<ClassHistogram.Entry> entries) {
        Map<String, long[]> out = new LinkedHashMap<>();
        for (ClassHistogram.Entry e : entries) {
            long[] sum = out.computeIfAbsent(normalizeLabel(e.className()), k -> new long[3]);
            sum[0] += e.instanceCount();
            sum[1] += e.shallowSize();
            sum[2] += e.retainedSizeSum();
        }
        return out;
    }

    private static ClassDelta toDelta(String className, long[] before, long[] after) {
        return new ClassDelta(className,
                before == null ? 0 : before[0],
                after == null ? 0 : after[0],
                before == null ? 0 : before[1],
                after == null ? 0 : after[1],
                before == null ? 0 : before[2],
                after == null ? 0 : after[2]);
    }

    // ---------------- Label Normalization ----------------

    /**
     * Strips run-dependent JVM lambda hidden-class suffixes so labels align across JVM restarts.
     *
     * <p>Removes {@code .0x<hex>} / {@code /0x<hex>} segments (e.g.
     * {@code DemoApp$$Lambda.0x0000007001000a08.run()} -&gt; {@code DemoApp$$Lambda.run()}) as well
     * as legacy numeric suffixes ({@code $$Lambda$14} -&gt; {@code $$Lambda}). Multiple lambdas
     * defined in the same enclosing class merge additively at the same call-tree level.
     */
    public static String normalizeLabel(String label) {
        if (label == null || label.indexOf("0x") < 0 && label.indexOf("$$Lambda$") < 0) {
            return label;
        }
        StringBuilder sb = null;
        int i = 0;
        int n = label.length();
        int copied = 0;
        while (i < n) {
            int cut = -1;
            int end = -1;
            char c = label.charAt(i);
            if ((c == '.' || c == '/') && i + 2 < n
                    && label.charAt(i + 1) == '0' && label.charAt(i + 2) == 'x') {
                int j = i + 3;
                while (j < n && isHex(label.charAt(j))) {
                    j++;
                }
                if (j > i + 3) {
                    cut = i;
                    end = j;
                }
            } else if (c == '$' && label.startsWith("$$Lambda$", i)) {
                int j = i + "$$Lambda$".length();
                while (j < n && Character.isDigit(label.charAt(j))) {
                    j++;
                }
                if (j > i + "$$Lambda$".length()) {
                    cut = i + "$$Lambda".length();
                    end = j;
                }
            }
            if (cut < 0) {
                i++;
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(n);
            }
            sb.append(label, copied, cut);
            copied = end;
            i = end;
        }
        if (sb == null) {
            return label;
        }
        sb.append(label, copied, n);
        return sb.toString();
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    // ---------------- Hot Spots ----------------

    /** Compares two Hot Spots lists sorted by {@code |selfDelta()|} descending. */
    public static List<HotSpotDelta> compareHotSpots(List<HotSpot> before, List<HotSpot> after) {
        return compareHotSpots(before, after, Map.of(), Map.of(), Map.of(), Map.of());
    }

    /**
     * Compares two Hot Spots lists while attaching display signatures and class names.
     *
     * @param sigBefore baseline map from normalized label to method signature
     * @param clsBefore baseline map from normalized label to class name
     */
    public static List<HotSpotDelta> compareHotSpots(List<HotSpot> before, List<HotSpot> after,
                                                     Map<String, String> sigBefore,
                                                     Map<String, String> clsBefore,
                                                     Map<String, String> sigAfter,
                                                     Map<String, String> clsAfter) {
        Map<String, HotSpot> beforeMap = new LinkedHashMap<>();
        for (HotSpot h : before) {
            beforeMap.merge(normalizeLabel(h.label()), h, SnapshotComparator::sumHotSpots);
        }
        Map<String, HotSpot> afterMap = new LinkedHashMap<>();
        for (HotSpot h : after) {
            afterMap.merge(normalizeLabel(h.label()), h, SnapshotComparator::sumHotSpots);
        }

        List<HotSpotDelta> deltas = new ArrayList<>(beforeMap.size() + afterMap.size());
        for (Map.Entry<String, HotSpot> e : beforeMap.entrySet()) {
            String label = e.getKey();
            HotSpot a = e.getValue();
            HotSpot b = afterMap.get(label);
            String sig = pick(sigBefore.get(label), sigAfter.get(label));
            String cls = pick(clsBefore.get(label), clsAfter.get(label));
            deltas.add(new HotSpotDelta(label, sig, cls, Presence.of(true, b != null),
                    a.selfTime(), b == null ? 0 : b.selfTime(),
                    a.totalTime(), b == null ? 0 : b.totalTime(),
                    a.sampleCount(), b == null ? 0 : b.sampleCount()));
        }
        for (Map.Entry<String, HotSpot> e : afterMap.entrySet()) {
            String label = e.getKey();
            if (beforeMap.containsKey(label)) {
                continue;
            }
            HotSpot b = e.getValue();
            String sig = pick(sigAfter.get(label), sigBefore.get(label));
            String cls = pick(clsAfter.get(label), clsBefore.get(label));
            deltas.add(new HotSpotDelta(label, sig, cls, Presence.AFTER_ONLY,
                    0, b.selfTime(), 0, b.totalTime(), 0, b.sampleCount()));
        }
        deltas.sort(Comparator.comparingLong((HotSpotDelta d) -> Math.abs(d.selfDelta())).reversed()
                .thenComparing(HotSpotDelta::label));
        return deltas;
    }

    private static HotSpot sumHotSpots(HotSpot a, HotSpot b) {
        return new HotSpot(a.key(), a.label(),
                a.selfTime() + b.selfTime(),
                a.totalTime() + b.totalTime(),
                a.sampleCount() + b.sampleCount());
    }

    private static String pick(String first, String second) {
        if (first != null && !first.isEmpty()) {
            return first;
        }
        return second == null ? "" : second;
    }

    // ---------------- Call Tree ----------------

    /** Compares two {@link CallTree} instances and returns a synthetic root wrapping merged roots. */
    public static TreeDelta compareCallTrees(CallTree before, CallTree after) {
        return compareCallTrees(before, after, 0);
    }

    /**
     * Compares two {@link CallTree} instances level-by-level using an explicit stack (safe for
     * deep call trees) and prunes subtrees where {@code max(totalBefore, totalAfter) < minWeight}.
     *
     * <p>Siblings sharing the same normalized label at a given level are merged additively, and
     * branches present on only one side retain their full subtree tagged with
     * {@link Presence#BEFORE_ONLY} or {@link Presence#AFTER_ONLY}.
     *
     * @param minWeight minimum total weight required in at least one snapshot ({@code 0} disables pruning)
     */
    public static TreeDelta compareCallTrees(CallTree before, CallTree after, long minWeight) {
        Node root = new Node("(all)", Presence.BOTH);
        List<Frame> stack = new ArrayList<>();
        stack.add(new Frame(root, before.roots(), after.roots()));

        while (!stack.isEmpty()) {
            Frame frame = stack.remove(stack.size() - 1);
            Map<String, Merge> merged = new LinkedHashMap<>();
            for (int node : frame.nodesBefore) {
                merged.computeIfAbsent(normalizeLabel(before.label(node)), Merge::new)
                        .addBefore(before, node);
            }
            for (int node : frame.nodesAfter) {
                merged.computeIfAbsent(normalizeLabel(after.label(node)), Merge::new)
                        .addAfter(after, node);
            }
            for (Merge m : merged.values()) {
                if (Math.max(m.totalBefore, m.totalAfter) < minWeight) {
                    continue;
                }
                Node child = new Node(m.label, Presence.of(m.countOfBefore > 0, m.countOfAfter > 0));
                child.selfBefore = m.selfBefore;
                child.selfAfter = m.selfAfter;
                child.totalBefore = m.totalBefore;
                child.totalAfter = m.totalAfter;
                child.samplesBefore = m.samplesBefore;
                child.samplesAfter = m.samplesAfter;
                frame.parent.children.add(child);
                stack.add(new Frame(child,
                        collectChildren(before, m.beforeNodes, m.countOfBefore),
                        collectChildren(after, m.afterNodes, m.countOfAfter)));
            }
        }

        root.totalBefore = sumTotals(root.children, true);
        root.totalAfter = sumTotals(root.children, false);

        return freeze(root);
    }

    private static int[] collectChildren(CallTree tree, int[] nodes, int count) {
        if (count == 0) {
            return EMPTY;
        }
        if (count == 1) {
            return tree.childrenOf(nodes[0]);
        }
        int total = 0;
        for (int i = 0; i < count; i++) {
            total += tree.childCountOf(nodes[i]);
        }
        int[] out = new int[total];
        int k = 0;
        for (int i = 0; i < count; i++) {
            for (int c = tree.firstChildOf(nodes[i]); c >= 0; c = tree.nextSiblingOf(c)) {
                out[k++] = c;
            }
        }
        return out;
    }

    private static long sumTotals(List<Node> nodes, boolean useBefore) {
        long sum = 0;
        for (Node n : nodes) {
            sum += useBefore ? n.totalBefore : n.totalAfter;
        }
        return sum;
    }

    /** Freezes mutable intermediate nodes into immutable {@link TreeDelta} records in post-order. */
    private static TreeDelta freeze(Node root) {
        List<Node> postOrder = new ArrayList<>();
        List<Node> stack = new ArrayList<>();
        stack.add(root);
        while (!stack.isEmpty()) {
            Node node = stack.remove(stack.size() - 1);
            postOrder.add(node);
            stack.addAll(node.children);
        }
        Map<Node, TreeDelta> done = new java.util.IdentityHashMap<>();
        for (int i = postOrder.size() - 1; i >= 0; i--) {
            Node node = postOrder.get(i);
            List<TreeDelta> children = new ArrayList<>(node.children.size());
            for (Node child : node.children) {
                children.add(done.get(child));
            }
            children.sort(Comparator.comparingLong((TreeDelta d) -> Math.abs(d.totalDelta())).reversed()
                    .thenComparing(TreeDelta::label));
            done.put(node, new TreeDelta(node.label, node.presence,
                    node.selfBefore, node.selfAfter,
                    node.totalBefore, node.totalAfter,
                    node.samplesBefore, node.samplesAfter,
                    List.copyOf(children)));
        }
        return done.get(root);
    }

    private static final int[] EMPTY = new int[0];

    private static final class Node {
        final String label;
        final Presence presence;
        final List<Node> children = new ArrayList<>();
        long selfBefore;
        long selfAfter;
        long totalBefore;
        long totalAfter;
        long samplesBefore;
        long samplesAfter;

        Node(String label, Presence presence) {
            this.label = label;
            this.presence = presence;
        }
    }

    private static final class Merge {
        final String label;
        int[] beforeNodes = EMPTY;
        int countOfBefore;
        int[] afterNodes = EMPTY;
        int countOfAfter;
        long selfBefore;
        long selfAfter;
        long totalBefore;
        long totalAfter;
        long samplesBefore;
        long samplesAfter;

        Merge(String label) {
            this.label = label;
        }

        void addBefore(CallTree tree, int node) {
            beforeNodes = append(beforeNodes, countOfBefore++, node);
            selfBefore += tree.selfTime(node);
            totalBefore += tree.totalTime(node);
            samplesBefore += tree.sampleCount(node);
        }

        void addAfter(CallTree tree, int node) {
            afterNodes = append(afterNodes, countOfAfter++, node);
            selfAfter += tree.selfTime(node);
            totalAfter += tree.totalTime(node);
            samplesAfter += tree.sampleCount(node);
        }

        private static int[] append(int[] array, int index, int value) {
            if (index >= array.length) {
                array = Arrays.copyOf(array, Math.max(2, array.length * 2));
            }
            array[index] = value;
            return array;
        }
    }

    private record Frame(Node parent, int[] nodesBefore, int[] nodesAfter) {
    }

    // ---------------- Plain-Text Reports ----------------

    /** Formats a plain-text report of the top {@code limit} class occupancy deltas. */
    public static String reportHistogram(List<ClassDelta> deltas, int limit) {
        StringBuilder sb = new StringBuilder("Class occupancy deltas (sorted by shallow size delta):\n");
        int count = Math.min(limit, deltas.size());
        for (int i = 0; i < count; i++) {
            ClassDelta d = deltas.get(i);
            sb.append(String.format("  %-40s instances %+,d, shallow %+,d B", d.className(),
                    d.instanceDelta(), d.shallowDelta()));
            if (d.isNew()) {
                sb.append(" (new)");
            } else if (d.isGone()) {
                sb.append(" (gone)");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Formats a plain-text report of the top {@code limit} hot spot duration deltas. */
    public static String reportHotSpots(List<HotSpotDelta> deltas, int limit) {
        StringBuilder sb = new StringBuilder("Hot spot duration deltas (sorted by self time delta):\n");
        int count = Math.min(limit, deltas.size());
        for (int i = 0; i < count; i++) {
            HotSpotDelta d = deltas.get(i);
            sb.append(String.format("  %-50s self %+,d ns", d.label(), d.selfDelta()));
            if (d.presence() == Presence.AFTER_ONLY) {
                sb.append(" (new)");
            } else if (d.presence() == Presence.BEFORE_ONLY) {
                sb.append(" (gone)");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Formats a plain-text call tree delta report expanding branches with {@code |totalDelta| >= minDeltaNanos}. */
    public static String reportCallTree(TreeDelta root, long minDeltaNanos) {
        StringBuilder sb = new StringBuilder("Call tree duration deltas:\n");
        appendTree(sb, root, 0, minDeltaNanos);
        return sb.toString();
    }

    private static void appendTree(StringBuilder sb, TreeDelta root, int startDepth, long minDelta) {
        record Item(TreeDelta node, int depth) {
        }
        List<Item> stack = new ArrayList<>();
        stack.add(new Item(root, startDepth));
        while (!stack.isEmpty()) {
            Item item = stack.remove(stack.size() - 1);
            if (item.depth() > 0) {
                sb.append("  ".repeat(item.depth()))
                        .append(item.node().label())
                        .append(String.format("  total %+,d ns, self %+,d ns",
                                item.node().totalDelta(), item.node().selfDelta()));
                if (item.node().presence() == Presence.AFTER_ONLY) {
                    sb.append(" (new)");
                } else if (item.node().presence() == Presence.BEFORE_ONLY) {
                    sb.append(" (gone)");
                }
                sb.append(System.lineSeparator());
            }
            List<TreeDelta> children = item.node().children();
            for (int i = children.size() - 1; i >= 0; i--) {
                TreeDelta child = children.get(i);
                if (Math.abs(child.totalDelta()) >= minDelta) {
                    stack.add(new Item(child, item.depth() + 1));
                }
            }
        }
    }
}
