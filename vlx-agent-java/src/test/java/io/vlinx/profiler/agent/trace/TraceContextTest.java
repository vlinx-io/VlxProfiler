package io.vlinx.profiler.agent.trace;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for span lifecycle, nesting, wait time accounting, and upstream trace continuation. */
class TraceContextTest {

    private final List<long[]> spans = new ArrayList<>();

    @BeforeEach
    void setUp() {
        TraceContext.setEnabled(true);
        TraceContext.reset();
        spans.clear();
        TraceContext.setSink((hi, lo, span, parent, flags, kind, nameIdx, nanos, wait) ->
                spans.add(new long[]{hi, lo, span, parent, flags, kind, nameIdx, nanos, wait}));
    }

    @AfterEach
    void tearDown() {
        TraceContext.setSink(null);
        TraceContext.setEnabled(false);
        TraceContext.reset();
    }

    @Test
    void accumulatesMultipleWaitNotesWithinSingleSpan() {
        assertTrue(TraceContext.enterServer(null, 3));
        TraceContext.noteWait(5_000_000L);
        TraceContext.noteWait(3_000_000L);
        assertEquals(8_000_000L, TraceContext.currentWaitNanos());
        TraceContext.exit();
    }

    @Test
    void reportsAccumulatedWaitTimeOnSpanExit() throws InterruptedException {
        assertTrue(TraceContext.enterServer(null, 3));
        // Sleep long enough so elapsed time exceeds the recorded 5 ms wait without clamping.
        Thread.sleep(30);
        TraceContext.noteWait(5_000_000L);
        TraceContext.exit();

        assertEquals(1, spans.size());
        long duration = spans.get(0)[7];
        long wait = spans.get(0)[8];
        assertEquals(5_000_000L, wait);
        assertTrue(wait <= duration,
                "Wait time exceeded total duration (clamping did not take effect): wait="
                        + wait + " duration=" + duration);
        assertEquals(1, TraceContext.waitingSpanCount());
        assertEquals(5_000_000L, TraceContext.waitTotalNanos());
    }

    @Test
    void clampsWaitTimeToSpanDurationWhenWaitExceedsElapsed() {
        assertTrue(TraceContext.enterServer(null, 3));
        // Report 1 hour of wait on a microsecond-long span to verify clamping.
        TraceContext.noteWait(3_600_000_000_000L);
        TraceContext.exit();

        long duration = spans.get(0)[7];
        long wait = spans.get(0)[8];
        assertEquals(duration, wait,
                "Inconsistent span wait time exceeding elapsed duration must be clamped before recording");
    }

    @Test
    void doesNotAttributeInnerSpanWaitTimeToOuterSpan() throws InterruptedException {
        assertTrue(TraceContext.enterServer(null, 1));
        assertTrue(TraceContext.enterClient(2));
        Thread.sleep(30);
        TraceContext.noteWait(4_000_000L);
        TraceContext.exit();   // pop inner span
        // Outer span did not wait itself, so its wait counter must remain 0.
        assertEquals(0L, TraceContext.currentWaitNanos());
        TraceContext.exit();

        assertEquals(2, spans.size());
        assertEquals(4_000_000L, spans.get(0)[8]);
        assertEquals(0L, spans.get(1)[8]);
    }

    @Test
    void ignoresWaitNotesWhenNoSpanIsActive() {
        // When tracing is inactive or no span is on the current thread, wait notes must be
        // silently ignored without throwing onto application threads.
        TraceContext.noteWait(1_000_000L);
        TraceContext.noteWaitSince(System.nanoTime() - 1_000_000L);
        assertEquals(0L, TraceContext.currentWaitNanos());
        assertEquals(0, TraceContext.waitingSpanCount());
        assertTrue(spans.isEmpty());
    }

    @Test
    void doesNothingWhenDisabled() {
        TraceContext.setEnabled(false);
        assertFalse(TraceContext.enterServer(null, 1));
        assertNull(TraceContext.currentTraceparent());
        assertEquals(0, TraceContext.spanCount());
    }

    @Test
    void startsNewRootTraceWhenInboundHeaderIsAbsent() {
        assertTrue(TraceContext.enterServer(null, 7));
        String header = TraceContext.currentTraceparent();
        long[] parsed = new long[4];
        assertTrue(Traceparent.parse(header, parsed));
        TraceContext.exit();

        assertEquals(1, spans.size());
        // Root span has parent ID 0.
        assertEquals(0L, spans.get(0)[3]);
        assertEquals(TraceContext.KIND_SERVER, spans.get(0)[5]);
        assertEquals(7L, spans.get(0)[6]);
        assertEquals(0, TraceContext.continuedCount());
    }

    @Test
    void continuesUpstreamTraceAndAdoptsUpstreamSpanAsParent() {
        String upstream = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        assertTrue(TraceContext.enterServer(upstream, 3));
        long[] mine = new long[4];
        assertTrue(Traceparent.parse(TraceContext.currentTraceparent(), mine));
        // Trace ID matches upstream.
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", Traceparent.traceId(mine[0], mine[1]));
        // Local span gets a newly generated span ID distinct from upstream's span ID.
        assertNotEquals("00f067aa0ba902b7", Traceparent.spanId(mine[2]));
        TraceContext.exit();

        assertEquals(1, TraceContext.continuedCount());
        // Upstream span ID becomes our parent span ID.
        assertEquals(0x00f067aa0ba902b7L, spans.get(0)[3]);
    }

    @Test
    void countsMalformedHeaderAndStartsNewRootTrace() {
        assertTrue(TraceContext.enterServer("not-a-valid-traceparent", 1));
        TraceContext.exit();
        assertEquals(1, TraceContext.malformedCount());
        // Malformed header falls back to starting a fresh trace rather than dropping the span.
        assertEquals(1, spans.size());
    }

    @Test
    void linksClientSpanToCurrentServerSpanWithinSameTrace() {
        TraceContext.enterServer(null, 1);
        long serverSpan = TraceContext.currentSpanId();
        long traceHi = TraceContext.currentTraceHi();

        TraceContext.enterClient(2);
        assertEquals(traceHi, TraceContext.currentTraceHi());
        // Client span receives its own distinct span ID rather than reusing the server span ID.
        assertNotEquals(serverSpan, TraceContext.currentSpanId());
        TraceContext.exit();
        TraceContext.exit();

        assertEquals(2, spans.size());
        // Client span closes first and points to the server span as its parent.
        assertEquals(TraceContext.KIND_CLIENT, spans.get(0)[5]);
        assertEquals(serverSpan, spans.get(0)[3]);
        assertEquals(TraceContext.KIND_SERVER, spans.get(1)[5]);
        // Both spans share the same 128-bit trace ID.
        assertEquals(spans.get(0)[0], spans.get(1)[0]);
        assertEquals(spans.get(0)[1], spans.get(1)[1]);
    }

    @Test
    void maintainsBalancedDepthAcrossNestedEnterAndExit() {
        TraceContext.enterServer(null, 1);
        assertEquals(1, TraceContext.depth());
        TraceContext.enterClient(2);
        assertEquals(2, TraceContext.depth());
        TraceContext.exit();
        assertEquals(1, TraceContext.depth());
        TraceContext.exit();
        assertEquals(0, TraceContext.depth());
        // Extra exit() calls must never drive depth negative.
        TraceContext.exit();
        assertEquals(0, TraceContext.depth());
    }

    @Test
    void countsOverflowWithoutCorruptingStackWhenDepthExceedsLimit() {
        for (int i = 0; i < 40; i++) {
            TraceContext.enterClient(i);
        }
        assertTrue(TraceContext.overflowCount() > 0);
        assertTrue(TraceContext.depth() <= 16);
        for (int i = 0; i < 40; i++) {
            TraceContext.exit();
        }
        assertEquals(0, TraceContext.depth());
    }

    @Test
    void adoptedSpanDoesNotEmitRecordOnAbandon() {
        // Adopted spans propagate a submitting thread's context onto a worker thread
        // without opening or recording an extra span of their own.
        assertTrue(TraceContext.adopt(1L, 2L, 3L, 1));
        assertEquals(1L, TraceContext.currentTraceHi());
        assertEquals(3L, TraceContext.currentSpanId());
        TraceContext.abandon();
        assertEquals(0, TraceContext.depth());
        assertTrue(spans.isEmpty());
    }

    @Test
    void ignoresAllZeroAdoptedContext() {
        assertFalse(TraceContext.adopt(0L, 0L, 0L, 0));
        assertEquals(0, TraceContext.depth());
    }
}
