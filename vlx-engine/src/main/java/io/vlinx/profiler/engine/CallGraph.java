package io.vlinx.profiler.engine;

/**
 * Call Graph view: each distinct method (or class/package) is represented by a single node,
 * with incoming and outgoing calls represented as weighted directed edges.
 *
 * <p>A Call Graph answers a different question than a Call Tree. A Call Tree preserves full call
 * chains at the cost of scattering a shared utility method across many tree branches. A Call Graph
 * merges every occurrence of a key into one node so all callers (incoming edges) and callees
 * (outgoing edges) are visible together.
 *
 * <p>The trade-off is loss of path correlation: having edges {@code a -> b} and {@code b -> c}
 * does not imply that an actual {@code a -> b -> c} call chain occurred. Use the Call Tree to
 * inspect exact execution paths.
 *
 * <h2>Storage Layout</h2>
 *
 * <p>Nodes and edges are stored in parallel primitive arrays indexed by dense IDs, matching the
 * columnar design of {@link CallTree}.
 *
 * <h2>Layer Assignment</h2>
 *
 * <p>Each node is assigned a topological layer index so that callers appear in lower-numbered
 * layers than their callees (except along recursive back-edges). Layer assignment runs in the
 * analysis engine rather than the UI because computing a layered topological layout is a graph
 * analysis pass over the entire structure.
 */
public final class CallGraph {

    private final int[] key;
    private final String[] label;
    private final long[] selfTime;
    private final long[] totalTime;
    private final long[] incoming;
    private final long[] outgoing;
    private final int[] layer;
    private final int[] orderInLayer;

    private final int[] edgeFrom;
    private final int[] edgeTo;
    private final long[] edgeWeight;

    private final long totalWeight;
    private final int layerCount;
    private final int hiddenEdgeCount;
    private final long hiddenEdgeWeight;
    private final int hiddenNodeCount;
    private final long minEdgeWeight;

    CallGraph(int[] key, String[] label, long[] selfTime, long[] totalTime,
              long[] incoming, long[] outgoing, int[] layer, int[] orderInLayer,
              int[] edgeFrom, int[] edgeTo, long[] edgeWeight,
              long totalWeight, int layerCount,
              int hiddenEdgeCount, long hiddenEdgeWeight, int hiddenNodeCount, long minEdgeWeight) {
        this.key = key;
        this.label = label;
        this.selfTime = selfTime;
        this.totalTime = totalTime;
        this.incoming = incoming;
        this.outgoing = outgoing;
        this.layer = layer;
        this.orderInLayer = orderInLayer;
        this.edgeFrom = edgeFrom;
        this.edgeTo = edgeTo;
        this.edgeWeight = edgeWeight;
        this.totalWeight = totalWeight;
        this.layerCount = layerCount;
        this.hiddenEdgeCount = hiddenEdgeCount;
        this.hiddenEdgeWeight = hiddenEdgeWeight;
        this.hiddenNodeCount = hiddenNodeCount;
        this.minEdgeWeight = minEdgeWeight;
    }

    public int nodeCount() {
        return key.length;
    }

    /** Aggregation key whose meaning depends on the underlying {@link AggregationLevel}. */
    public int keyOf(int node) {
        return key[node];
    }

    public String labelOf(int node) {
        return label[node];
    }

    /** Sum of self times across all occurrences of this key in the Call Tree. */
    public long selfTime(int node) {
        return selfTime[node];
    }

    /**
     * Inclusive time spent in this node and its callees.
     *
     * <p>Recursion is deduplicated: when the same key appears multiple times on a single call
     * path, only the outermost occurrence contributes to {@code totalTime}.
     */
    public long totalTime(int node) {
        return totalTime[node];
    }

    /** Sum of weights across all visible incoming edges to this node. */
    public long incomingWeight(int node) {
        return incoming[node];
    }

    /** Sum of weights across all visible outgoing edges from this node. */
    public long outgoingWeight(int node) {
        return outgoing[node];
    }

    /** Layer index for hierarchical layout (0 is the topmost layer). */
    public int layerOf(int node) {
        return layer[node];
    }

    /** Left-to-right rank within the node's layer, ordered by descending total time. */
    public int orderInLayer(int node) {
        return orderInLayer[node];
    }

    public int layerCount() {
        return layerCount;
    }

    public int edgeCount() {
        return edgeFrom.length;
    }

    /** Source node index (caller) of the given edge. */
    public int edgeFrom(int edge) {
        return edgeFrom[edge];
    }

    /** Target node index (callee) of the given edge. */
    public int edgeTo(int edge) {
        return edgeTo[edge];
    }

    /** Time weight along this edge; {@code edgeFrom == edgeTo} indicates direct self-recursion. */
    public long edgeWeight(int edge) {
        return edgeWeight[edge];
    }

    /** Total filtered time across the Call Tree, used as the percentage denominator. */
    public long totalWeight() {
        return totalWeight;
    }

    /** Number of edges omitted because their weight fell below {@link #minEdgeWeight()}. */
    public int hiddenEdgeCount() {
        return hiddenEdgeCount;
    }

    /** Cumulative time weight of edges omitted by the minimum weight threshold. */
    public long hiddenEdgeWeight() {
        return hiddenEdgeWeight;
    }

    /** Number of isolated nodes omitted after all their edges fell below the threshold. */
    public int hiddenNodeCount() {
        return hiddenNodeCount;
    }

    /** Minimum edge weight threshold applied during construction ({@code ratio * totalWeight}). */
    public long minEdgeWeight() {
        return minEdgeWeight;
    }
}
