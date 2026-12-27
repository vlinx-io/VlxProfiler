package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.StackTree;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * Aggregates raw CPU samples into a {@link CallTree}.
 *
 * <p>A snapshot can hold tens of millions of independent stack samples. Aggregation merges shared
 * call-stack prefixes from root (stack bottom) toward leaf (stack top), reducing the node count
 * from {@code sampleCount * stackDepth} to the number of distinct call paths—typically three to
 * four orders of magnitude smaller.
 *
 * <p>Time accounting: a sample's weight is added to {@code totalTime} on every node along its
 * path, while {@code selfTime} is credited exclusively to the top-of-stack leaf frame. Summing
 * {@code selfTime} across the entire tree therefore equals the total sampled weight without
 * double-counting.
 *
 * <p>The hot loop allocates zero per-sample objects: stacks are unpacked into reusable {@code int[]}
 * buffers and child lookups use an open-addressed primitive hash table.
 */
public final class CallTreeBuilder {

    private final MethodTable methods;
    private final StackTree stacks;

    public CallTreeBuilder(MethodTable methods, StackTree stacks) {
        this.methods = methods;
        this.stacks = stacks;
    }

    /** Convenience entry point that builds a Call Tree directly from an open {@link SnapshotReader}. */
    public static CallTree build(SnapshotReader reader, CallTreeOptions options) throws IOException {
        CallTreeBuilder builder = new CallTreeBuilder(reader.methods(), reader.stacks());
        return builder.build(reader.cpuSamples(), options);
    }

    /**
     * Aggregates samples using indexed random access without mutating cursor state, allowing the
     * same {@link CpuSampleCursor} to be reused across multiple queries.
     */
    public CallTree build(CpuSampleCursor samples, CallTreeOptions options) {
        KeyMapper keys = new KeyMapper(methods, options.level());
        Accumulator acc = new Accumulator();
        boolean collapse = options.collapseRecursion();
        // Null when no MethodFilter is active, avoiding an extra branch and array lookup in the hot loop
        byte[] verdict = options.methodFilter().isActive() ? options.methodFilter().resolve(methods) : null;

        int maxFrames = Math.max(1, stacks.maxDepth());
        int[] frames = new int[maxFrames];
        int[] filtered = new int[maxFrames];
        int[] keyPath = new int[maxFrames];
        int[] pathNodes = new int[maxFrames];
        int[] pathKeys = new int[maxFrames];

        int n = samples.size();
        for (int i = 0; i < n; i++) {
            if (!options.acceptsThread(samples.threadIdAt(i))
                    || !options.acceptsState(samples.threadStateAt(i))) {
                continue;
            }
            int depth = stacks.walkInto(samples.stackIdAt(i), frames);
            if (depth <= 0) {
                continue;
            }
            if (depth > frames.length) {
                depth = frames.length;   // Stack was truncated; process available frames
            }
            int length;
            if (verdict == null) {
                // frames is ordered leaf-to-root; reverse to root-to-leaf and map to aggregation keys
                for (int f = 0; f < depth; f++) {
                    keyPath[f] = keys.keyOf(frames[depth - 1 - f]);
                }
                length = depth;
            } else {
                // MethodFilter.applyToStack already outputs root-to-leaf order; map to aggregation keys
                length = MethodFilter.applyToStack(verdict, frames, depth, filtered);
                for (int f = 0; f < length; f++) {
                    keyPath[f] = keys.keyOf(filtered[f]);
                }
            }
            if (length == 0) {
                // Every frame in the stack was ignored; drop the sample weight because no method remains
                // to receive credit (so total tree weight decreases when entire stacks are ignored)
                continue;
            }
            addPath(acc, keyPath, length, samples.weightAt(i), i + 1, collapse, pathNodes, pathKeys);
        }
        return acc.finish(methods, options.level(), keys.labelTable());
    }

    /**
     * Computes the total sample weight remaining after thread, thread-state, and method filtering.
     *
     * <p>Hot Spots and Call Graphs use this value as their percentage denominator. Summing only
     * top-N rows would inflate percentages when {@code limit} truncates the list, whereas using
     * unfiltered total sample weight would understate percentages when {@code ignored} rules drop
     * entire samples.
     */
    public long filteredWeight(CpuSampleCursor samples, CallTreeOptions options) {
        byte[] verdict = options.methodFilter().isActive() ? options.methodFilter().resolve(methods) : null;
        int maxFrames = Math.max(1, stacks.maxDepth());
        int[] frames = new int[maxFrames];
        int[] filtered = new int[maxFrames];
        long sum = 0;
        int n = samples.size();
        for (int i = 0; i < n; i++) {
            if (!options.acceptsThread(samples.threadIdAt(i))
                    || !options.acceptsState(samples.threadStateAt(i))) {
                continue;
            }
            if (verdict != null) {
                int depth = stacks.walkInto(samples.stackIdAt(i), frames);
                if (depth <= 0) {
                    continue;
                }
                if (depth > frames.length) {
                    depth = frames.length;
                }
                if (MethodFilter.applyToStack(verdict, frames, depth, filtered) == 0) {
                    continue;
                }
            }
            sum += samples.weightAt(i);
        }
        return sum;
    }

    /**
     * Records a root-to-leaf aggregation key sequence into the tree accumulator.
     *
     * @param stamp 1-based sample sequence stamp used when recursion collapsing revisits an
     *              ancestor node within the same sample, preventing duplicate {@code totalTime}
     *              credits
     */
    static void addPath(Accumulator acc, int[] keyPath, int length, long weight, int stamp,
                        boolean collapse, int[] pathNodes, int[] pathKeys) {
        int node = -1;
        int pathLen = 0;
        for (int f = 0; f < length; f++) {
            int k = keyPath[f];
            if (collapse) {
                // Scan upward toward the root for a matching key; nearest-first hits direct
                // self-recursion in one or two steps
                int hit = -1;
                for (int d = pathLen - 1; d >= 0; d--) {
                    if (pathKeys[d] == k) {
                        hit = d;
                        break;
                    }
                }
                if (hit >= 0) {
                    // Rewind to the matching ancestor and attach subsequent frames from there
                    pathLen = hit + 1;
                    node = pathNodes[hit];
                    continue;
                }
            }
            node = acc.intern(node, k);
            if (acc.stamp(node, stamp)) {
                acc.addTotal(node, weight);
            }
            pathKeys[pathLen] = k;
            pathNodes[pathLen] = node;
            pathLen++;
        }
        if (node >= 0) {
            acc.addSelf(node, weight);
        }
    }

    // ================= Aggregation Key Mapping =================

    /**
     * Precomputed mapping from method IDs to aggregation keys and display labels.
     *
     * <p>Flattening the mapping into an array upfront reduces {@code keyOf} to a single array load
     * across {@code sampleCount * stackDepth} frame lookups.
     */
    static final class KeyMapper {

        /** Null at METHOD level, where the key is the method ID itself. */
        private final int[] keyByMethod;
        /** Null at METHOD level, where display labels come directly from {@link MethodTable}. */
        private final String[] labels;
        private final int keySpace;

        KeyMapper(MethodTable methods, AggregationLevel level) {
            int methodCount = methods.size();
            switch (level) {
                case METHOD -> {
                    keyByMethod = null;
                    labels = null;
                    keySpace = methodCount;
                }
                case CLASS -> {
                    // Class name indices in the string pool are already dense small integers
                    int[] map = new int[methodCount];
                    int max = -1;
                    for (int m = 0; m < methodCount; m++) {
                        map[m] = methods.classNameIndex(m);
                        if (map[m] > max) {
                            max = map[m];
                        }
                    }
                    String[] names = new String[max + 1];
                    for (int m = 0; m < methodCount; m++) {
                        names[map[m]] = methods.dottedClassName(m);
                    }
                    keyByMethod = map;
                    labels = names;
                    keySpace = max + 1;
                }
                case PACKAGE -> {
                    // Package names are not interned in the snapshot string pool; assign dense IDs here
                    int[] map = new int[methodCount];
                    Map<String, Integer> ids = new HashMap<>();
                    String[] names = new String[Math.max(1, methodCount)];
                    int next = 0;
                    for (int m = 0; m < methodCount; m++) {
                        String pkg = methods.packageName(m);
                        Integer id = ids.get(pkg);
                        if (id == null) {
                            id = next++;
                            ids.put(pkg, id);
                            names[id] = pkg.isEmpty() ? "(default package)" : pkg;
                        }
                        map[m] = id;
                    }
                    keyByMethod = map;
                    labels = java.util.Arrays.copyOf(names, next);
                    keySpace = next;
                }
                default -> throw new IllegalArgumentException("Unknown aggregation level: " + level);
            }
        }

        int keyOf(int methodId) {
            return keyByMethod == null ? methodId : keyByMethod[methodId];
        }

        /** Key-to-label lookup table, or null at METHOD level. */
        String[] labelTable() {
            return labels;
        }

        /** Exclusive upper bound on key values, used to size key-indexed arrays. */
        int keySpace() {
            return keySpace;
        }

        /** Display label for {@code key}. */
        String labelOf(MethodTable methods, int key) {
            if (labels == null) {
                return methods.displayName(key);
            }
            String name = labels[key];
            return name == null ? "?" : name;
        }
    }

    // ================= Node Accumulator =================

    /**
     * Mutable Call Tree builder populated during sample scans and frozen via {@link #finish}.
     *
     * <p>Child lookups pack {@code (parent, key)} into a 64-bit integer stored in a linear-probed
     * primitive open-addressed hash table—no Entry objects, linked lists, or boxing.
     */
    static final class Accumulator {

        private int[] parent = new int[64];
        private int[] firstChild = new int[64];
        private int[] nextSibling = new int[64];
        private int[] lastChild = new int[64];
        private int[] key = new int[64];
        private long[] selfTime = new long[64];
        private long[] totalTime = new long[64];
        private long[] sampleCount = new long[64];
        /** Last sample stamp credited to each node to prevent duplicate totalTime updates; 0 means none. */
        private int[] stampOf = new int[64];
        private int count;

        private int[] roots = new int[8];
        private int rootCount;

        private long[] slotKey = new long[1 << 12];
        private int[] slotNode = new int[1 << 12];
        private int mask = (1 << 12) - 1;
        private int used;

        Accumulator() {
            java.util.Arrays.fill(slotNode, -1);
        }

        /** Finds or creates the child of {@code parent} with key {@code k} ({@code parent == -1} for roots). */
        int intern(int parent, int k) {
            long packed = packed(parent, k);
            int slot = hash(packed) & mask;
            while (slotNode[slot] >= 0) {
                if (slotKey[slot] == packed) {
                    return slotNode[slot];
                }
                slot = (slot + 1) & mask;
            }
            int node = newNode(parent, k);
            slotKey[slot] = packed;
            slotNode[slot] = node;
            used++;
            // Keep load factor below 0.6 to avoid linear-probing primary clustering
            if (used * 10 >= (mask + 1) * 6) {
                rehash();
            }
            return node;
        }

        /**
         * Marks {@code node} with {@code sampleStamp}, returning {@code true} if not yet stamped
         * for this sample.
         *
         * <p>Always returns {@code true} when recursion collapsing is disabled; when enabled, a
         * collapsed cycle rewinds to an ancestor and traverses shared segments again, and this
         * stamp suppresses duplicate credits.
         */
        boolean stamp(int node, int sampleStamp) {
            if (stampOf[node] == sampleStamp) {
                return false;
            }
            stampOf[node] = sampleStamp;
            return true;
        }

        void addTotal(int node, long weight) {
            totalTime[node] += weight;
            sampleCount[node]++;
        }

        /**
         * Credits total time together with an explicit invocation count.
         *
         * <p>Sampling uses {@link #addTotal(int, long)} (one sample = count 1), whereas
         * instrumentation records carry exact invocation counts measured at method entry/exit.
         */
        void addTotal(int node, long weight, long count) {
            totalTime[node] += weight;
            sampleCount[node] += count;
        }

        /** Credits invocation count without adding time (used for leaf nodes in instrumentation paths). */
        void addCount(int node, long count) {
            sampleCount[node] += count;
        }

        void addSelf(int node, long weight) {
            selfTime[node] += weight;
        }

        int nodeCount() {
            return count;
        }

        CallTree finish(MethodTable methods, AggregationLevel level, String[] labels) {
            return new CallTree(methods, level, labels,
                    java.util.Arrays.copyOf(parent, count),
                    java.util.Arrays.copyOf(firstChild, count),
                    java.util.Arrays.copyOf(nextSibling, count),
                    java.util.Arrays.copyOf(key, count),
                    java.util.Arrays.copyOf(selfTime, count),
                    java.util.Arrays.copyOf(totalTime, count),
                    java.util.Arrays.copyOf(sampleCount, count),
                    java.util.Arrays.copyOf(roots, rootCount));
        }

        private int newNode(int parentNode, int k) {
            if (count == parent.length) {
                growNodes();
            }
            int node = count++;
            parent[node] = parentNode;
            firstChild[node] = -1;
            nextSibling[node] = -1;
            lastChild[node] = -1;
            key[node] = k;
            selfTime[node] = 0;
            totalTime[node] = 0;
            sampleCount[node] = 0;
            stampOf[node] = 0;
            if (parentNode < 0) {
                if (rootCount == roots.length) {
                    roots = java.util.Arrays.copyOf(roots, roots.length * 2);
                }
                roots[rootCount++] = node;
            } else {
                // Append to tail of parent's child list to preserve encounter order;
                // lastChild is discarded once frozen into CallTree
                int last = lastChild[parentNode];
                if (last < 0) {
                    firstChild[parentNode] = node;
                } else {
                    nextSibling[last] = node;
                }
                lastChild[parentNode] = node;
            }
            return node;
        }

        private void growNodes() {
            int n = parent.length * 2;
            parent = java.util.Arrays.copyOf(parent, n);
            firstChild = java.util.Arrays.copyOf(firstChild, n);
            nextSibling = java.util.Arrays.copyOf(nextSibling, n);
            lastChild = java.util.Arrays.copyOf(lastChild, n);
            key = java.util.Arrays.copyOf(key, n);
            selfTime = java.util.Arrays.copyOf(selfTime, n);
            totalTime = java.util.Arrays.copyOf(totalTime, n);
            sampleCount = java.util.Arrays.copyOf(sampleCount, n);
            stampOf = java.util.Arrays.copyOf(stampOf, n);
        }

        private void rehash() {
            long[] oldKey = slotKey;
            int[] oldNode = slotNode;
            int capacity = (mask + 1) << 1;
            slotKey = new long[capacity];
            slotNode = new int[capacity];
            java.util.Arrays.fill(slotNode, -1);
            mask = capacity - 1;
            for (int i = 0; i < oldNode.length; i++) {
                if (oldNode[i] < 0) {
                    continue;
                }
                int slot = hash(oldKey[i]) & mask;
                while (slotNode[slot] >= 0) {
                    slot = (slot + 1) & mask;
                }
                slotKey[slot] = oldKey[i];
                slotNode[slot] = oldNode[i];
            }
        }

        /** Packs parent and key into a 64-bit integer; {@code parent + 1} maps root (-1) to 0 without sign extension. */
        private static long packed(int parent, int k) {
            return ((long) (parent + 1) << 32) | (k & 0xFFFFFFFFL);
        }

        /**
         * Fibonacci multiplicative hash using upper 32 bits so adjacent small integer IDs spread
         * evenly across hash slots.
         */
        private static int hash(long packedKey) {
            long h = packedKey * 0x9E3779B97F4A7C15L;
            return (int) (h >>> 32) & 0x7FFFFFFF;
        }
    }
}
