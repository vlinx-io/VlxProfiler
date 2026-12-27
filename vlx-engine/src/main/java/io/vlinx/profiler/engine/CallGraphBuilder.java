package io.vlinx.profiler.engine;

import java.util.Arrays;

/**
 * Collapses a {@link CallTree} into a {@link CallGraph} and computes its hierarchical layer layout.
 *
 * <h2>Time Accounting</h2>
 *
 * <p>{@code selfTime} simply sums {@code selfTime} across all tree nodes sharing the same key.
 * {@code totalTime} must deduplicate recursion: along a path {@code a -> b -> a}, adding both
 * occurrences of {@code a} would double-count the inner call. Traversal maintains an active-depth
 * counter per key on the current path and credits {@code totalTime} only on the transition from
 * 0 to 1.
 *
 * <p>Each edge weight accumulates the callee node's {@code totalTime} across every occurrence of
 * that caller-callee pair in the tree.
 *
 * <h2>Pruning Large Graphs</h2>
 *
 * <p>Real snapshots can produce thousands of nodes and tens of thousands of edges. By default,
 * edges whose weight is below <b>1%</b> of total time are hidden. Nodes left with no visible edges
 * whose own {@code totalTime} is also below the threshold are hidden as well, and the omitted
 * counts and weights are returned alongside the graph so the UI can disclose that pruning occurred.
 *
 * <h2>Layer Assignment</h2>
 *
 * <p>Layers are assigned via Kahn's topological sort starting from zero-indegree nodes. When
 * recursion introduces cycles, remaining nodes never reach zero indegree; once the queue drains
 * prematurely, the unprocessed node with the largest {@code totalTime} (typically the cycle entry)
 * is forced onto the queue to break the cycle. Back-edges within cycles may point upward and are
 * rendered accordingly by the UI.
 */
public final class CallGraphBuilder {

    /** Default pruning ratio: edges below 1% of total time are omitted. */
    public static final double DEFAULT_MIN_EDGE_RATIO = 0.01;

    private CallGraphBuilder() {
    }

    public static CallGraph build(CallTree tree) {
        return build(tree, DEFAULT_MIN_EDGE_RATIO, ViewFilter.none());
    }

    /**
     * @param minEdgeRatio hide edges whose weight is below {@code totalTime * minEdgeRatio}; pass 0 to keep all edges
     * @param viewFilter   view-level name filter selecting visible nodes without altering their computed metrics
     */
    public static CallGraph build(CallTree tree, double minEdgeRatio, ViewFilter viewFilter) {
        int nodeCount = tree.nodeCount();
        long totalWeight = tree.totalTime();
        if (nodeCount == 0) {
            return empty(totalWeight);
        }

        int maxKey = 0;
        for (int n = 0; n < nodeCount; n++) {
            maxKey = Math.max(maxKey, tree.keyOf(n));
        }
        int keySpace = maxKey + 1;

        long[] keySelf = new long[keySpace];
        long[] keyTotal = new long[keySpace];
        int[] active = new int[keySpace];
        boolean[] seen = new boolean[keySpace];

        LongLongMap edges = new LongLongMap();

        // Iterative DFS using an explicit stack of (node, leavingFlag) pairs to avoid StackOverflowError
        // on deep production call stacks with thousands of frames
        int[] stack = new int[Math.max(64, Math.min(nodeCount, 1 << 12)) * 2];
        int sp = 0;
        int[] roots = tree.roots();
        for (int i = roots.length - 1; i >= 0; i--) {
            stack = push(stack, sp, roots[i], 0);
            sp += 2;
        }
        while (sp > 0) {
            int leaving = stack[--sp];
            int node = stack[--sp];
            int key = tree.keyOf(node);
            if (leaving == 1) {
                active[key]--;
                continue;
            }
            seen[key] = true;
            keySelf[key] += tree.selfTime(node);
            if (active[key] == 0) {
                // Outermost occurrence of this key on the current path already includes nested recursion
                keyTotal[key] += tree.totalTime(node);
            }
            active[key]++;

            int parent = tree.parentOf(node);
            if (parent >= 0) {
                edges.add(pack(tree.keyOf(parent), key), tree.totalTime(node));
            }

            stack = push(stack, sp, node, 1);   // Exit marker to decrement active[key] on unwind
            sp += 2;
            for (int c = tree.firstChildOf(node); c >= 0; c = tree.nextSiblingOf(c)) {
                stack = push(stack, sp, c, 0);
                sp += 2;
            }
        }

        // Map sparse aggregation keys to dense graph node IDs
        int[] nodeOfKey = new int[keySpace];
        Arrays.fill(nodeOfKey, -1);
        int count = 0;
        for (int k = 0; k < keySpace; k++) {
            if (seen[k]) {
                nodeOfKey[k] = count++;
            }
        }
        int[] keys = new int[count];
        String[] labels = new String[count];
        long[] self = new long[count];
        long[] total = new long[count];
        for (int k = 0; k < keySpace; k++) {
            int n = nodeOfKey[k];
            if (n >= 0) {
                keys[n] = k;
                self[n] = keySelf[k];
                total[n] = keyTotal[k];
            }
        }
        // Populate display labels from the CallTree
        for (int n = 0; n < nodeCount; n++) {
            int idx = nodeOfKey[tree.keyOf(n)];
            if (labels[idx] == null) {
                labels[idx] = tree.label(n);
            }
        }

        // ---- Apply view filter to nodes first, then prune edges by weight threshold ----
        boolean[] visible = new boolean[count];
        int visibleCount = 0;
        for (int n = 0; n < count; n++) {
            visible[n] = viewFilter.matches(labels[n]);
            if (visible[n]) {
                visibleCount++;
            }
        }

        long minEdgeWeight = minEdgeRatio <= 0 ? 0 : (long) Math.ceil(totalWeight * minEdgeRatio);

        int edgeCount = 0;
        int hiddenEdges = 0;
        long hiddenEdgeWeight = 0;
        int[] fromBuf = new int[edges.size()];
        int[] toBuf = new int[edges.size()];
        long[] weightBuf = new long[edges.size()];
        long[] incoming = new long[count];
        long[] outgoing = new long[count];

        for (int slot = 0; slot < edges.capacity(); slot++) {
            if (!edges.occupied(slot)) {
                continue;
            }
            long packed = edges.keyAt(slot);
            long weight = edges.valueAt(slot);
            int from = nodeOfKey[(int) (packed >>> 32)];
            int to = nodeOfKey[(int) (packed & 0xFFFFFFFFL)];
            if (!visible[from] || !visible[to]) {
                continue;   // Excluded by viewFilter, not counted toward threshold-hidden edges
            }
            if (weight < minEdgeWeight) {
                hiddenEdges++;
                hiddenEdgeWeight += weight;
                continue;
            }
            fromBuf[edgeCount] = from;
            toBuf[edgeCount] = to;
            weightBuf[edgeCount] = weight;
            edgeCount++;
            outgoing[from] += weight;
            incoming[to] += weight;
        }

        // Hide isolated nodes whose total weight also falls below the minimum edge weight
        int hiddenNodes = 0;
        boolean[] hasEdge = new boolean[count];
        for (int e = 0; e < edgeCount; e++) {
            hasEdge[fromBuf[e]] = true;
            hasEdge[toBuf[e]] = true;
        }
        for (int n = 0; n < count; n++) {
            if (visible[n] && !hasEdge[n] && total[n] < minEdgeWeight) {
                visible[n] = false;
                visibleCount--;
                hiddenNodes++;
            }
        }

        // ---- Compact visible nodes into final dense indices ----
        int[] finalOf = new int[count];
        Arrays.fill(finalOf, -1);
        int finalCount = 0;
        for (int n = 0; n < count; n++) {
            if (visible[n]) {
                finalOf[n] = finalCount++;
            }
        }
        int[] outKey = new int[finalCount];
        String[] outLabel = new String[finalCount];
        long[] outSelf = new long[finalCount];
        long[] outTotal = new long[finalCount];
        long[] outIn = new long[finalCount];
        long[] outOut = new long[finalCount];
        for (int n = 0; n < count; n++) {
            int f = finalOf[n];
            if (f < 0) {
                continue;
            }
            outKey[f] = keys[n];
            outLabel[f] = labels[n];
            outSelf[f] = self[n];
            outTotal[f] = total[n];
            outIn[f] = incoming[n];
            outOut[f] = outgoing[n];
        }
        int[] outFrom = new int[edgeCount];
        int[] outTo = new int[edgeCount];
        long[] outWeight = new long[edgeCount];
        for (int e = 0; e < edgeCount; e++) {
            outFrom[e] = finalOf[fromBuf[e]];
            outTo[e] = finalOf[toBuf[e]];
            outWeight[e] = weightBuf[e];
        }

        int[] layer = assignLayers(finalCount, outFrom, outTo, outTotal);
        int layerCount = 0;
        for (int l : layer) {
            layerCount = Math.max(layerCount, l + 1);
        }
        int[] order = orderWithinLayers(layer, outTotal, layerCount);

        return new CallGraph(outKey, outLabel, outSelf, outTotal, outIn, outOut, layer, order,
                outFrom, outTo, outWeight, totalWeight, layerCount,
                hiddenEdges, hiddenEdgeWeight, hiddenNodes, minEdgeWeight);
    }

    /**
     * Assigns layer numbers via Kahn's topological sort, breaking cycles by picking the heaviest
     * remaining node. Self-loops (direct recursion) are ignored during layer assignment.
     */
    private static int[] assignLayers(int n, int[] from, int[] to, long[] total) {
        int[] layer = new int[n];
        if (n == 0) {
            return layer;
        }
        int[] indegree = new int[n];
        int[] outCount = new int[n];
        for (int e = 0; e < from.length; e++) {
            if (from[e] == to[e]) {
                continue;
            }
            indegree[to[e]]++;
            outCount[from[e]]++;
        }
        // Group outgoing edges by source node in CSR layout to avoid full edge scans
        int[] start = new int[n + 1];
        for (int i = 0; i < n; i++) {
            start[i + 1] = start[i] + outCount[i];
        }
        int[] cursor = Arrays.copyOf(start, n);
        int[] adj = new int[start[n]];
        for (int e = 0; e < from.length; e++) {
            if (from[e] == to[e]) {
                continue;
            }
            adj[cursor[from[e]]++] = to[e];
        }

        int[] queue = new int[n];
        int head = 0;
        int tail = 0;
        boolean[] done = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (indegree[i] == 0) {
                queue[tail++] = i;
                done[i] = true;
            }
        }
        int processed = 0;
        while (processed < n) {
            if (head == tail) {
                // Remaining unprocessed nodes belong to cycles; pick the one with highest totalTime
                // as the natural entry point into the recursive component
                int pick = -1;
                for (int i = 0; i < n; i++) {
                    if (!done[i] && (pick < 0 || total[i] > total[pick])) {
                        pick = i;
                    }
                }
                if (pick < 0) {
                    break;
                }
                queue[tail++] = pick;
                done[pick] = true;
            }
            int v = queue[head++];
            processed++;
            for (int i = start[v]; i < start[v + 1]; i++) {
                int w = adj[i];
                if (layer[w] < layer[v] + 1 && layer[v] + 1 < n) {
                    layer[w] = layer[v] + 1;
                }
                if (--indegree[w] == 0 && !done[w]) {
                    queue[tail++] = w;
                    done[w] = true;
                }
            }
        }
        return layer;
    }

    /** Orders nodes within each layer by descending total time, breaking ties by node index for determinism. */
    private static int[] orderWithinLayers(int[] layer, long[] total, int layerCount) {
        int n = layer.length;
        int[] order = new int[n];
        if (n == 0) {
            return order;
        }
        Integer[] byWeight = new Integer[n];
        for (int i = 0; i < n; i++) {
            byWeight[i] = i;
        }
        Arrays.sort(byWeight, (a, b) -> {
            int cmp = Long.compare(total[b], total[a]);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        int[] next = new int[Math.max(1, layerCount)];
        for (Integer node : byWeight) {
            order[node] = next[layer[node]]++;
        }
        return order;
    }

    private static int[] push(int[] stack, int sp, int node, int leaving) {
        if (sp + 2 > stack.length) {
            stack = Arrays.copyOf(stack, stack.length * 2);
        }
        stack[sp] = node;
        stack[sp + 1] = leaving;
        return stack;
    }

    private static long pack(int from, int to) {
        return ((long) from << 32) | (to & 0xFFFFFFFFL);
    }

    private static CallGraph empty(long totalWeight) {
        return new CallGraph(new int[0], new String[0], new long[0], new long[0],
                new long[0], new long[0], new int[0], new int[0],
                new int[0], new int[0], new long[0], totalWeight, 0, 0, 0, 0, 0);
    }

    /**
     * Primitive open-addressed {@code long -> long} hash map for edge weight accumulation,
     * avoiding {@code Long} boxing overhead across millions of Call Tree nodes.
     */
    private static final class LongLongMap {

        private long[] keys = new long[1 << 10];
        private long[] values = new long[1 << 10];
        private boolean[] used = new boolean[1 << 10];
        private int mask = (1 << 10) - 1;
        private int size;

        void add(long key, long delta) {
            int slot = hash(key) & mask;
            while (used[slot]) {
                if (keys[slot] == key) {
                    values[slot] += delta;
                    return;
                }
                slot = (slot + 1) & mask;
            }
            used[slot] = true;
            keys[slot] = key;
            values[slot] = delta;
            size++;
            // Keep load factor below 0.6 to avoid linear-probing primary clustering
            if (size * 10 >= (mask + 1) * 6) {
                rehash();
            }
        }

        int size() {
            return size;
        }

        int capacity() {
            return mask + 1;
        }

        boolean occupied(int slot) {
            return used[slot];
        }

        long keyAt(int slot) {
            return keys[slot];
        }

        long valueAt(int slot) {
            return values[slot];
        }

        private void rehash() {
            long[] oldKeys = keys;
            long[] oldValues = values;
            boolean[] oldUsed = used;
            int capacity = (mask + 1) << 1;
            keys = new long[capacity];
            values = new long[capacity];
            used = new boolean[capacity];
            mask = capacity - 1;
            for (int i = 0; i < oldUsed.length; i++) {
                if (!oldUsed[i]) {
                    continue;
                }
                int slot = hash(oldKeys[i]) & mask;
                while (used[slot]) {
                    slot = (slot + 1) & mask;
                }
                used[slot] = true;
                keys[slot] = oldKeys[i];
                values[slot] = oldValues[i];
            }
        }

        /** Fibonacci multiplicative hash using upper 32 bits to spread packed adjacent small integer keys. */
        private static int hash(long key) {
            long h = key * 0x9E3779B97F4A7C15L;
            return (int) (h >>> 32) & 0x7FFFFFFF;
        }
    }
}
