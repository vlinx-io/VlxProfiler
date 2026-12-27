package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.StringPool;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory CPU sample builder for unit-testing CPU analysis views without writing snapshot files.
 *
 * <p>Constructs {@link MethodTable}, {@link StackTree}, and {@link CpuSampleCursor} directly in
 * memory so tests can express fine-grained sample sequences fast and concisely.
 */
final class CpuFixture {

    private final List<String> strings = new ArrayList<>();
    private final Map<String, Integer> stringIds = new HashMap<>();
    private final List<int[]> methodRows = new ArrayList<>();
    private final Map<String, Integer> methodIds = new HashMap<>();

    private final List<Integer> stackParent = new ArrayList<>();
    private final List<Integer> stackMethod = new ArrayList<>();
    private final Map<Long, Integer> stackIds = new HashMap<>();

    private final List<long[]> samples = new ArrayList<>();

    /** Registers a method written in dotted form such as {@code com.example.Foo.bar}. */
    int method(String dottedName) {
        Integer existing = methodIds.get(dottedName);
        if (existing != null) {
            return existing;
        }
        int lastDot = dottedName.lastIndexOf('.');
        String cls = lastDot < 0 ? "" : dottedName.substring(0, lastDot).replace('.', '/');
        String name = lastDot < 0 ? dottedName : dottedName.substring(lastDot + 1);
        int id = methodRows.size();
        methodRows.add(new int[]{intern(cls), intern(name), intern("()V"), intern("X.java"), 0});
        methodIds.put(dottedName, id);
        return id;
    }

    /** Registers a call stack ordered from <b>root (stack bottom)</b> to leaf (stack top). */
    int stack(int... rootFirstMethods) {
        int node = -1;
        for (int m : rootFirstMethods) {
            long key = ((long) (node + 1) << 32) | (m & 0xFFFFFFFFL);
            Integer existing = stackIds.get(key);
            if (existing != null) {
                node = existing;
                continue;
            }
            int id = stackParent.size();
            stackParent.add(node);
            stackMethod.add(m);
            stackIds.put(key, id);
            node = id;
        }
        return node;
    }

    /** Appends a RUNNABLE sample with timestamp and weight in nanoseconds. */
    CpuFixture sample(long timeNanos, int threadId, int stackId, long weightNanos) {
        samples.add(new long[]{timeNanos, threadId, stackId, VlxFormat.THREAD_STATE_RUNNABLE, weightNanos});
        return this;
    }

    CpuFixture sample(long timeNanos, int threadId, int stackId, long weightNanos, int threadState) {
        samples.add(new long[]{timeNanos, threadId, stackId, threadState, weightNanos});
        return this;
    }

    MethodTable methods() {
        int n = methodRows.size();
        int[] cls = new int[n];
        int[] name = new int[n];
        int[] sig = new int[n];
        int[] file = new int[n];
        int[] flags = new int[n];
        for (int i = 0; i < n; i++) {
            int[] row = methodRows.get(i);
            cls[i] = row[0];
            name[i] = row[1];
            sig[i] = row[2];
            file[i] = row[3];
            flags[i] = row[4];
        }
        return new MethodTable(new StringPool(strings.toArray(new String[0])), cls, name, sig, file, flags);
    }

    StackTree stacks() {
        int n = stackParent.size();
        int[] parent = new int[n];
        int[] method = new int[n];
        int[] line = new int[n];
        int[] bci = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = stackParent.get(i);
            method[i] = stackMethod.get(i);
            line[i] = -1;
            bci[i] = -1;
        }
        return new StackTree(parent, method, line, bci);
    }

    CpuSampleCursor samples() {
        int n = samples.size();
        long[] time = new long[n];
        int[] thread = new int[n];
        int[] stack = new int[n];
        byte[] state = new byte[n];
        long[] weight = new long[n];
        for (int i = 0; i < n; i++) {
            long[] row = samples.get(i);
            time[i] = row[0];
            thread[i] = (int) row[1];
            stack[i] = (int) row[2];
            state[i] = (byte) row[3];
            weight[i] = row[4];
        }
        return new CpuSampleCursor(time, thread, stack, state, weight);
    }

    CallTree tree(CallTreeOptions options) {
        CallTree tree = new CallTreeBuilder(methods(), stacks()).build(samples(), options);
        tree.sortChildren(options.metric());
        return tree;
    }

    private int intern(String value) {
        Integer existing = stringIds.get(value);
        if (existing != null) {
            return existing;
        }
        int id = strings.size();
        strings.add(value);
        stringIds.put(value, id);
        return id;
    }

    /** Finds a node in {@code tree} by display label, or returns -1 if absent. */
    static int nodeOf(CallTree tree, String label) {
        for (int n = 0; n < tree.nodeCount(); n++) {
            if (tree.label(n).equals(label)) {
                return n;
            }
        }
        return -1;
    }

    /** Counts how many nodes in {@code tree} match {@code label}. */
    static int countOf(CallTree tree, String label) {
        int c = 0;
        for (int n = 0; n < tree.nodeCount(); n++) {
            if (tree.label(n).equals(label)) {
                c++;
            }
        }
        return c;
    }

    static List<String> labels(CallTree tree) {
        List<String> out = new ArrayList<>();
        for (int n = 0; n < tree.nodeCount(); n++) {
            out.add(tree.label(n));
        }
        return out;
    }
}
