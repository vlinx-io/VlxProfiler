package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.SnapshotComparator.Presence;
import io.vlinx.profiler.snapshot.ProbeEventCursor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ProbeComparator} hot spot and two-level probe tree comparisons, verifying that call
 * count inflation (N+1 queries) is separated from per-call query slowdowns.
 */
class ProbeComparatorTest {

    private static final long MS = 1_000_000L;

    private static final IntPredicate HTTP_IS_SPLIT = id -> id == 1;

    // ---------------- Probe Hot Spots ----------------

    @Test
    void distinguishesNPlusOneCountIncreaseFromSlowQuery() {
        // Before: 1 batch query taking 10 ms
        ProbeFixture before = new ProbeFixture();
        before.add(1 * MS, 0, 10 * MS, "select name from users where id = ?", "");
        // After: 10 loop queries of 1 ms each (identical 10 ms total)
        ProbeFixture after = new ProbeFixture();
        for (int i = 0; i < 10; i++) {
            after.add((10 + i) * MS, 0, 1 * MS, "select name from users where id = ?", "");
        }

        ProbeComparator.GroupDelta d = compare(before, after).get(0);
        assertEquals(0, d.totalDelta(), "Total duration alone hides the change");
        assertEquals(9, d.countDelta(), "Call count rose from 1 to 10");
        assertEquals(10 * MS, d.avgBefore());
        assertEquals(1 * MS, d.avgAfter());
        assertEquals(-9 * MS, d.avgDelta());
        assertEquals(Presence.BOTH, d.presence());
    }

    @Test
    void detectsPerCallSlowdownAtConstantCount() {
        ProbeFixture before = new ProbeFixture();
        ProbeFixture after = new ProbeFixture();
        for (int i = 0; i < 10; i++) {
            before.add((1 + i) * MS, 0, 1 * MS, "select * from orders where city = ?", "");
            after.add((1 + i) * MS, 0, 5 * MS, "select * from orders where city = ?", "");
        }

        ProbeComparator.GroupDelta d = compare(before, after).get(0);
        assertEquals(0, d.countDelta());
        assertEquals(40 * MS, d.totalDelta());
        assertEquals(4 * MS, d.avgDelta());
    }

    @Test
    void preservesOneSidedPayloadsWithPresenceTag() {
        ProbeFixture before = new ProbeFixture();
        before.add(1 * MS, 0, 3 * MS, "select from old_table", "");
        ProbeFixture after = new ProbeFixture();
        after.add(1 * MS, 0, 8 * MS, "select from new_table", "");

        List<ProbeComparator.GroupDelta> deltas = compare(before, after);
        assertEquals(2, deltas.size());
        assertEquals("select from new_table", deltas.get(0).payload());
        assertEquals(Presence.AFTER_ONLY, deltas.get(0).presence());
        assertEquals(0, deltas.get(0).totalBefore());
        assertEquals(8 * MS, deltas.get(0).totalAfter());

        assertEquals(Presence.BEFORE_ONLY, deltas.get(1).presence());
        assertEquals(3 * MS, deltas.get(1).totalBefore());
        assertEquals(0, deltas.get(1).totalAfter());
    }

    @Test
    void sortsByAbsoluteTotalDurationDeltaDescending() {
        ProbeFixture before = new ProbeFixture();
        before.add(1 * MS, 0, 10 * MS, "small-change", "");
        before.add(2 * MS, 0, 10 * MS, "large-change", "");
        before.add(3 * MS, 0, 10 * MS, "faster", "");
        ProbeFixture after = new ProbeFixture();
        after.add(1 * MS, 0, 12 * MS, "small-change", "");
        after.add(2 * MS, 0, 50 * MS, "large-change", "");
        after.add(3 * MS, 0, 1 * MS, "faster", "");

        List<ProbeComparator.GroupDelta> deltas = compare(before, after);
        assertEquals("large-change", deltas.get(0).payload());
        assertEquals("faster", deltas.get(1).payload(), "9 ms speedup ranks second by magnitude");
        assertEquals("small-change", deltas.get(2).payload());
    }

    @Test
    void resolvesProbeDisplayNameFromEitherSnapshotMap() {
        ProbeFixture before = new ProbeFixture();
        before.add(1 * MS, 0, 3 * MS, "select 1", "");
        ProbeFixture after = new ProbeFixture();
        after.add(1 * MS, 0, 4 * MS, "select 1", "");

        List<ProbeComparator.GroupDelta> deltas = ProbeComparator.compareHotSpots(
                groupsOf(before), groupsOf(after),
                Map.of("select 1", "JDBC"), Map.of());
        assertEquals("JDBC", deltas.get(0).probeName());

        List<ProbeComparator.GroupDelta> other = ProbeComparator.compareHotSpots(
                groupsOf(before), groupsOf(after), Map.of(), Map.of("select 1", "JDBC"));
        assertEquals("JDBC", other.get(0).probeName());
    }

    @Test
    void returnsEmptyListWhenBothInputsAreEmpty() {
        assertTrue(ProbeComparator.compareHotSpots(List.of(), List.of()).isEmpty());
    }

    // ---------------- Two-Level Probe Tree ----------------

    @Test
    void pairsTwoLevelTreeBySplitAndNestedSql() {
        ProbeFixture before = new ProbeFixture();
        before.add(1 * MS, 1, 50 * MS, "GET /orders", "");
        before.add(2 * MS, 0, 10 * MS, "select from orders", "GET /orders");
        ProbeFixture after = new ProbeFixture();
        after.add(1 * MS, 1, 90 * MS, "GET /orders", "");
        after.add(2 * MS, 0, 40 * MS, "select from orders", "GET /orders");

        ProbeComparator.NodeDelta root = compareTrees(before, after, 0);
        assertEquals(1, root.children().size());
        ProbeComparator.NodeDelta split = root.children().get(0);
        assertEquals("GET /orders", split.label());
        assertEquals(40 * MS, split.totalDelta());
        assertEquals(30 * MS, split.nestedNanosDelta());
        assertEquals(Presence.BOTH, split.presence());

        assertEquals(1, split.children().size());
        assertEquals("select from orders", split.children().get(0).label());
        assertEquals(30 * MS, split.children().get(0).totalDelta());

        assertEquals(50 * MS, root.totalBefore());
        assertEquals(90 * MS, root.totalAfter());
    }

    @Test
    void isolatesSameSqlUnderDifferentSplits() {
        ProbeFixture before = new ProbeFixture();
        before.add(1 * MS, 1, 20 * MS, "GET /a", "");
        before.add(2 * MS, 0, 10 * MS, "select 1", "GET /a");
        before.add(3 * MS, 1, 20 * MS, "GET /b", "");
        before.add(4 * MS, 0, 10 * MS, "select 1", "GET /b");
        ProbeFixture after = new ProbeFixture();
        after.add(1 * MS, 1, 20 * MS, "GET /a", "");
        after.add(2 * MS, 0, 10 * MS, "select 1", "GET /a");
        after.add(3 * MS, 1, 60 * MS, "GET /b", "");
        after.add(4 * MS, 0, 50 * MS, "select 1", "GET /b");

        ProbeComparator.NodeDelta root = compareTrees(before, after, 0);
        ProbeComparator.NodeDelta b = childNamed(root, "GET /b");
        assertEquals(40 * MS, childNamed(b, "select 1").totalDelta());
        assertEquals(0, childNamed(childNamed(root, "GET /a"), "select 1").totalDelta(),
                "Unchanged endpoint must not inherit /b's delta");
    }

    @Test
    void propagatesPresenceToChildrenOfOneSidedSplit() {
        ProbeFixture before = new ProbeFixture();
        before.add(1 * MS, 1, 10 * MS, "GET /old", "");
        before.add(2 * MS, 0, 5 * MS, "select old", "GET /old");
        ProbeFixture after = new ProbeFixture();
        after.add(1 * MS, 1, 30 * MS, "GET /new", "");
        after.add(2 * MS, 0, 20 * MS, "select new", "GET /new");

        ProbeComparator.NodeDelta root = compareTrees(before, after, 0);
        ProbeComparator.NodeDelta gone = childNamed(root, "GET /old");
        assertEquals(Presence.BEFORE_ONLY, gone.presence());
        assertEquals(Presence.BEFORE_ONLY, gone.children().get(0).presence());

        ProbeComparator.NodeDelta fresh = childNamed(root, "GET /new");
        assertEquals(Presence.AFTER_ONLY, fresh.presence());
        assertEquals(Presence.AFTER_ONLY, fresh.children().get(0).presence());
    }

    @Test
    void pruningUsesMaxOfOuterAndNestedDuration() {
        ProbeFixture before = new ProbeFixture();
        before.add(1 * MS, 1, 1 * MS, "GET /async", "");
        before.add(2 * MS, 0, 100 * MS, "select heavy", "GET /async");
        before.add(3 * MS, 1, 1 * MS, "GET /tiny", "");
        ProbeFixture after = new ProbeFixture();
        after.add(1 * MS, 1, 1 * MS, "GET /async", "");
        after.add(2 * MS, 0, 100 * MS, "select heavy", "GET /async");
        after.add(3 * MS, 1, 1 * MS, "GET /tiny", "");

        ProbeComparator.NodeDelta root = compareTrees(before, after, 50 * MS);
        assertEquals(1, root.children().size(), "Async endpoint with 100 ms nested SQL survives pruning");
        assertEquals("GET /async", root.children().get(0).label());
    }

    @Test
    void zeroMinNanosDisablesPruning() {
        ProbeFixture before = new ProbeFixture();
        before.add(1 * MS, 1, 1, "GET /tiny", "");
        ProbeComparator.NodeDelta root = compareTrees(before, new ProbeFixture(), 0);
        assertEquals(1, root.children().size());
    }

    // ---------------- Helpers ----------------

    private static List<ProbeComparator.GroupDelta> compare(ProbeFixture before,
                                                            ProbeFixture after) {
        return ProbeComparator.compareHotSpots(groupsOf(before), groupsOf(after));
    }

    private static List<ProbeHotSpots.Group> groupsOf(ProbeFixture fixture) {
        ProbeEventCursor events = fixture.build();
        return ProbeHotSpots.byPayloadText(events, -1, "", ProbeHotSpots.Sort.TOTAL).groups();
    }

    private static ProbeComparator.NodeDelta compareTrees(ProbeFixture before, ProbeFixture after,
                                                          long minNanos) {
        return ProbeComparator.compareTrees(
                ProbeCallTree.build(before.build(), HTTP_IS_SPLIT),
                ProbeCallTree.build(after.build(), HTTP_IS_SPLIT), minNanos);
    }

    private static ProbeComparator.NodeDelta childNamed(ProbeComparator.NodeDelta parent,
                                                        String label) {
        for (ProbeComparator.NodeDelta node : parent.children()) {
            if (node.label().equals(label)) {
                return node;
            }
        }
        throw new AssertionError("Child '" + label + "' not found under " + parent.label());
    }
}
