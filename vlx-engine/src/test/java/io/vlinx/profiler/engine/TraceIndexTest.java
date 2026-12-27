package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.TraceSpanCursor;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link TraceIndex} span grouping, local entry-span selection, remote-parent detection, and
 * deterministic sorting.
 */
class TraceIndexTest {

    private static TraceSpanCursor cursor(long[] time, long[] hi, long[] lo, long[] span,
                                          long[] parent, long[] duration, int[] kind) {
        int n = time.length;
        int[] threadId = new int[n];
        int[] nameIdx = new int[n];
        int[] flags = new int[n];
        return new TraceSpanCursor(time, hi, lo, span, parent, duration, new long[n], threadId,
                nameIdx, kind, flags, null);
    }

    @Test
    void groupsSpansSharingTraceId() {
        TraceIndex index = new TraceIndex(cursor(
                new long[]{10, 20, 30},
                new long[]{1, 1, 2},
                new long[]{1, 1, 2},
                new long[]{100, 200, 300},
                new long[]{0, 100, 0},
                new long[]{5, 5, 5},
                new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_CLIENT,
                        VlxFormat.TRACE_KIND_SERVER}));
        assertEquals(2, index.traceCount());
        TraceIndex.Trace first = index.find("00000000000000010000000000000001");
        assertNotNull(first);
        assertEquals(2, first.spanCount());
        assertEquals(1, first.serverSpans());
        assertEquals(1, first.clientSpans());
    }

    @Test
    void prefersTrueParentlessRootOverEarlierCallbackSpanWithRemoteParent() {
        // Index 0: inbound callback from remote backend (remote parent 999), finishes earlier.
        // Index 1: outbound initiating client span (parent == 0), finishes later.
        TraceIndex index = new TraceIndex(cursor(
                new long[]{10, 5},
                new long[]{7, 7},
                new long[]{7, 7},
                new long[]{200, 100},
                new long[]{999, 0},
                new long[]{2, 40},
                new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_CLIENT}));
        TraceIndex.Trace trace = index.find("00000000000000070000000000000007");
        assertNotNull(trace);
        assertEquals(1, trace.rootSpanIndex(),
                "Root span must be the parentless client span rather than the inbound callback");
    }

    @Test
    void fallsBackToEarliestRemoteParentSpanWhenAllParentsAreRemote() {
        TraceIndex index = new TraceIndex(cursor(
                new long[]{10},
                new long[]{3},
                new long[]{3},
                new long[]{100},
                new long[]{999},
                new long[]{5},
                new int[]{VlxFormat.TRACE_KIND_SERVER}));
        assertEquals(0, index.find("00000000000000030000000000000003").rootSpanIndex());
    }

    @Test
    void localSpanMeasuresEarliestStartToLatestEnd() {
        TraceIndex index = new TraceIndex(cursor(
                new long[]{100, 120},
                new long[]{1, 1},
                new long[]{1, 1},
                new long[]{1, 2},
                new long[]{0, 1},
                new long[]{80, 30},
                new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_CLIENT}));
        TraceIndex.Trace trace = index.find("00000000000000010000000000000001");
        assertEquals(100, trace.startNanos());
        // Starts at 100; span 0 ends at 180 and span 1 ends at 150, so localSpanNanos = 180 - 100 = 80.
        assertEquals(80, trace.localSpanNanos());
        assertEquals(80, trace.longestSpanNanos());
    }

    @Test
    void sortCriteriaOrderTracesByRespectiveMetric() {
        TraceIndex index = new TraceIndex(cursor(
                new long[]{100, 10, 20},
                new long[]{1, 2, 2},
                new long[]{1, 2, 2},
                new long[]{1, 2, 3},
                new long[]{0, 0, 2},
                new long[]{500, 10, 10},
                new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_SERVER,
                        VlxFormat.TRACE_KIND_CLIENT}));
        String slow = "00000000000000010000000000000001";
        String early = "00000000000000020000000000000002";

        assertEquals(slow, index.sorted("longest").get(0).traceId());
        assertEquals(early, index.sorted("time").get(0).traceId());
        assertEquals(early, index.sorted("spans").get(0).traceId());
    }

    @Test
    void sortingBreaksTiesDeterministicallyByTraceId() {
        TraceIndex index = new TraceIndex(cursor(
                new long[]{10, 10, 10},
                new long[]{3, 1, 2},
                new long[]{3, 1, 2},
                new long[]{1, 2, 3},
                new long[]{0, 0, 0},
                new long[]{5, 5, 5},
                new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_SERVER,
                        VlxFormat.TRACE_KIND_SERVER}));
        List<TraceIndex.Trace> a = index.sorted("longest");
        List<TraceIndex.Trace> b = index.sorted("longest");
        for (int i = 0; i < a.size(); i++) {
            assertEquals(a.get(i).traceId(), b.get(i).traceId());
        }
        assertTrue(a.get(0).traceId().compareTo(a.get(1).traceId()) < 0);
    }

    @Test
    void evaluatesRemoteParentPerSpanAcrossMultipleInboundCalls() {
        TraceIndex index = new TraceIndex(cursor(
                new long[]{10, 20, 30},
                new long[]{9, 9, 9},
                new long[]{9, 9, 9},
                new long[]{100, 200, 300},
                //          remote     remote     local (span 100)
                new long[]{888, 999, 100},
                new long[]{5, 5, 5},
                new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_SERVER,
                        VlxFormat.TRACE_KIND_CLIENT}));
        assertTrue(index.parentIsRemote(0), "First server span has remote parent");
        assertTrue(index.parentIsRemote(1), "Second server span also has remote parent");
        assertFalse(index.parentIsRemote(2), "Third span's parent (100) is local");
    }

    @Test
    void parentlessRootSpanIsNotMarkedRemote() {
        TraceIndex index = new TraceIndex(cursor(
                new long[]{10}, new long[]{4}, new long[]{4}, new long[]{1},
                new long[]{0}, new long[]{5},
                new int[]{VlxFormat.TRACE_KIND_CLIENT}));
        assertFalse(index.parentIsRemote(0));
    }

    @Test
    void handlesEmptySpanCursorGracefully() {
        TraceIndex index = new TraceIndex(TraceSpanCursor.empty());
        assertTrue(index.isEmpty());
        assertEquals(0, index.traceCount());
        assertNull(index.find("4bf92f3577b34da6a3ce929d0e0e4736"));
        assertNull(index.find(null));
        assertTrue(index.sorted("longest").isEmpty());
    }
}
