package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.ProbeEventCursor;
import org.junit.jupiter.api.Test;

import java.util.function.IntPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ProbeCallTree} two-level split-and-payload aggregation.
 */
class ProbeCallTreeTest {

    private static final long MS = 1_000_000L;

    /** Probe 0 is JDBC; probe 1 is HTTP (splitting probe). */
    private static final IntPredicate HTTP_IS_SPLIT = id -> id == 1;

    /**
     * Two endpoints, three SQL templates (one shared across both endpoints, one outside any
     * endpoint). {@code GET /reports/top} takes 100 ms across 2 requests while its nested SQL takes
     * 82 ms, leaving 18 ms of non-SQL request processing.
     */
    private static ProbeEventCursor sample() {
        ProbeFixture f = new ProbeFixture();
        for (int i = 0; i < 2; i++) {
            f.add((10 + i) * MS, 0, 40 * MS, "select count(*) from orders", "GET /reports/top");
            f.add((11 + i) * MS, 0, 1 * MS, "select name from users where id = ?",
                    "GET /reports/top");
            f.add((10 + i) * MS, 1, 50 * MS, "GET /reports/top", "");
        }
        for (int i = 0; i < 10; i++) {
            f.add((20 + i) * MS, 0, 2 * MS, "select amount from orders where id = ?",
                    "GET /orders/{}");
            f.add((21 + i) * MS, 0, 1 * MS, "select name from users where id = ?",
                    "GET /orders/{}");
            f.add((20 + i) * MS, 1, 12 * MS, "GET /orders/{}", "");
        }
        // Startup data seeding SQL outside any HTTP endpoint
        f.add(1 * MS, 0, 7 * MS, "insert into orders values (?)", "");
        return f.build();
    }

    @Test
    void splitDurationMeasuresOuterRequestRatherThanNestedSum() {
        ProbeCallTree.Tree tree = ProbeCallTree.build(sample(), HTTP_IS_SPLIT);
        ProbeCallTree.Node report = splitNamed(tree, "GET /reports/top");

        assertEquals(2, report.count(), "2 outer requests");
        assertEquals(100 * MS, report.totalNanos(), "2 requests * 50 ms each");
        assertEquals(82 * MS, report.nestedNanos(), "Nested SQL is 2*40 + 2*1 ms");
        assertEquals(4, report.nestedCount());
        assertTrue(report.totalNanos() > report.nestedNanos(),
                "18 ms spent outside SQL remains visible when request and nested durations are separate");
    }

    @Test
    void sharedSqlIsAttributedSeparatelyPerSplit() {
        ProbeCallTree.Tree tree = ProbeCallTree.build(sample(), HTTP_IS_SPLIT);
        String shared = "select name from users where id = ?";

        assertEquals(2, childNamed(splitNamed(tree, "GET /reports/top"), shared).count());
        assertEquals(10, childNamed(splitNamed(tree, "GET /orders/{}"), shared).count());
    }

    @Test
    void childrenAreSortedByTotalDurationDescending() {
        ProbeCallTree.Node report =
                splitNamed(ProbeCallTree.build(sample(), HTTP_IS_SPLIT), "GET /reports/top");
        assertEquals("select count(*) from orders", report.children().get(0).label(),
                "80 ms query ranks ahead of 2 ms query");
        assertEquals(2, report.children().size());
    }

    @Test
    void unattributedEventsGroupUnderOutsideRoot() {
        ProbeCallTree.Tree tree = ProbeCallTree.build(sample(), HTTP_IS_SPLIT);
        ProbeCallTree.Node outside = tree.outside();
        assertNotNull(outside, "Unattributed startup SQL must appear under fallback root");
        assertEquals(ProbeCallTree.OUTSIDE, outside.label());
        assertEquals(1, outside.nestedCount());
        assertEquals(7 * MS, outside.nestedNanos());
        assertEquals(0, outside.count(), "Fallback root has no outer request events of its own");

        assertEquals(2, tree.splits().size(), "Two HTTP endpoints; fallback node is not counted as a split");
        assertEquals(3, tree.roots().size(), "Fallback node is appended last in roots()");
        assertEquals(ProbeCallTree.OUTSIDE, tree.roots().get(2).label());
    }

    @Test
    void omitsOutsideNodeWhenEveryEventBelongsToASplit() {
        ProbeFixture f = new ProbeFixture();
        f.add(1 * MS, 1, 10 * MS, "GET /a", "");
        f.add(2 * MS, 0, 3 * MS, "select 1", "GET /a");
        ProbeCallTree.Tree tree = ProbeCallTree.build(f.build(), HTTP_IS_SPLIT);

        assertNull(tree.outside());
        assertEquals(1, tree.roots().size());
    }

    @Test
    void placesAllEventsUnderOutsideWhenNoSplitProbeIsActive() {
        ProbeFixture f = new ProbeFixture();
        f.add(1 * MS, 0, 3 * MS, "select 1", "");
        f.add(2 * MS, 0, 5 * MS, "select 2", "");
        ProbeCallTree.Tree tree = ProbeCallTree.build(f.build(), id -> false);

        assertFalse(tree.hasSplits());
        assertTrue(tree.splits().isEmpty());
        assertNotNull(tree.outside());
        assertEquals(8 * MS, tree.outside().nestedNanos());
        assertEquals(2, tree.outside().children().size());
    }

    @Test
    void fallsBackToOutsideWhenSplitEventItselfWasNotRecorded() {
        ProbeFixture f = new ProbeFixture();
        f.add(1 * MS, 0, 3 * MS, "select 1", "GET /a");
        ProbeCallTree.Tree tree = ProbeCallTree.build(f.build(), HTTP_IS_SPLIT);

        assertTrue(tree.splits().isEmpty());
        assertNotNull(tree.outside(), "Orphan split events must fall back rather than disappear");
        assertEquals(1, tree.outside().nestedCount());
    }

    @Test
    void emptyCursorProducesEmptyTree() {
        ProbeCallTree.Tree tree = ProbeCallTree.build(new ProbeFixture().build(), HTTP_IS_SPLIT);
        assertTrue(tree.roots().isEmpty());
        assertNull(tree.outside());
        assertFalse(tree.hasSplits());
    }

    private static ProbeCallTree.Node splitNamed(ProbeCallTree.Tree tree, String name) {
        for (ProbeCallTree.Node node : tree.splits()) {
            if (node.label().equals(name)) {
                return node;
            }
        }
        throw new AssertionError("Split not found in tree: " + name);
    }

    private static ProbeCallTree.Node childNamed(ProbeCallTree.Node parent, String label) {
        for (ProbeCallTree.Node node : parent.children()) {
            if (node.label().equals(label)) {
                return node;
            }
        }
        throw new AssertionError("Child '" + label + "' not found under " + parent.label());
    }
}
