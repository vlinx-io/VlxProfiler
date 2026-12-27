package io.vlinx.profiler.agent.trace;

import org.junit.jupiter.api.*;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class DetachedTraceContextTest {
    final List<long[]> spans = new ArrayList<>();
    @BeforeEach void prepare() {
        TraceContext.setEnabled(true); TraceContext.reset();
        TraceContext.setSink((hi,lo,id,parent,flags,kind,name,wall,wait) ->
                spans.add(new long[]{hi,lo,id,parent,name,wall,wait}));
    }
    @AfterEach void cleanup() {
        TraceContext.reset(); TraceContext.setEnabled(false); TraceContext.setSink(null);
    }
    @Test void detachedClientSpanFinishesAcrossThreadsWithPreservedParent() throws Exception {
        TraceContext.enterServer(null, 10);
        long parent = TraceContext.currentSpanId();
        TraceContext.DetachedSpan span = TraceContext.beginDetachedClient(20);
        assertEquals(parent, TraceContext.currentSpanId());
        assertNotNull(TraceContext.detachedTraceparent(span));
        Throwable[] failure = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                TraceContext.enterServer(null, 30);
                long prior = TraceContext.currentSpanId();
                Object scope = TraceContext.adoptDetached(span);
                assertNotEquals(prior, TraceContext.currentSpanId());
                TraceContext.noteWait(1000);
                TraceContext.enterClient(40); TraceContext.exit();
                TraceContext.leaveDetached(scope); TraceContext.leaveDetached(scope);
                assertEquals(prior, TraceContext.currentSpanId());
                TraceContext.finishDetached(span); TraceContext.finishDetached(span);
                TraceContext.exit();
            } catch (Throwable t) { failure[0] = t; }
        });
        worker.start(); worker.join(5000); assertFalse(worker.isAlive());
        if (failure[0] != null) { throw new AssertionError(failure[0]); }
        TraceContext.exit();
        assertEquals(4, spans.size());
        assertEquals(20, spans.get(1)[4]);
        assertEquals(parent, spans.get(1)[3]);
        assertEquals(1000, spans.get(1)[6]);
        assertEquals(spans.get(1)[2], spans.get(0)[3]);
    }
    @Test void detachedServerSpanPreservesHeaderAndNameWithoutModifyingThreadStack() {
        String header = "00-11111111111111112222222222222222-3333333333333333-01";
        var span = TraceContext.beginDetachedServer(header, 77);
        assertEquals(0, TraceContext.depth());
        Object scope = TraceContext.adoptDetached(span);
        assertEquals(0x1111111111111111L, TraceContext.currentTraceHi());
        TraceContext.leaveDetached(scope);
        assertEquals(0, TraceContext.depth());
        TraceContext.finishDetached(span);
        assertEquals(1, spans.size());
        assertEquals(77, spans.get(0)[4]);
        assertEquals(0x3333333333333333L, spans.get(0)[3]);
    }
    @Test void disabledTracingAndNullHandlesAreNoOps() {
        TraceContext.setEnabled(false);
        assertNull(TraceContext.beginDetachedClient(1));
        assertNull(TraceContext.beginDetachedServer(null, 1));
        assertNull(TraceContext.adoptDetached(null));
        TraceContext.leaveDetached(null); TraceContext.finishDetached(null);
        assertTrue(spans.isEmpty());
    }
}
