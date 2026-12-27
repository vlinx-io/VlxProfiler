package io.vlinx.profiler.server.api;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Detects monitor deadlock cycles from recorded monitor contention events.
 *
 * <p>Models a wait-for graph where an event "thread A blocked waiting for a monitor owned by
 * thread B during interval [start, end)" creates a directed edge {@code A -> B}. A cycle among
 * concurrently active edges indicates a deadlock, deduplicated by its set of participating threads.
 *
 * <h2>Only blocks unresolved at the end of the recording qualify</h2>
 *
 * <p>A monitor contention event spans an interval while its {@code ownerThreadId} is sampled at a
 * point in time. Under heavy lock contention, ownership can change within microseconds, so treating
 * transient resolved waits as static wait-for edges produces false cycles (e.g. 120-213 spurious
 * cycles on {@code examples/LockStormApp.java}, which acquires locks in a strict global order).
 *
 * <p>An intrinsic {@code synchronized} deadlock never resolves on its own: every thread on the
 * cycle remains blocked until recording stops. Before flushing a snapshot, the agent synthesizes
 * monitor events for still-blocked threads using a single clock reading, giving them an identical
 * end timestamp at the tail of the recording. Candidate edges must therefore end within
 * {@link #TAIL_SLACK_NANOS} of the latest blocked event end timestamp, all edges in a detected
 * cycle must share the exact same end timestamp, and no two edges in the cycle may reference the
 * same monitor identity.
 *
 * <h2>Required fields</h2>
 *
 * <p>Cycle detection requires {@code ownerThreadId}. When a snapshot records {@code -1} for all
 * owners, this finder returns an empty list and callers check {@link MonitorEvents#hasOwner()} to
 * distinguish "no deadlocks" from "owner data unavailable".
 */
public final class DeadlockFinder {

    /**
     * One edge in a deadlock cycle: {@code threadId} is waiting for a monitor held by {@code waitsForThreadId}.
     *
     * @param sinceNanos    contention start timestamp relative to recording base
     * @param durationNanos contention duration in nanoseconds, or 0 if not recorded
     */
    public record Link(int threadId, int waitsForThreadId, int monitorClassId,
                       long monitorIdentity, long sinceNanos, long durationNanos, int stackId) {
    }

    /** A deadlock cycle whose {@code links} form a closed loop back to the first thread. */
    public record Cycle(long detectedAtNanos, List<Link> links) {
    }

    /**
     * Maximum slack allowed before the latest blocked event end timestamp when identifying blocks
     * that remained unresolved at recording end. Kept small (1 ms) to tolerate a trailing contention
     * event recorded between final thread flushing and table freeze without admitting earlier
     * resolved contention.
     */
    private static final long TAIL_SLACK_NANOS = 1_000_000;

    private DeadlockFinder() {
    }

    public static List<Cycle> find(MonitorEvents events, int threadCount) {
        int n = events.count();
        if (n == 0 || threadCount <= 0 || !events.hasOwner()) {
            return List.of();
        }

        // Represent recording stop time by the latest blocked event end timestamp in the snapshot.
        long recordingEnd = Long.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            if (events.isBlockedAt(i)) {
                recordingEnd = Math.max(recordingEnd, endOf(events, i));
            }
        }

        // Only unresolved monitor-enter blocks with a known owner can form deadlock cycle edges.
        // Object.wait() events voluntarily release the monitor and do not form hold-and-wait cycles.
        List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (!events.isBlockedAt(i)) {
                continue;
            }
            if (endOf(events, i) < recordingEnd - TAIL_SLACK_NANOS) {
                continue;
            }
            int thread = events.threadIdAt(i);
            int owner = events.ownerThreadIdAt(i);
            if (thread < 0 || thread >= threadCount || owner < 0 || owner >= threadCount || owner == thread) {
                continue;
            }
            candidates.add(i);
        }
        if (candidates.size() < 2) {
            return List.of();
        }
        // Sort chronologically because concurrent ring-buffer writes may be slightly out of order
        candidates.sort((a, b) -> Long.compare(events.timeAt(a), events.timeAt(b)));

        // Active outgoing wait edge per thread (Map avoids large arrays when virtual thread IDs are sparse)
        Map<Integer, Integer> activeEvent = new HashMap<>();
        // Min-heap of edge expirations ordered by end timestamp
        PriorityQueue<long[]> expiry = new PriorityQueue<>((a, b) -> Long.compare(a[0], b[0]));

        List<Cycle> cycles = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (int idx : candidates) {
            long start = events.timeAt(idx);
            long end = endOf(events, idx);
            int thread = events.threadIdAt(idx);

            // Expire edges with end <= start so back-to-back intervals sharing a boundary timestamp do not overlap
            while (!expiry.isEmpty() && expiry.peek()[0] <= start) {
                long[] gone = expiry.poll();
                int owner = (int) gone[1];
                Integer current = activeEvent.get(owner);
                if (current != null && current == (int) gone[2]) {
                    activeEvent.remove(owner);
                }
            }
            activeEvent.put(thread, idx);
            expiry.add(new long[]{end, thread, idx});

            List<Integer> path = walk(events, activeEvent, thread, threadCount);
            if (path != null && endsTogether(events, path) && !sharesMonitor(events, path)) {
                Cycle cycle = buildCycle(events, path, start);
                if (seen.add(key(cycle))) {
                    cycles.add(cycle);
                }
            }
        }
        return cycles;
    }

    /** Follows active wait-for edges starting from {@code start}; returns the cycle event indices or {@code null}. */
    private static List<Integer> walk(MonitorEvents events, Map<Integer, Integer> activeEvent,
                                      int start, int threadCount) {
        List<Integer> path = new ArrayList<>(4);
        int cursor = start;
        for (int step = 0; step <= threadCount; step++) {
            Integer event = activeEvent.get(cursor);
            if (event == null) {
                return null;
            }
            path.add(event);
            int next = events.ownerThreadIdAt(event);
            if (next == start) {
                return path;
            }
            if (next < 0 || next >= threadCount) {
                return null;
            }
            cursor = next;
        }
        return null;
    }

    /** Returns the end timestamp of a contention event. */
    private static long endOf(MonitorEvents events, int i) {
        return events.timeAt(i) + Math.max(0, events.durationAt(i));
    }

    /**
     * Returns {@code true} only if all edges on the candidate cycle share the exact same end timestamp,
     * as produced when flushing still-blocked threads at snapshot end.
     */
    private static boolean endsTogether(MonitorEvents events, List<Integer> path) {
        long first = endOf(events, path.get(0));
        for (int e : path) {
            if (endOf(events, e) != first) {
                return false;
            }
        }
        return true;
    }

    /**
     * Rejects candidate cycles where two edges wait on the same monitor identity, because a single
     * monitor has at most one owner at any instant and cannot bridge two distinct cycle hops.
     */
    private static boolean sharesMonitor(MonitorEvents events, List<Integer> path) {
        Set<Long> monitors = new HashSet<>();
        for (int e : path) {
            long id = events.monitorIdentityAt(e);
            if (id != 0 && !monitors.add(id)) {
                return true;
            }
        }
        return false;
    }

    private static Cycle buildCycle(MonitorEvents events, List<Integer> path, long detectedAtNanos) {
        List<Link> links = new ArrayList<>(path.size());
        for (int e : path) {
            links.add(new Link(events.threadIdAt(e), events.ownerThreadIdAt(e),
                    events.monitorClassIdAt(e), events.monitorIdentityAt(e),
                    events.timeAt(e), events.durationAt(e), events.stackIdAt(e)));
        }
        return new Cycle(detectedAtNanos, links);
    }

    /** Canonical deduplication key: sorted participating thread IDs independent of traversal start. */
    private static String key(Cycle cycle) {
        int[] ids = new int[cycle.links().size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = cycle.links().get(i).threadId();
        }
        Arrays.sort(ids);
        return Arrays.toString(ids);
    }
}
