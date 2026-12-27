package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.trace.TraceContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Trace boundary entry and exit along the probe path: <b>every opened span must be closed</b>.
 *
 * <p>This test guards against a silent data-corruption bug rather than a crash. If spans are
 * pushed without being popped: each outbound call increases the stack depth by one until all
 * subsequent spans on the thread are dropped as exceeding max depth after 16 levels; before
 * that limit is reached, every downstream request receives a stale parent span ID from the
 * leaked top of stack, attaching downstream spans to a long-finished ancestor.
 *
 * <p>The easiest path to miss is when <b>writing the outbound header throws</b>. Probes use
 * reflection to locate {@code setHeader}, which can throw {@code NoClassDefFoundError} on
 * classes missing optional dependencies -- a common occurrence in Spring and Apache HTTP
 * client implementations.
 */
class TraceBoundaryTest {

    private final List<long[]> spans = new ArrayList<>();

    @BeforeEach
    void setUp() {
        ProbeRuntime.reset();
        ProbeRuntime.setRecording(true);
        TraceContext.setEnabled(true);
        TraceContext.reset();
        spans.clear();
        TraceContext.setSink((hi, lo, span, parent, flags, kind, nameIdx, nanos, wait) ->
                spans.add(new long[]{hi, lo, span, parent, kind}));
        ProbeRuntime.setSink((probeId, flags, payloadIdx, splitIdx, nanos) -> { });
    }

    @AfterEach
    void tearDown() {
        ProbeRuntime.setRecording(false);
        ProbeRuntime.setSink(null);
        ProbeRuntime.setTraceKinds(null);
        ProbeRuntime.setPayloadResolvers(null);
        ProbeRuntime.reset();
        TraceContext.setSink(null);
        TraceContext.setEnabled(false);
        TraceContext.reset();
    }

    @Test
    void closesSpanEvenWhenWritingHeaderThrows() {
        install(new ExplodingClientProbe());

        assertEquals(0, TraceContext.depth());
        for (int i = 0; i < 20; i++) {
            long token = ProbeRuntime.onEnterObject(0, 0, new Object());
            ProbeRuntime.onExit(0, 0, token, false);
        }

        assertEquals(0, TraceContext.depth(),
                "Span must still be closed when header injection throws; otherwise "
                        + "all spans on this thread are dropped as too deep after 16 calls");
        assertEquals(20, spans.size(), "Twenty calls must emit twenty spans");
        assertEquals(0, TraceContext.overflowCount(), "Must never hit the nesting depth limit");
    }

    @Test
    void closesSpanEvenWhenRecordingEventThrows() {
        // Forwarding probe events to native is a JNI call that does not catch exceptions
        // on its own; closing the span must happen before emitting the probe event.
        install(new PlainClientProbe());
        ProbeRuntime.setSink((probeId, flags, payloadIdx, splitIdx, nanos) -> {
            throw new IllegalStateException("event sink failed");
        });

        for (int i = 0; i < 20; i++) {
            long token = ProbeRuntime.onEnterObject(0, 0, new Object());
            ProbeRuntime.onExit(0, 0, token, false);
        }
        assertEquals(0, TraceContext.depth());
        assertEquals(20, spans.size());
    }

    @Test
    void opensAndClosesSpanOnNormalPath() {
        install(new PlainClientProbe());
        long token = ProbeRuntime.onEnterObject(0, 0, new Object());
        assertEquals(1, TraceContext.depth(), "Span must be open during method execution");
        ProbeRuntime.onExit(0, 0, token, false);
        assertEquals(0, TraceContext.depth());
        assertEquals(1, spans.size());
        assertEquals(TraceContext.KIND_CLIENT, spans.get(0)[4]);
        assertTrue(TraceContext.injectedCount() > 0, "Successful header injection must be counted");
    }

    private static void install(Probe probe) {
        ProbeRuntime.setPayloadResolvers(new Probe[]{probe});
        ProbeRuntime.setTraceKinds(new int[]{probe.traceKind()});
        ProbeRuntime.setSplitProbes(new boolean[]{false});
        ProbeRuntime.setPayloadKinds(new int[]{ProbePayloadCache.KIND_RAW});
    }

    /** Simulates reflective header lookup throwing {@link NoClassDefFoundError} on real clients. */
    private static final class ExplodingClientProbe extends StubProbe {
        @Override
        public boolean writeTraceparent(Object target, String traceparent) {
            throw new NoClassDefFoundError("optional dependency missing from classpath");
        }
    }

    /** Stub client probe whose header injection succeeds normally. */
    private static final class PlainClientProbe extends StubProbe {
        @Override
        public boolean writeTraceparent(Object target, String traceparent) {
            return true;
        }
    }

    private abstract static class StubProbe implements Probe {
        @Override
        public String name() {
            return "stub";
        }

        @Override
        public String displayName() {
            return "Stub Client";
        }

        @Override
        public int traceKind() {
            return TRACE_CLIENT;
        }

        @Override
        public String resolvePayload(Object source) {
            return "GET http://downstream/things";
        }

        @Override
        public boolean matchesClass(String internalClassName) {
            return false;
        }

        @Override
        public InterceptPlan planFor(String internalClassName, String methodName,
                                     String descriptor, int access) {
            return null;
        }
    }
}
