package io.vlinx.profiler.agent.async;

import io.vlinx.profiler.agent.probe.ProbeRuntime;
import io.vlinx.profiler.agent.trace.TraceContext;
import org.junit.jupiter.api.*;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class CoroutineLifecycleTest {
    private enum Result { COROUTINE_SUSPENDED }
    @BeforeEach void prepare() {
        AsyncContext.setMode(AsyncMode.CALLSITE);
        AsyncContext.reset();
        TraceContext.setEnabled(true);
        TraceContext.reset();
        ProbeRuntime.restoreSplit(0);
    }
    @AfterEach void cleanup() {
        AsyncContext.reset();
        AsyncContext.setMode(AsyncMode.OFF);
        TraceContext.reset();
        TraceContext.setEnabled(false);
        TraceContext.setSink(null);
        ProbeRuntime.restoreSplit(0);
    }

    @Test void preservesContextAcrossSuspensionAndRestoresWorkerContext() throws Exception {
        List<long[]> spans = new ArrayList<>();
        TraceContext.setSink((hi,lo,id,parent,flags,kind,name,wall,wait) -> spans.add(new long[]{id,parent,wait}));
        ProbeRuntime.restoreSplit(7);
        Object continuation = new Object();
        CoroutineLifecycle.created(continuation, new Object());
        Object first = CoroutineLifecycle.begin(continuation);
        assertTrue(TraceContext.enterServer(null, 0));
        long span = TraceContext.currentSpanId();
        CoroutineLifecycle.end(continuation, first, kotlin.coroutines.intrinsics.CoroutineSingletons.COROUTINE_SUSPENDED);
        assertEquals(0, TraceContext.depth());
        assertEquals(7, ProbeRuntime.captureSplit());
        Throwable[] failure = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                ProbeRuntime.restoreSplit(99);
                assertTrue(TraceContext.enterServer(null, 0));
                long previous = TraceContext.currentSpanId();
                Object second = CoroutineLifecycle.begin(continuation);
                assertEquals(7, ProbeRuntime.captureSplit());
                assertEquals(span, TraceContext.currentSpanId());
                TraceContext.noteWait(1000);
                assertTrue(TraceContext.enterClient(0));
                TraceContext.exit();
                TraceContext.exit();
                CoroutineLifecycle.end(continuation, second, null);
                assertEquals(previous, TraceContext.currentSpanId());
                assertEquals(99, ProbeRuntime.captureSplit());
                TraceContext.exit();
            } catch (Throwable t) { failure[0] = t; }
        });
        worker.start(); worker.join(5000);
        assertFalse(worker.isAlive());
        if (failure[0] != null) { throw new AssertionError(failure[0]); }
        assertEquals(0, CoroutineLifecycle.activeAssociations());
        assertEquals(3, spans.size());
        assertEquals(span, spans.get(0)[1]);
        assertTrue(spans.get(1)[2] > 0);
    }

    @Test void releasesAssociationAndRestoresContextOnFailure() {
        ProbeRuntime.restoreSplit(5);
        Object continuation = new Object();
        CoroutineLifecycle.created(continuation, new Object());
        ProbeRuntime.restoreSplit(9);
        Object token = CoroutineLifecycle.begin(continuation);
        assertEquals(5, ProbeRuntime.captureSplit());
        CoroutineLifecycle.failed(continuation, token);
        assertEquals(9, ProbeRuntime.captureSplit());
        assertEquals(0, CoroutineLifecycle.activeAssociations());
        assertEquals(1, CoroutineLifecycle.completedCount());
    }

    @Test void mergesOverlappingAndOutOfOrderWaitIntervals() {
        TraceContext.enterServer(null, 0);
        TraceContext.WaitState state = TraceContext.currentWaitState();
        long start = System.nanoTime();
        assertEquals(100, state.interval(start + 100, start + 200));
        assertEquals(50, state.interval(start + 50, start + 150));
        assertEquals(0, state.interval(start + 75, start + 125));
        assertEquals(50, state.interval(start + 200, start + 250));
        assertEquals(200, TraceContext.currentWaitNanos());
    }

    @Test void ignoresWaitIntervalsAfterSpanExit() {
        TraceContext.setSink((a,b,c,d,e,f,g,h,i) -> { });
        TraceContext.enterServer(null, 0);
        TraceContext.WaitState state = TraceContext.currentWaitState();
        TraceContext.exit();
        assertEquals(0, state.interval(1, 10));
    }

    @Test void skipsAssociationForPrototypeOrWhenDisabled() {
        CoroutineLifecycle.created(new Object(), null);
        assertEquals(0, CoroutineLifecycle.activeAssociations());
        AsyncContext.setMode(AsyncMode.OFF);
        CoroutineLifecycle.created(new Object(), new Object());
        assertNull(CoroutineLifecycle.begin(new Object()));
        assertEquals(0, CoroutineLifecycle.activeAssociations());
    }

    @Test void marksWaitStateIncompleteOnIntervalCapacityOverflow() {
        TraceContext.enterServer(null, 0);
        TraceContext.WaitState state = TraceContext.currentWaitState();
        for (int i = 0; i < 1024; i++) { state.interval(2L*i+1, 2L*i+2); }
        assertFalse(state.incomplete());
        assertEquals(0, state.interval(3000, 3001));
        assertTrue(state.incomplete());
        assertEquals(1024, TraceContext.currentWaitNanos());
    }
    @Test void keepsLocalWaitFlagsOutOfTraceparentHeader() {
        List<Integer> flags = new ArrayList<>();
        TraceContext.setSink((a,b,c,d,e,f,g,h,i) -> flags.add(e));
        TraceContext.enterServer(null, 0);
        assertTrue(TraceContext.currentTraceparent().endsWith("-01"));
        TraceContext.exit();
        assertEquals(0, flags.get(0) & 0x300);
        TraceContext.enterServer(null, 0);
        TraceContext.noteWait(1);
        assertTrue(TraceContext.currentTraceparent().endsWith("-01"));
        TraceContext.exit();
        assertEquals(0x100, flags.get(1) & 0x300);
    }

    @Test void recordsIncompleteWaitFlagOnIntervalOverflow() {
        int[] flags = new int[1];
        TraceContext.setSink((a,b,c,d,e,f,g,h,i) -> flags[0] = e);
        TraceContext.enterServer(null, 0);
        TraceContext.WaitState state = TraceContext.currentWaitState();
        for (int i = 0; i < 1025; i++) { state.interval(2L*i+1, 2L*i+2); }
        TraceContext.exit();
        assertEquals(0x300, flags[0] & 0x300);
    }

    @Test void treatsApplicationEnumNamedCoroutineSuspendedAsNormalReturn() {
        Object continuation = new Object();
        CoroutineLifecycle.created(continuation, new Object());
        Object scope = CoroutineLifecycle.begin(continuation);
        CoroutineLifecycle.end(continuation, scope, Result.COROUTINE_SUSPENDED);
        assertEquals(0, CoroutineLifecycle.activeAssociations());
        assertEquals(1, CoroutineLifecycle.completedCount());
    }

}
