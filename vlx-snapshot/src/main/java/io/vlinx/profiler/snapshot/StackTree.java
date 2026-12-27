package io.vlinx.profiler.snapshot;

/**
 * Call stack tree. Each stack trace in a snapshot is represented by a single leaf node ID and
 * reconstructed by walking up the parent chain.
 *
 * <p>Storing stacks as a tree exploits shared prefixes: in a typical web application, almost
 * every request shares the same container frames at the bottom of the stack. Storing full frame
 * arrays per sample would repeat dozens of identical frames millions of times, whereas a prefix
 * tree adds only a few leaf nodes per distinct stack.
 *
 * <p>Tree orientation: <b>roots are stack bottoms</b> (e.g. {@code Thread.run}), and <b>leaves
 * are stack tops</b> (the method currently executing). Walking from a leaf along {@code parent}
 * therefore yields frames ordered from top of stack to bottom of stack.
 */
public final class StackTree {

    private final int[] parent;
    private final int[] methodId;
    private final int[] lineNumber;
    private final int[] bci;
    /** Precomputed depth of each node so {@link #walkStack(int)} can allocate the exact array size in one pass. */
    private final int[] depth;

    public StackTree(int[] parent, int[] methodId, int[] lineNumber, int[] bci) {
        this.parent = parent;
        this.methodId = methodId;
        this.lineNumber = lineNumber;
        this.bci = bci;
        this.depth = new int[parent.length];
        // The wire format guarantees parent ID < child ID, so a single forward pass computes all depths.
        for (int i = 0; i < parent.length; i++) {
            int p = parent[i];
            depth[i] = p < 0 ? 1 : depth[p] + 1;
        }
    }

    public static StackTree empty() {
        return new StackTree(new int[0], new int[0], new int[0], new int[0]);
    }

    public int nodeCount() {
        return parent.length;
    }

    /** Parent node ID, or -1 for a root node. */
    public int parentOf(int node) {
        return parent[node];
    }

    public int methodOf(int node) {
        return methodId[node];
    }

    /** Source line number, or -1 if unknown. */
    public int lineOf(int node) {
        return lineNumber[node];
    }

    public int bciOf(int node) {
        return bci[node];
    }

    /** Number of frames in this stack; returns 0 when {@code stackId} is -1. */
    public int depth(int stackId) {
        return stackId < 0 ? 0 : depth[stackId];
    }

    /**
     * Reconstructs a call stack as a method ID array ordered <b>from top of stack to bottom</b>.
     *
     * <p>Allocates a new array on every call. Hot loops scanning tens of millions of samples
     * should use {@link #walkInto(int, int[])} with a reusable buffer instead.
     */
    public int[] walkStack(int stackId) {
        int n = depth(stackId);
        int[] out = new int[n];
        walkInto(stackId, out);
        return out;
    }

    /**
     * Fills {@code out} with the stack's method IDs (top to bottom) and returns the full frame
     * count. If {@code out} is shorter than the stack, only {@code out.length} frames are written
     * while the true frame count is still returned so the caller can detect truncation.
     */
    public int walkInto(int stackId, int[] out) {
        int n = depth(stackId);
        int node = stackId;
        int i = 0;
        while (node >= 0) {
            if (i < out.length) {
                out[i] = methodId[node];
            }
            i++;
            node = parent[node];
        }
        return n;
    }

    /** Same as {@link #walkInto(int, int[])}, but fills tree node IDs so callers can inspect line numbers and BCIs. */
    public int walkNodesInto(int stackId, int[] out) {
        int n = depth(stackId);
        int node = stackId;
        int i = 0;
        while (node >= 0) {
            if (i < out.length) {
                out[i] = node;
            }
            i++;
            node = parent[node];
        }
        return n;
    }

    /** Top-of-stack method (the sampled executing method), or -1 if no stack is present. */
    public int topMethod(int stackId) {
        return stackId < 0 ? -1 : methodId[stackId];
    }

    /** Returns true if {@code method} appears anywhere on this stack (used when filtering Hot Spots by method). */
    public boolean containsMethod(int stackId, int method) {
        for (int node = stackId; node >= 0; node = parent[node]) {
            if (methodId[node] == method) {
                return true;
            }
        }
        return false;
    }

    /** Maximum stack depth in the tree, allowing analysis passes to size reusable buffers once. */
    public int maxDepth() {
        int max = 0;
        for (int d : depth) {
            if (d > max) {
                max = d;
            }
        }
        return max;
    }
}
