package io.vlinx.profiler.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ProbeBacktrace} inverted call tree aggregation for a probe payload issued from
 * multiple call sites.
 */
class ProbeBacktraceTest {

    private static final long MS = 1_000_000L;

    private static final String SQL = "select * from orders where id = ?";

    /**
     * Same SQL issued from two callers: 3 times from a list controller and 2 times from an export
     * job, sharing the leaf {@code Statement.execute} frame and diverging above {@code OrderRepository}.
     */
    private static ProbeFixture twoCallers() {
        ProbeFixture f = new ProbeFixture();
        int execute = f.method("java.sql.Statement.execute");
        int repo = f.method("com.example.OrderRepository.findById");
        int listController = f.method("com.example.OrderController.list");
        int exportJob = f.method("com.example.ExportJob.run");

        // stack() arguments are ordered root-to-leaf
        int fromList = f.stack(listController, repo, execute);
        int fromExport = f.stack(exportJob, repo, execute);

        for (int i = 0; i < 3; i++) {
            f.addWithStack((10 + i) * MS, 0, 10 * MS, SQL, "GET /orders", 0, fromList);
        }
        for (int i = 0; i < 2; i++) {
            f.addWithStack((30 + i) * MS, 0, 25 * MS, SQL, "", 1, fromExport);
        }
        return f;
    }

    /** Both calling paths appear in the inverted tree branching from a shared root. */
    @Test
    void bothCallPathsShowUp() {
        ProbeFixture f = twoCallers();
        ProbeBacktrace.Result result = ProbeBacktrace.build(f.build(), f.methods(), f.stacks(),
                -1, "", SQL);
        CallTree tree = result.tree();

        // Both callers share the same leaf frame, so there is a single root.
        assertEquals(1, tree.roots().length);
        assertEquals("java.sql.Statement.execute()", tree.label(tree.roots()[0]));

        int repo = CpuFixture.nodeOf(tree, "com.example.OrderRepository.findById()");
        assertTrue(repo >= 0, "Repository caller frame must be present");
        assertEquals(2, tree.childCountOf(repo), "Each upstream caller forms a distinct branch");

        assertTrue(CpuFixture.nodeOf(tree, "com.example.OrderController.list()") >= 0);
        assertTrue(CpuFixture.nodeOf(tree, "com.example.ExportJob.run()") >= 0);
    }

    /** Branch counts and durations sum to the group total. */
    @Test
    void branchesSumUpToTheGroupTotal() {
        ProbeFixture f = twoCallers();
        ProbeBacktrace.Result result = ProbeBacktrace.build(f.build(), f.methods(), f.stacks(),
                -1, "", SQL);
        CallTree tree = result.tree();

        assertEquals(5, result.eventCount());
        assertEquals(3 * 10 * MS + 2 * 25 * MS, result.totalNanos());
        assertEquals(0, result.noStackCount());

        int root = tree.roots()[0];
        assertEquals(result.totalNanos(), tree.totalTime(root), "Root total time equals group total");
        assertEquals(result.eventCount(), tree.sampleCount(root), "Root count equals group count");

        int list = CpuFixture.nodeOf(tree, "com.example.OrderController.list()");
        int export = CpuFixture.nodeOf(tree, "com.example.ExportJob.run()");
        assertEquals(3, tree.sampleCount(list));
        assertEquals(3 * 10 * MS, tree.totalTime(list));
        assertEquals(2, tree.sampleCount(export));
        assertEquals(2 * 25 * MS, tree.totalTime(export));
        assertEquals(tree.totalTime(root), tree.totalTime(list) + tree.totalTime(export));
    }

    /** Filtering by split retains only events recorded under that endpoint. */
    @Test
    void filtersBySplit() {
        ProbeFixture f = twoCallers();
        ProbeBacktrace.Result result = ProbeBacktrace.build(f.build(), f.methods(), f.stacks(),
                -1, "GET /orders", SQL);

        assertEquals(3, result.eventCount());
        assertEquals(-1, CpuFixture.nodeOf(result.tree(), "com.example.ExportJob.run()"),
                "Export job runs outside GET /orders and must be excluded");
    }

    /** Events with different payloads are excluded from the backtrace tree. */
    @Test
    void ignoresOtherPayloads() {
        ProbeFixture f = twoCallers();
        int execute = f.method("java.sql.Statement.execute");
        int other = f.method("com.example.UserRepository.load");
        f.addWithStack(50 * MS, 0, 7 * MS, "select * from users where id = ?", "",
                0, f.stack(other, execute));

        ProbeBacktrace.Result result = ProbeBacktrace.build(f.build(), f.methods(), f.stacks(),
                -1, "", SQL);
        assertEquals(5, result.eventCount());
        assertEquals(-1, CpuFixture.nodeOf(result.tree(), "com.example.UserRepository.load()"));
    }

    /**
     * Events without a recorded call stack still contribute to group count and total duration while
     * incrementing {@code noStackCount} separately.
     */
    @Test
    void countsEventsWithoutStackSeparately() {
        ProbeFixture f = twoCallers();
        f.add(60 * MS, 0, 4 * MS, SQL, "");

        ProbeBacktrace.Result result = ProbeBacktrace.build(f.build(), f.methods(), f.stacks(),
                -1, "", SQL);
        assertEquals(6, result.eventCount());
        assertEquals(1, result.noStackCount());
        assertEquals(3 * 10 * MS + 2 * 25 * MS + 4 * MS, result.totalNanos());
        // The tree only includes the 5 events that carry a call stack.
        assertNotEquals(result.totalNanos(), result.tree().totalTime(result.tree().roots()[0]));
    }

    /** Returns an empty tree without throwing when no events match the payload. */
    @Test
    void emptyWhenNothingMatches() {
        ProbeFixture f = twoCallers();
        ProbeBacktrace.Result result = ProbeBacktrace.build(f.build(), f.methods(), f.stacks(),
                -1, "", "select 1");
        assertEquals(0, result.eventCount());
        assertEquals(0, result.tree().nodeCount());
    }
}
