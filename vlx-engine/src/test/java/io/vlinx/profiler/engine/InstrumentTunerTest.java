package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.InstrumentCallCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.StringPool;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests automatic instrumentation scope tuning.
 *
 * <p>Verifies both sides of the contract: high-overhead trivial classes must be flagged, while
 * genuine heavy-work classes and low-volume methods must never be suggested for exclusion.
 */
class InstrumentTunerTest {

    /** Method 0 is heavy worker {@code Slow.work}; method 1 is hot getter {@code Trivial.get}. */
    private static MethodTable methods() {
        StringPool strings = new StringPool(new String[]{
                "", "com.example.Slow", "work", "()V", "com.example.Trivial", "get"});
        return new MethodTable(strings,
                new int[]{1, 4},
                new int[]{2, 5},
                new int[]{3, 3},
                new int[]{0, 0},
                new int[]{0, 0});
    }

    /** Stack tree: 0 = Slow.work (root), 1 = Slow.work / Trivial.get. */
    private static StackTree stacks() {
        return new StackTree(new int[]{-1, 0}, new int[]{0, 1},
                new int[]{-1, -1}, new int[]{0, 0});
    }

    /**
     * {@code Slow.work} runs for 100 ms total (10 ms in child {@code Trivial.get}), while
     * {@code Trivial.get} is invoked 10,000,000 times with only 10 ms self time. At 20 ns per
     * call, {@code Trivial.get} incurs 200 ms of instrumentation overhead (20x its self time).
     */
    private static InstrumentCallCursor calls() {
        return new InstrumentCallCursor(
                new int[]{0, 1},
                new int[]{0, 0},
                new long[]{1000, 10_000_000},
                new long[]{100_000_000L, 10_000_000L});
    }

    @Test
    void flagsHighOverheadClassAndFormatsFilterRule() {
        InstrumentTuner.Result result =
                InstrumentTuner.analyze(calls(), methods(), stacks(), 20.0);
        assertTrue(result.usable());
        assertEquals(1, result.advice().size(), "Only the trivial hot getter class should be flagged");
        InstrumentTuner.Advice advice = result.advice().get(0);
        assertEquals("com.example.Trivial", advice.className());
        assertEquals("get", advice.hottestMethod());
        assertEquals(10_000_000L, advice.invocations());
        assertEquals(200_000_000L, advice.overheadNanos(), "10M calls * 20 ns");
        assertTrue(advice.overheadShare() > 0.9,
                "Overhead is 20x self time so share should exceed 0.9, got " + advice.overheadShare());
        assertEquals("ignored:com.example.Trivial", advice.suggestedRule());
        assertEquals("ignored:com.example.Trivial", result.suggestedFilter());
    }

    @Test
    void neverFlagsClassDoingRealWork() {
        InstrumentTuner.Result result =
                InstrumentTuner.analyze(calls(), methods(), stacks(), 20.0);
        for (InstrumentTuner.Advice advice : result.advice()) {
            assertFalse(advice.className().equals("com.example.Slow"),
                    "Slow.work spent 90 ms self time with only 0.02 ms overhead and must not be ignored");
        }
    }

    @Test
    void emitsNoAdviceWithoutMeasuredPerCallOverhead() {
        InstrumentTuner.Result result =
                InstrumentTuner.analyze(calls(), methods(), stacks(), 0);
        assertFalse(result.usable());
        assertTrue(result.advice().isEmpty());
        assertEquals(10_001_000L, result.totalInvocations());
    }

    @Test
    void skipsClassesBelowMinimumSavingsFloor() {
        InstrumentCallCursor few = new InstrumentCallCursor(
                new int[]{0, 1},
                new int[]{0, 0},
                new long[]{1, 3},
                new long[]{1000, 1});
        InstrumentTuner.Result result = InstrumentTuner.analyze(few, methods(), stacks(), 20.0);
        assertTrue(result.advice().isEmpty(),
                "60 ns total overhead from 3 invocations is below the 1 ms floor");
    }

    @Test
    void summaryTotalsMatchRawRecords() {
        InstrumentTuner.Result result =
                InstrumentTuner.analyze(calls(), methods(), stacks(), 20.0);
        assertEquals(10_001_000L, result.totalInvocations());
        // Self time: Slow.work = 100 - 10 = 90 ms, Trivial.get = 10 ms
        assertEquals(100_000_000L, result.totalSelfNanos());
        assertEquals(200_020_000L, result.totalOverheadNanos());
    }
}
