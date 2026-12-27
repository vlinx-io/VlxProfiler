package io.vlinx.profiler.engine;

/**
 * Geometric rectangle layout for a Flame Graph.
 *
 * <p>A Flame Graph renders a {@link CallTree} as horizontal bars: each node is a rectangle whose
 * width represents time and whose vertical row represents call depth, with children positioned
 * above their parent and bounded horizontally within the parent's interval.
 *
 * <p>Coordinates are expressed in raw time units (nanoseconds) rather than pixels so renderers can
 * scale the same layout to any viewport width. Rectangles are ordered in breadth-first level order
 * (roots first, then depth 1, etc., left-to-right within each depth).
 */
public final class FlameGraph {

    private final CallTree tree;
    private final int[] depth;
    private final long[] start;
    private final long[] width;
    private final int[] key;
    private final int[] node;
    private final long totalWidth;
    private final int maxDepth;

    FlameGraph(CallTree tree, int[] depth, long[] start, long[] width, int[] key, int[] node,
               long totalWidth, int maxDepth) {
        this.tree = tree;
        this.depth = depth;
        this.start = start;
        this.width = width;
        this.key = key;
        this.node = node;
        this.totalWidth = totalWidth;
        this.maxDepth = maxDepth;
    }

    public int rectCount() {
        return depth.length;
    }

    /** Vertical depth level of rectangle {@code i} (0 for roots). */
    public int depthOf(int i) {
        return depth[i];
    }

    /** Left horizontal coordinate of rectangle {@code i} in time units. */
    public long startOf(int i) {
        return start[i];
    }

    public long widthOf(int i) {
        return width[i];
    }

    /** Aggregation key of rectangle {@code i}, used for consistent color assignment across matching frames. */
    public int keyOf(int i) {
        return key[i];
    }

    /** Underlying {@link CallTree} node ID for rectangle {@code i}. */
    public int nodeOf(int i) {
        return node[i];
    }

    public String labelOf(int i) {
        return tree.label(node[i]);
    }

    /** Total horizontal span of the Flame Graph (sum of all root rectangle widths). */
    public long totalWidth() {
        return totalWidth;
    }

    /** Number of depth rows (0 for an empty graph, 1 for roots only). */
    public int maxDepth() {
        return maxDepth;
    }

    /** Backing {@link CallTree}. */
    public CallTree tree() {
        return tree;
    }
}
