package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.ProbeEventCursor;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.StringPool;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory builder for synthetic {@link ProbeEventCursor} fixtures in engine unit tests.
 *
 * <p>Interns strings identically to {@code SnapshotWriter} so index-based grouping and text-based
 * grouping see the same deduplicated string pool without round-tripping through disk files.
 */
final class ProbeFixture {

    private final List<String> strings = new ArrayList<>(List.of(""));
    private final Map<String, Integer> index = new HashMap<>();

    private final List<Long> timeNanos = new ArrayList<>();
    private final List<Integer> probeId = new ArrayList<>();
    private final List<Integer> threadId = new ArrayList<>();
    private final List<Integer> stackId = new ArrayList<>();
    private final List<Long> durationNanos = new ArrayList<>();
    private final List<Integer> payloadIdx = new ArrayList<>();
    private final List<Integer> splitIdx = new ArrayList<>();
    private final List<Integer> flags = new ArrayList<>();

    /** Shares method table and stack tree construction with {@link CpuFixture}. */
    private final CpuFixture code = new CpuFixture();

    /** Appends an event; pass an empty {@code split} when outside any endpoint. */
    ProbeFixture add(long time, int probe, long duration, String payload, String split,
                     boolean threw) {
        return add(time, probe, duration, payload, split, threw, 0, -1);
    }

    /**
     * Appends an event carrying a call stack.
     *
     * @param stack stack ID returned by {@link #stack(int...)}, or {@code -1} for no stack
     */
    ProbeFixture addWithStack(long time, int probe, long duration, String payload, String split,
                              int thread, int stack) {
        return add(time, probe, duration, payload, split, false, thread, stack);
    }

    private ProbeFixture add(long time, int probe, long duration, String payload, String split,
                             boolean threw, int thread, int stack) {
        timeNanos.add(time);
        probeId.add(probe);
        threadId.add(thread);
        stackId.add(stack);
        durationNanos.add(duration);
        payloadIdx.add(intern(payload));
        splitIdx.add(intern(split));
        flags.add(threw ? ProbeEventCursor.FLAG_THREW : 0);
        return this;
    }

    /** Registers a method written in dotted {@code com.example.Foo.bar} form. */
    int method(String dottedName) {
        return code.method(dottedName);
    }

    /** Registers a stack path ordered <b>root-to-leaf</b>. */
    int stack(int... rootFirstMethods) {
        return code.stack(rootFirstMethods);
    }

    MethodTable methods() {
        return code.methods();
    }

    StackTree stacks() {
        return code.stacks();
    }

    ProbeFixture add(long time, int probe, long duration, String payload, String split) {
        return add(time, probe, duration, payload, split, false);
    }

    /**
     * Appends an event referencing a raw string-pool index directly, used to simulate non-deduped
     * duplicate strings in malformed snapshots.
     */
    ProbeFixture addRaw(long time, int probe, long duration, int payload, String split) {
        timeNanos.add(time);
        probeId.add(probe);
        threadId.add(0);
        stackId.add(-1);
        durationNanos.add(duration);
        payloadIdx.add(payload);
        splitIdx.add(intern(split));
        flags.add(0);
        return this;
    }

    /** Appends {@code value} to the string pool without deduplicating and returns its new index. */
    int addDuplicateString(String value) {
        strings.add(value);
        return strings.size() - 1;
    }

    private int intern(String value) {
        if (value == null || value.isEmpty()) {
            return 0;
        }
        Integer existing = index.get(value);
        if (existing != null) {
            return existing;
        }
        strings.add(value);
        int idx = strings.size() - 1;
        index.put(value, idx);
        return idx;
    }

    ProbeEventCursor build() {
        int n = timeNanos.size();
        long[] time = new long[n];
        int[] probe = new int[n];
        int[] thread = new int[n];
        int[] stack = new int[n];
        long[] duration = new long[n];
        int[] payload = new int[n];
        long[] control = new long[n];
        int[] flag = new int[n];
        int[] split = new int[n];
        for (int i = 0; i < n; i++) {
            time[i] = timeNanos.get(i);
            probe[i] = probeId.get(i);
            thread[i] = threadId.get(i);
            duration[i] = durationNanos.get(i);
            payload[i] = payloadIdx.get(i);
            control[i] = -1;
            // Events without an explicit stack ID are flagged with FLAG_NO_STACK rather than stack 0.
            int id = stackId.get(i);
            stack[i] = id < 0 ? 0 : id;
            flag[i] = id < 0 ? flags.get(i) | ProbeEventCursor.FLAG_NO_STACK : flags.get(i);
            split[i] = splitIdx.get(i);
        }
        return new ProbeEventCursor(new StringPool(strings.toArray(new String[0])),
                time, probe, thread, stack, duration, payload, control, flag, split);
    }
}
