package io.vlinx.profiler.agent.instrument;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link InstrumentRuntime} per-thread Call Tree construction and exact invocation
 * counting.
 *
 * <p>When no native agent is loaded, {@code InstrumentNative} short-circuits, so these tests
 * verify the Java-side Call Tree structure and exact counts in isolation.
 */
class InstrumentRuntimeTest {

    @BeforeEach
    void setUp() {
        InstrumentRuntime.clearAll();
        InstrumentRuntime.setRecording(true);
    }

    @AfterEach
    void tearDown() {
        InstrumentRuntime.setRecording(false);
        InstrumentRuntime.clearAll();
    }

    @Test
    void liveCumulativeSnapshotDoesNotConsumeOfflineDeltaCursor() {
        Object token = InstrumentRuntime.onEnter(1);
        InstrumentRuntime.onExit(token);
        assertEquals(1, InstrumentRuntime.snapshotToLiveNative());
        assertEquals(1, InstrumentRuntime.snapshotToLiveNative());
        assertEquals(1, InstrumentRuntime.drainToNative());
        assertEquals(0, InstrumentRuntime.drainToNative());
        assertEquals(1, InstrumentRuntime.snapshotToLiveNative());
        assertEquals(0, InstrumentRuntime.drainToNative());
    }

    @Test
    void singleEnterAndExitCountsAsOneInvocation() {
        Object token = InstrumentRuntime.onEnter(1);
        assertNotNull(token);
        InstrumentRuntime.onExit(token);
        assertEquals(1, InstrumentRuntime.invocationCount());
        assertEquals(1, InstrumentRuntime.nodeCount());
    }

    @Test
    void repeatedCallsAlongSamePathShareSingleNodePair() {
        for (int i = 0; i < 1000; i++) {
            Object outer = InstrumentRuntime.onEnter(1);
            Object inner = InstrumentRuntime.onEnter(2);
            InstrumentRuntime.onExit(inner);
            InstrumentRuntime.onExit(outer);
        }
        // Two nodes: outer and its inner child, with 2000 total invocations.
        assertEquals(2, InstrumentRuntime.nodeCount());
        assertEquals(2000, InstrumentRuntime.invocationCount());
    }

    @Test
    void sameMethodUnderDifferentCallersCreatesDistinctTreeNodes() {
        Object a = InstrumentRuntime.onEnter(1);
        Object leaf1 = InstrumentRuntime.onEnter(3);
        InstrumentRuntime.onExit(leaf1);
        InstrumentRuntime.onExit(a);

        Object b = InstrumentRuntime.onEnter(2);
        Object leaf2 = InstrumentRuntime.onEnter(3);
        InstrumentRuntime.onExit(leaf2);
        InstrumentRuntime.onExit(b);

        // Method 3 appears under two distinct callers and therefore occupies two Call Tree nodes.
        assertEquals(4, InstrumentRuntime.nodeCount());
        assertEquals(4, InstrumentRuntime.invocationCount());
    }

    @Test
    void nothingIsRecordedWhenRecordingIsDisabled() {
        InstrumentRuntime.setRecording(false);
        assertNull(InstrumentRuntime.onEnter(1));
        // Exiting with a null token must be a safe no-op and never throw into application code.
        InstrumentRuntime.onExit(null);
        assertEquals(0, InstrumentRuntime.invocationCount());
    }

    @Test
    void exceedingMaxStackDepthTruncatesCleanlyWhileKeepingStackBalanced() {
        // Push past MAX_DEPTH and unwind completely; truncated frames must not corrupt the stack.
        int depth = 2000;
        Object[] tokens = new Object[depth];
        for (int i = 0; i < depth; i++) {
            tokens[i] = InstrumentRuntime.onEnter(i % 7);
        }
        for (int i = depth - 1; i >= 0; i--) {
            InstrumentRuntime.onExit(tokens[i]);
        }
        assertTrue(InstrumentRuntime.truncatedCount() > 0,
                "Expected calls exceeding max stack depth to be truncated");

        // The shadow stack is now empty; a subsequent call must create a fresh root node.
        int before = InstrumentRuntime.nodeCount();
        Object token = InstrumentRuntime.onEnter(99);
        assertNotNull(token);
        InstrumentRuntime.onExit(token);
        assertEquals(before + 1, InstrumentRuntime.nodeCount());
    }

    @Test
    void recursiveCallsUnfoldByDepthDuringRecording() {
        recurse(5);
        // Five levels of recursion produce five nested Call Tree nodes during collection.
        assertEquals(5, InstrumentRuntime.nodeCount());
        assertEquals(5, InstrumentRuntime.invocationCount());
    }

    private void recurse(int left) {
        Object token = InstrumentRuntime.onEnter(1);
        if (left > 1) {
            recurse(left - 1);
        }
        InstrumentRuntime.onExit(token);
    }

    // ---- Compact mode: keep the entry frame from profiled code and fold nested compact calls ----

    @Test
    void nestedCallsInsideCompactRegionFoldIntoEntryNode() {
        Object outer = InstrumentRuntime.onEnter(1);            // profiled outer frame
        Object entry = InstrumentRuntime.onEnterCompact(2);     // compact entry frame
        Object deep1 = InstrumentRuntime.onEnterCompact(3);     // inside compact region
        Object deep2 = InstrumentRuntime.onEnterCompact(4);     // deeper inside compact region
        InstrumentRuntime.onExit(deep2);
        InstrumentRuntime.onExit(deep1);
        InstrumentRuntime.onExit(entry);
        InstrumentRuntime.onExit(outer);

        // Nested compact frames receive null tokens so exit is a balanced no-op.
        assertNull(deep1);
        assertNull(deep2);
        assertNotNull(entry);
        // Only two nodes exist: the profiled outer frame and the single compact entry frame.
        assertEquals(2, InstrumentRuntime.nodeCount());
        assertEquals(2, InstrumentRuntime.invocationCount());
        // Folded calls are tracked separately from truncated calls because no elapsed time is lost.
        assertEquals(2, InstrumentRuntime.compactFoldedCount());
        assertEquals(0, InstrumentRuntime.truncatedCount());
    }

    @Test
    void callbackFromCompactRegionIntoProfiledCodeReExpandsTree() {
        Object outer = InstrumentRuntime.onEnter(1);            // application frame
        Object entry = InstrumentRuntime.onEnterCompact(2);     // enter framework (compact entry)
        Object back = InstrumentRuntime.onEnter(3);             // callback into application code
        Object again = InstrumentRuntime.onEnterCompact(4);     // re-enter framework from callback
        Object deep = InstrumentRuntime.onEnterCompact(5);      // nested inside second compact region
        InstrumentRuntime.onExit(deep);
        InstrumentRuntime.onExit(again);
        InstrumentRuntime.onExit(back);
        InstrumentRuntime.onExit(entry);
        InstrumentRuntime.onExit(outer);

        assertNull(deep);
        assertNotNull(again);
        // Re-entering compact code from a profiled callback starts a new compact entry node.
        assertEquals(4, InstrumentRuntime.nodeCount());
        assertEquals(4, InstrumentRuntime.invocationCount());
        assertEquals(1, InstrumentRuntime.compactFoldedCount());
    }

    @Test
    void compactMethodAtRootOfThreadStackBecomesEntryNode() {
        // When a thread starts directly inside compact framework code, the bottom frame acts as entry.
        Object entry = InstrumentRuntime.onEnterCompact(7);
        Object deep = InstrumentRuntime.onEnterCompact(8);
        InstrumentRuntime.onExit(deep);
        InstrumentRuntime.onExit(entry);

        assertNotNull(entry);
        assertNull(deep);
        assertEquals(1, InstrumentRuntime.nodeCount());
        assertEquals(1, InstrumentRuntime.invocationCount());
    }

    @Test
    void compactEntryNodeCountsEveryEntryInvocationExactly() {
        for (int i = 0; i < 100; i++) {
            Object outer = InstrumentRuntime.onEnter(1);
            Object entry = InstrumentRuntime.onEnterCompact(2);
            InstrumentRuntime.onExit(InstrumentRuntime.onEnterCompact(3));
            InstrumentRuntime.onExit(entry);
            InstrumentRuntime.onExit(outer);
        }
        assertEquals(2, InstrumentRuntime.nodeCount());
        assertEquals(200, InstrumentRuntime.invocationCount());
        assertEquals(100, InstrumentRuntime.compactFoldedCount());
    }

    @Test
    void deepRecursionInsideCompactRegionConsumesNoShadowStackSlots() {
        // Compact folding must be checked before MAX_DEPTH so deep framework recursion does not
        // exhaust the shadow stack or increment truncatedCount.
        Object entry = InstrumentRuntime.onEnterCompact(1);
        for (int i = 0; i < 5000; i++) {
            assertNull(InstrumentRuntime.onEnterCompact(2));
        }
        InstrumentRuntime.onExit(entry);
        assertEquals(0, InstrumentRuntime.truncatedCount());
        assertEquals(5000, InstrumentRuntime.compactFoldedCount());
        assertEquals(1, InstrumentRuntime.nodeCount());
    }

    @Test
    void excessExitsDoNotUnderflowShadowStack() {
        // Guard against unbalanced exits if third-party bytecode rewriting duplicates an exit path.
        Object token = InstrumentRuntime.onEnter(1);
        InstrumentRuntime.onExit(token);
        InstrumentRuntime.onExit(token);
        InstrumentRuntime.onExit(token);
        assertEquals(1, InstrumentRuntime.invocationCount());
    }
}
