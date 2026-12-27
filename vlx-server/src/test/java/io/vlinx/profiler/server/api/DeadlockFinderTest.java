package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.VlxFormat;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link DeadlockFinder}.
 *
 * <p>Covers both true deadlock cycles and false-positive rejection: non-overlapping sequential
 * contention, {@code Object.wait()} events, snapshots lacking owner thread IDs, and transient
 * mid-recording mutual contention that resolved before the recording ended.
 */
class DeadlockFinderTest {

    /** Synthetic wait-for edge: {@code thread} waited {@code duration} from {@code since} for a lock owned by {@code owner}. */
    private record Edge(int thread, int owner, long since, long duration, int type, long monitorIdentity) {
    }

    private static Edge blocked(int thread, int owner, long since, long duration, long monitorIdentity) {
        return new Edge(thread, owner, since, duration, VlxFormat.MONITOR_EVENT_BLOCKED, monitorIdentity);
    }

    private static MonitorEvents events(List<Edge> edges) {
        int n = edges.size();
        long[] time = new long[n];
        int[] type = new int[n];
        int[] thread = new int[n];
        int[] owner = new int[n];
        int[] monClass = new int[n];
        long[] monIdentity = new long[n];
        long[] duration = new long[n];
        int[] stack = new int[n];
        for (int i = 0; i < n; i++) {
            Edge e = edges.get(i);
            time[i] = e.since();
            type[i] = e.type();
            thread[i] = e.thread();
            owner[i] = e.owner();
            monClass[i] = 1;
            monIdentity[i] = e.monitorIdentity();
            duration[i] = e.duration();
            stack[i] = 0;
        }
        return MonitorEvents.of(time, type, thread, owner, monClass, monIdentity, duration, stack);
    }

    @Test
    void findsTwoThreadDeadlockCycle() {
        // Both blocks remain unresolved until recording stop and share the same end timestamp
        List<Edge> edges = new ArrayList<>();
        edges.add(blocked(1, 2, 1_000, 5_200, 100));
        edges.add(blocked(2, 1, 1_200, 5_000, 200));

        List<DeadlockFinder.Cycle> cycles = DeadlockFinder.find(events(edges), 8);

        assertEquals(1, cycles.size());
        assertEquals(2, cycles.get(0).links().size());
        assertTrue(threadsOf(cycles.get(0)).containsAll(List.of(1, 2)));
    }

    @Test
    void findsThreeThreadDeadlockCycle() {
        List<Edge> edges = new ArrayList<>();
        edges.add(blocked(1, 2, 1_000, 9_000, 100));
        edges.add(blocked(2, 3, 1_100, 8_900, 200));
        edges.add(blocked(3, 1, 1_200, 8_800, 300));

        List<DeadlockFinder.Cycle> cycles = DeadlockFinder.find(events(edges), 8);

        assertEquals(1, cycles.size());
        assertEquals(3, cycles.get(0).links().size());
        assertTrue(threadsOf(cycles.get(0)).containsAll(List.of(1, 2, 3)));
    }

    @Test
    void deduplicatesCycleVisitedFromEachParticipatingThread() {
        // A 3-thread cycle is traversed from each edge during scanning but must be reported once
        List<Edge> edges = new ArrayList<>();
        edges.add(blocked(1, 2, 1_000, 9_000, 100));
        edges.add(blocked(2, 3, 1_100, 8_900, 200));
        edges.add(blocked(3, 1, 1_200, 8_800, 300));

        assertEquals(1, DeadlockFinder.find(events(edges), 8).size());
    }

    @Test
    void ignoresResolvedMidRecordingMutualContention() {
        // Transient mid-recording contention that resolved before recording end is lock contention, not a deadlock
        long end = 5_000_000_000L;
        List<Edge> edges = new ArrayList<>();
        edges.add(blocked(1, 2, 1_000_000_000L, 20_000_000L, 100));
        edges.add(blocked(2, 1, 1_005_000_000L, 15_000_000L, 200));
        // Unrelated non-cyclic blocks at recording end establish the recording stop timestamp
        edges.add(blocked(3, 4, 4_000_000_000L, end - 4_000_000_000L, 300));
        edges.add(blocked(5, 6, 4_100_000_000L, end - 4_100_000_000L, 400));

        assertEquals(List.of(), DeadlockFinder.find(events(edges), 8));
    }

    @Test
    void detectsUnresolvedEndOfRecordingMutualContentionAsDeadlock() {
        long end = 5_000_000_000L;
        List<Edge> edges = new ArrayList<>();
        edges.add(blocked(1, 2, 1_000_000_000L, end - 1_000_000_000L, 100));
        edges.add(blocked(2, 1, 1_005_000_000L, end - 1_005_000_000L, 200));

        List<DeadlockFinder.Cycle> cycles = DeadlockFinder.find(events(edges), 8);
        assertEquals(1, cycles.size());
        assertTrue(threadsOf(cycles.get(0)).containsAll(List.of(1, 2)));
    }

    @Test
    void rejectsCycleWhoseEdgesDoNotEndTogether() {
        // Flushed deadlock events share a single clock timestamp; mismatched end timestamps indicate at least one resolved
        long end = 5_000_000_000L;
        List<Edge> edges = new ArrayList<>();
        edges.add(blocked(1, 2, 1_000_000_000L, end - 1_000_000_000L, 100));
        edges.add(blocked(2, 1, 1_005_000_000L, end - 1_005_000_000L - 200_000L, 200));

        assertEquals(List.of(), DeadlockFinder.find(events(edges), 8));
    }

    @Test
    void ignoresNonOverlappingSequentialContention() {
        // Thread 1 finishes waiting for thread 2 before thread 2 starts waiting for thread 1
        List<Edge> edges = new ArrayList<>();
        edges.add(blocked(1, 2, 1_000, 1_000, 100));
        edges.add(blocked(2, 1, 50_000, 1_000, 200));

        assertEquals(List.of(), DeadlockFinder.find(events(edges), 8));
    }

    @Test
    void ignoresMonitorWaitEvents() {
        // Object.wait() releases the monitor while waiting for notification
        List<Edge> edges = new ArrayList<>();
        edges.add(new Edge(1, 2, 1_000, 9_000, VlxFormat.MONITOR_EVENT_WAITED, 100));
        edges.add(new Edge(2, 1, 1_100, 9_000, VlxFormat.MONITOR_EVENT_WAITED, 200));

        assertEquals(List.of(), DeadlockFinder.find(events(edges), 8));
    }

    @Test
    void returnsEmptyWhenSnapshotLacksOwnerInformation() {
        // When ownerThreadId is -1, deadlock detection is unavailable rather than guessed
        List<Edge> edges = new ArrayList<>();
        edges.add(blocked(1, -1, 1_000, 9_000, 0));
        edges.add(blocked(2, -1, 1_100, 9_000, 0));

        MonitorEvents e = events(edges);
        assertEquals(List.of(), DeadlockFinder.find(e, 8));
        assertTrue(!e.hasOwner(), "hasOwner must be false when owner thread IDs were not recorded");
    }

    @Test
    void ignoresSelfWaitEdge() {
        // Intrinsic locks are reentrant; a self-edge indicates malformed event data
        List<Edge> edges = new ArrayList<>();
        edges.add(blocked(1, 1, 1_000, 9_000, 100));

        assertEquals(List.of(), DeadlockFinder.find(events(edges), 8));
    }

    private static List<Integer> threadsOf(DeadlockFinder.Cycle cycle) {
        List<Integer> ids = new ArrayList<>();
        for (DeadlockFinder.Link link : cycle.links()) {
            ids.add(link.threadId());
        }
        return ids;
    }
}
