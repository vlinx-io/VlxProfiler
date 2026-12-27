package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.snapshot.AllocSampleCursor;
import io.vlinx.profiler.snapshot.ByteReader;
import io.vlinx.profiler.snapshot.CpuSampleCursor;

import io.vlinx.profiler.snapshot.ThreadTable;

/**
 * Per-thread aggregated metrics computed in a single pass over samples and contention events.
 *
 * <p>The {@code THREADS} table stores only thread names, groups, start timestamps, and flags;
 * CPU time, allocations, monitor contention, and state transitions live in the sample and event
 * sections. Aggregating them once and caching in the session avoids rescanning every cursor per column.
 *
 * <p>{@code state} reflects the last recorded thread state. Because {@code THREAD_STATES} records
 * only state transitions, threads without state records remain {@link #STATE_UNKNOWN} ({@code -1})
 * rather than defaulting to {@code RUNNABLE}.
 */
public final class ThreadFacts {

    /** Unknown thread state when the snapshot contains no state records for the thread. */
    public static final int STATE_UNKNOWN = -1;

    private final ThreadTable table;
    private final long[] cpuNanos;
    private final int[] cpuSamples;
    private final long[] allocBytes;
    private final int[] blockedCount;
    private final int[] waitedCount;
    private final long[] blockedNanos;
    private final long[] lastSeenNanos;
    private final int[] state;
    private final ThreadStates states;

    private ThreadFacts(ThreadTable table, ThreadStates states, int n) {
        this.table = table;
        this.states = states;
        this.cpuNanos = new long[n];
        this.cpuSamples = new int[n];
        this.allocBytes = new long[n];
        this.blockedCount = new int[n];
        this.waitedCount = new int[n];
        this.blockedNanos = new long[n];
        this.lastSeenNanos = new long[n];
        this.state = new int[n];
    }

    public static ThreadFacts of(Session session) {
        return session.cached("threads.facts", () -> {
            ThreadTable table = session.reader().threads();
            ThreadStates states = ThreadStates.read(session);
            ThreadFacts facts = new ThreadFacts(table, states, table.size());
            java.util.Arrays.fill(facts.state, STATE_UNKNOWN);
            java.util.Arrays.fill(facts.lastSeenNanos, -1);

            CpuSampleCursor cpu = session.reader().cpuSamples();
            for (int i = 0, n = cpu.size(); i < n; i++) {
                int id = cpu.threadIdAt(i);
                if (!facts.valid(id)) {
                    continue;
                }
                facts.cpuNanos[id] += cpu.weightAt(i);
                facts.cpuSamples[id]++;
                facts.lastSeenNanos[id] = Math.max(facts.lastSeenNanos[id], cpu.timeAt(i));
            }

            AllocSampleCursor alloc = session.reader().allocSamples();
            for (int i = 0, n = alloc.count(); i < n; i++) {
                int id = alloc.threadIdAt(i);
                if (!facts.valid(id)) {
                    continue;
                }
                facts.allocBytes[id] += alloc.scaledBytesAt(i);
                facts.lastSeenNanos[id] = Math.max(facts.lastSeenNanos[id], alloc.timeAt(i));
            }

            MonitorEvents monitors = MonitorEvents.of(session);
            for (int i = 0, m = monitors.count(); i < m; i++) {
                int id = monitors.threadIdAt(i);
                if (!facts.valid(id)) {
                    continue;
                }
                if (monitors.isBlockedAt(i)) {
                    facts.blockedCount[id]++;
                    facts.blockedNanos[id] += monitors.durationAt(i);
                } else {
                    facts.waitedCount[id]++;
                }
                facts.lastSeenNanos[id] = Math.max(facts.lastSeenNanos[id], monitors.timeAt(i));
            }

            // State transitions are appended chronologically, so scanning forward leaves the latest state.
            for (int i = 0, n = states.count(); i < n; i++) {
                int id = states.threadIdAt(i);
                if (facts.valid(id)) {
                    facts.state[id] = states.stateAt(i);
                    facts.lastSeenNanos[id] = Math.max(facts.lastSeenNanos[id], states.timeAt(i));
                }
            }
            return facts;
        });
    }

    private boolean valid(int threadId) {
        return threadId >= 0 && threadId < cpuNanos.length;
    }

    public ThreadTable table() {
        return table;
    }

    public ThreadStates states() {
        return states;
    }

    public int size() {
        return cpuNanos.length;
    }

    /** Estimated CPU time for this thread: sum of weights across all its CPU samples. */
    public long cpuNanos(int threadId) {
        return cpuNanos[threadId];
    }

    public int cpuSamples(int threadId) {
        return cpuSamples[threadId];
    }

    public long allocBytes(int threadId) {
        return allocBytes[threadId];
    }

    public int blockedCount(int threadId) {
        return blockedCount[threadId];
    }

    public int waitedCount(int threadId) {
        return waitedCount[threadId];
    }

    public long blockedNanos(int threadId) {
        return blockedNanos[threadId];
    }

    /** Latest timestamp at which this thread appeared in any sample or event, or -1 if never seen. */
    public long lastSeenNanos(int threadId) {
        return lastSeenNanos[threadId];
    }

    /** Last recorded thread state, or {@link #STATE_UNKNOWN} if none was recorded. */
    public int state(int threadId) {
        return state[threadId];
    }

    /**
     * Decoded {@code THREAD_STATES} section containing thread state transitions.
     *
     * <p>Reads raw bytes directly per section 3.10 of {@code docs/snapshot-format.md}. Returns an
     * empty instance ({@link #count()} == 0) when the section is absent or empty.
     */
    public static final class ThreadStates {

        private static final ThreadStates EMPTY = new ThreadStates(new long[0], new int[0], new int[0]);

        private final long[] timeNanos;
        private final int[] threadId;
        private final int[] state;

        private ThreadStates(long[] timeNanos, int[] threadId, int[] state) {
            this.timeNanos = timeNanos;
            this.threadId = threadId;
            this.state = state;
        }

        static ThreadStates read(Session session) {
            byte[] raw = session.reader().rawSection(VlxFormat.SECTION_THREAD_STATES);
            if (raw == null || raw.length == 0) {
                return EMPTY;
            }
            ByteReader in = new ByteReader(raw);
            int count = in.varintAsInt();
            if (count <= 0) {
                return EMPTY;
            }
            long[] times = new long[count];
            int[] threads = new int[count];
            int[] states = new int[count];
            long time = 0;
            int n = 0;
            for (int i = 0; i < count && in.hasRemaining(); i++) {
                time += in.varint();
                times[n] = time;
                threads[n] = in.varintAsInt();
                states[n] = in.varintAsInt();
                n++;
            }
            if (n != count) {
                times = java.util.Arrays.copyOf(times, n);
                threads = java.util.Arrays.copyOf(threads, n);
                states = java.util.Arrays.copyOf(states, n);
            }
            return new ThreadStates(times, threads, states);
        }

        public int count() {
            return timeNanos.length;
        }

        public long timeAt(int i) {
            return timeNanos[i];
        }

        public int threadIdAt(int i) {
            return threadId[i];
        }

        public int stateAt(int i) {
            return state[i];
        }
    }
}
