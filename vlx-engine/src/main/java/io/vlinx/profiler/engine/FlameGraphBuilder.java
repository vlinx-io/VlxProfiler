package io.vlinx.profiler.engine;

/**
 * Lays out a {@link CallTree} into {@link FlameGraph} rectangles.
 *
 * <p>Layout rules: root nodes are placed side-by-side from left to right without overlap, and each
 * node's children are placed left-to-right within their parent's horizontal interval proportional
 * to their weights.
 *
 * <p><b>Purely iterative breadth-first traversal:</b> production call stacks frequently exceed
 * thousands of frames (and tens of thousands in deep recursive frameworks), where recursive layout
 * would throw {@link StackOverflowError}. Breadth-first order places every parent ahead of its
 * children while naturally preserving left-to-right sibling order in a single queue array.
 */
public final class FlameGraphBuilder {

    private FlameGraphBuilder() {
    }

    /** Builds a Flame Graph sized by {@link TimeMetric#TOTAL}. */
    public static FlameGraph build(CallTree tree) {
        return build(tree, TimeMetric.TOTAL);
    }

    /**
     * Builds a Flame Graph sized by {@code metric}.
     *
     * <p>Under {@link TimeMetric#SELF}, each rectangle's width is the <b>sum of {@code selfTime}
     * across its entire subtree</b> rather than the node's own {@code selfTime} alone, preserving
     * the geometric invariant that a parent encloses all its children. For trees produced by
     * {@link CallTreeBuilder}, subtree {@code selfTime} sums equal {@code totalTime}.
     */
    public static FlameGraph build(CallTree tree, TimeMetric metric) {
        int nodeCount = tree.nodeCount();
        if (nodeCount == 0) {
            return new FlameGraph(tree, new int[0], new long[0], new long[0],
                    new int[0], new int[0], 0, 0);
        }

        // Pass 1: BFS level-order queue guaranteeing parents precede their children
        int[] order = new int[nodeCount];
        int tail = 0;
        for (int r : tree.roots()) {
            order[tail++] = r;
        }
        int head = 0;
        while (head < tail) {
            int n = order[head++];
            for (int c = tree.firstChildOf(n); c >= 0; c = tree.nextSiblingOf(c)) {
                order[tail++] = c;
            }
        }
        int count = tail;   // Equals nodeCount unless unreachable orphan nodes exist

        // Pass 2: Compute node widths (TOTAL uses totalTime directly; SELF propagates selfTime bottom-up)
        long[] widthByNode = new long[nodeCount];
        if (metric == TimeMetric.TOTAL) {
            for (int i = 0; i < count; i++) {
                widthByNode[order[i]] = tree.totalTime(order[i]);
            }
        } else {
            for (int i = 0; i < count; i++) {
                widthByNode[order[i]] = tree.selfTime(order[i]);
            }
            for (int i = count - 1; i >= 0; i--) {
                int n = order[i];
                int p = tree.parentOf(n);
                if (p >= 0) {
                    widthByNode[p] += widthByNode[n];
                }
            }
        }

        // Pass 3: Forward sweep assigning horizontal start offsets and depths
        long[] cursor = new long[nodeCount];
        int[] depthByNode = new int[nodeCount];
        int[] depth = new int[count];
        long[] start = new long[count];
        long[] width = new long[count];
        int[] key = new int[count];
        int[] node = new int[count];

        long rootCursor = 0;
        int maxDepth = 0;
        for (int i = 0; i < count; i++) {
            int n = order[i];
            long x;
            int d;
            int p = tree.parentOf(n);
            if (p < 0) {
                x = rootCursor;
                rootCursor += widthByNode[n];
                d = 0;
            } else {
                x = cursor[p];
                cursor[p] += widthByNode[n];
                d = depthByNode[p] + 1;
            }
            cursor[n] = x;
            depthByNode[n] = d;
            if (d > maxDepth) {
                maxDepth = d;
            }
            depth[i] = d;
            start[i] = x;
            width[i] = widthByNode[n];
            key[i] = tree.keyOf(n);
            node[i] = n;
        }

        return new FlameGraph(tree, depth, start, width, key, node, rootCursor, maxDepth + 1);
    }
}
