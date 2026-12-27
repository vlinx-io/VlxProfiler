package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.MethodTable;

/**
 * Aggregated Call Tree mapping call paths to their CPU or wall-clock time.
 *
 * <p>Nodes are stored in parallel primitive arrays indexed by dense integer node IDs rather than
 * per-node Java objects. A multi-minute snapshot can produce millions of Call Tree nodes; columnar
 * arrays eliminate object allocation and header overhead while keeping single-column scans (such
 * as sorting by {@code totalTime}) cache-friendly.
 *
 * <p>Parent-child relationships use {@code firstChild} and {@code nextSibling} intrusive index
 * chains instead of per-node child arrays, avoiding wasted capacity on the majority of nodes that
 * have only one or two children.
 *
 * <p>Constructed by {@link CallTreeBuilder}. Apart from {@link #sortChildren(TimeMetric)}, which
 * reorders sibling links in place, instances are read-only and safe to share across threads.
 */
public final class CallTree {

    private final MethodTable methods;
    private final AggregationLevel level;
    /** Key-to-label table used for CLASS and PACKAGE levels; null at METHOD level (resolved via MethodTable). */
    private final String[] keyLabels;

    private final int[] parent;
    private final int[] firstChild;
    private final int[] nextSibling;
    private final int[] key;
    private final long[] selfTime;
    private final long[] totalTime;
    private final long[] sampleCount;
    private final int[] roots;
    private final int nodeCount;

    CallTree(MethodTable methods, AggregationLevel level, String[] keyLabels,
             int[] parent, int[] firstChild, int[] nextSibling, int[] key,
             long[] selfTime, long[] totalTime, long[] sampleCount, int[] roots) {
        this.methods = methods;
        this.level = level;
        this.keyLabels = keyLabels;
        this.parent = parent;
        this.firstChild = firstChild;
        this.nextSibling = nextSibling;
        this.key = key;
        this.selfTime = selfTime;
        this.totalTime = totalTime;
        this.sampleCount = sampleCount;
        this.roots = roots;
        this.nodeCount = parent.length;
    }

    public int nodeCount() {
        return nodeCount;
    }

    /** Root node IDs (stack bottoms). Returns the internal array directly; do not mutate. */
    public int[] roots() {
        return roots;
    }

    /** Parent node ID, or -1 if {@code node} is a root. */
    public int parentOf(int node) {
        return parent[node];
    }

    /** First child node ID, or -1 if {@code node} is a leaf. */
    public int firstChildOf(int node) {
        return firstChild[node];
    }

    /** Next sibling node ID, or -1 if none. */
    public int nextSiblingOf(int node) {
        return nextSibling[node];
    }

    /**
     * Copies all children of {@code node} into a new array. Tight rendering loops should walk
     * {@link #firstChildOf(int)} and {@link #nextSiblingOf(int)} directly to avoid allocation.
     */
    public int[] childrenOf(int node) {
        int n = 0;
        for (int c = firstChild[node]; c >= 0; c = nextSibling[c]) {
            n++;
        }
        int[] out = new int[n];
        int i = 0;
        for (int c = firstChild[node]; c >= 0; c = nextSibling[c]) {
            out[i++] = c;
        }
        return out;
    }

    public int childCountOf(int node) {
        int n = 0;
        for (int c = firstChild[node]; c >= 0; c = nextSibling[c]) {
            n++;
        }
        return n;
    }

    /** Exclusive (self) time of this node in nanoseconds. */
    public long selfTime(int node) {
        return selfTime[node];
    }

    /** Inclusive (total) time of this node and all its descendants in nanoseconds. */
    public long totalTime(int node) {
        return totalTime[node];
    }

    /** Number of samples (or traced invocations) passing through this node. */
    public long sampleCount(int node) {
        return sampleCount[node];
    }

    /** Aggregation key: method ID, class name string-pool index, or package index. */
    public int keyOf(int node) {
        return key[node];
    }

    /** Time of {@code node} under the requested {@link TimeMetric}. */
    public long timeOf(int node, TimeMetric metric) {
        return metric == TimeMetric.SELF ? selfTime[node] : totalTime[node];
    }

    /** Display label: {@code com.example.Foo.bar()} for methods, dotted class name, or package name. */
    public String label(int node) {
        int k = key[node];
        if (keyLabels == null) {
            return methods.displayName(k);
        }
        String name = keyLabels[k];
        return name == null ? "?" : name;
    }

    /** Depth of {@code node} in the tree (0 for roots). */
    public int depthOf(int node) {
        int d = 0;
        for (int p = parent[node]; p >= 0; p = parent[p]) {
            d++;
        }
        return d;
    }

    public AggregationLevel level() {
        return level;
    }

    /** Sum of {@code totalTime} across all root nodes. */
    public long totalTime() {
        long sum = 0;
        for (int r : roots) {
            sum += totalTime[r];
        }
        return sum;
    }

    /**
     * Sorts every node's children (and the root array) in descending order of {@code metric}.
     *
     * <p>During tree construction, siblings are linked in first-encounter order. Sorting places
     * the heaviest branches first in tree views and on the left side of Flame Graphs.
     *
     * <p>Uses a bottom-up stable merge sort so equal-weight siblings preserve deterministic
     * encounter order across runs.
     */
    public void sortChildren(TimeMetric metric) {
        long[] weight = metric == TimeMetric.SELF ? selfTime : totalTime;
        int maxChildren = roots.length;
        for (int n = 0; n < nodeCount; n++) {
            int c = childCountOf(n);
            if (c > maxChildren) {
                maxChildren = c;
            }
        }
        if (maxChildren < 2) {
            return;
        }
        int[] buf = new int[maxChildren];
        int[] tmp = new int[maxChildren];

        sortDesc(roots, roots.length, weight, tmp);

        for (int n = 0; n < nodeCount; n++) {
            int count = 0;
            for (int c = firstChild[n]; c >= 0; c = nextSibling[c]) {
                buf[count++] = c;
            }
            if (count < 2) {
                continue;
            }
            sortDesc(buf, count, weight, tmp);
            firstChild[n] = buf[0];
            for (int i = 0; i < count - 1; i++) {
                nextSibling[buf[i]] = buf[i + 1];
            }
            nextSibling[buf[count - 1]] = -1;
        }
    }

    /** Stable bottom-up merge sort by descending {@code weight[node]}. {@code tmp.length >= n}. */
    private static void sortDesc(int[] a, int n, long[] weight, int[] tmp) {
        for (int width = 1; width < n; width <<= 1) {
            for (int lo = 0; lo < n; lo += width << 1) {
                int mid = Math.min(lo + width, n);
                int hi = Math.min(lo + (width << 1), n);
                int i = lo;
                int j = mid;
                int k = lo;
                while (i < mid && j < hi) {
                    // Advance right half only when strictly greater so ties stay stable
                    tmp[k++] = weight[a[j]] > weight[a[i]] ? a[j++] : a[i++];
                }
                while (i < mid) {
                    tmp[k++] = a[i++];
                }
                while (j < hi) {
                    tmp[k++] = a[j++];
                }
            }
            System.arraycopy(tmp, 0, a, 0, n);
        }
    }
}
