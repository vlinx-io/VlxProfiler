package io.vlinx.profiler.agent.transform;

import io.vlinx.profiler.agent.probe.Probe;
import io.vlinx.profiler.agent.probe.ProbeRegistry;
import io.vlinx.profiler.agent.probe.ProbeRuntime;
import io.vlinx.profiler.agent.trace.TraceContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the bytecode emitted for middleware distributed-tracing interception plans.
 *
 * <p>Each test runs the target fixture through {@link ProbeTransformer}, loads the rewritten class
 * in an isolated child-first {@link ClassLoader}, and invokes the instrumented methods at runtime.
 * Asserting on {@link Probe.InterceptPlan} fields alone is not enough: invalid bytecode emission
 * surfaces only at load/execution time as a {@link VerifyError} or silently misrecorded trace and
 * probe state.
 *
 * <p>Covers four interception shapes:
 *
 * <ul>
 *   <li>Payload and trace header resolved from <b>different arguments</b>
 *       (e.g., JMS {@code send(destination, message)})</li>
 *   <li>Trace header read from the <b>return value</b>
 *       (e.g., JMS {@code receive}, Kafka {@code poll})</li>
 *   <li><b>Header injection only</b> without recording a probe event
 *       (e.g., Kafka {@code send}, gRPC {@code ClientCallImpl.start})</li>
 *   <li><b>Capturing an inbound header</b> keyed by an object for a subsequent handler method
 *       (e.g., gRPC {@code startCall})</li>
 * </ul>
 */
class TraceInterceptPlanTest {

    private static final String SAMPLE = "sample.TraceSamples";
    private static final String SAMPLE_INTERNAL = "sample/TraceSamples";

    /** Valid W3C traceparent header whose span ID is asserted as the parent span. */
    private static final String INBOUND =
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final long INBOUND_SPAN = 0x00f067aa0ba902b7L;

    private final List<long[]> spans = new ArrayList<>();
    private final List<Integer> events = new ArrayList<>();
    private final RecordingProbe probe = new RecordingProbe();
    private ProbeRegistry registry;

    @BeforeEach
    void setUp() {
        // Probe IDs are assigned by the registry rather than hardcoded to 0. Runtime lookup tables
        // indexed by probe ID are populated from the registry, so a hand-built single-element array
        // would miss the assigned index.
        registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[0]);
        registry.register(probe);
        ProbeRuntime.reset();
        ProbeRuntime.setRecording(true);
        applyRegistry();
        ProbeRuntime.setSink((probeId, flags, payloadIdx, splitIdx, nanos) ->
                events.add(probeId));
        TraceContext.setEnabled(true);
        TraceContext.reset();
        TraceContext.setSink((hi, lo, span, parent, flags, kind, nameIdx, nanos, wait) ->
                spans.add(new long[]{hi, lo, span, parent, kind}));
    }

    /** Pushes the current registry tables into ProbeRuntime; call again after mutating probe direction. */
    private void applyRegistry() {
        ProbeRuntime.setPayloadResolvers(registry.payloadResolvers());
        ProbeRuntime.setPayloadKinds(registry.payloadKinds());
        ProbeRuntime.setTraceKinds(registry.traceKinds(true));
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
    void payloadAndTraceHeaderCanReadDifferentArguments() throws Exception {
        Object destination = new Object();
        Object message = new Object();
        instance().send(destination, message);

        assertSame(destination, probe.payloadSource,
                "Payload must be resolved from argument 0 (destination); reading the message before "
                        + "send cannot resolve its destination and collapses JMS grouping to a bare send");
        assertSame(message, probe.written,
                "Trace header must be written into argument 1 (message); writing to the destination "
                        + "leaves nothing for the consumer");
        assertEquals(1, events.size(), "One probe event should still be recorded as usual");
        assertEquals(1, spans.size(), "One client span should be opened and closed on method exit");
    }

    @Test
    void traceHeaderOnReturnValueRecordsSpanOnMethodExit() throws Exception {
        probe.inboundHeader = INBOUND;
        probe.serverSide = true;
        applyRegistry();

        Object message = new Object();
        Object got = newSample(message).receive();

        assertSame(message, got, "Return value must be passed through unchanged");
        assertSame(message, probe.readFrom, "Trace header must be read from the return value");
        assertEquals(1, spans.size(),
                "Exactly one span should be recorded; opening one on method entry as well would "
                        + "produce both a synthetic root trace and the real child span");
        assertEquals(INBOUND_SPAN, spans.get(0)[3],
                "Recorded span parent must match the span ID from the inbound traceparent header");
        assertEquals(TraceContext.KIND_SERVER, spans.get(0)[4], "Recorded span kind must be SERVER");
    }

    @Test
    void throwingReceiveRecordsNoSpanAndLeavesNoUnclosedSpan() throws Exception {
        probe.inboundHeader = INBOUND;
        probe.serverSide = true;
        applyRegistry();

        assertThrows(IllegalStateException.class, () -> instance().receiveAndThrow());

        assertEquals(0, spans.size(), "No message was returned so no trace header exists; no span should be recorded");
        assertEquals(0, TraceContext.depth(), "No unclosed span may remain on the exception path");
        assertEquals(1, events.size(), "Probe event should still be recorded on exceptional exit");
    }

    @Test
    void headerInjectOnlySiteRecordsNoProbeEvent() throws Exception {
        // Enter an outer server span to simulate sending a message while handling an inbound request.
        assertTrue(TraceContext.enterServer(INBOUND, 1));
        Object headers = new Object();
        instance().writeHeaders(headers);

        assertSame(headers, probe.written, "Trace header must be injected into the target argument");
        assertEquals(0, events.size(),
                "Inject-only sites must not record probe events, otherwise Kafka send counts double "
                        + "and half measure enqueue time rather than round-trip");
        assertEquals(0, spans.size(), "An outer span is already active so no additional span should be opened here");
        assertEquals(1, TraceContext.depth(), "Outer span must remain active");
        TraceContext.exit();
    }

    @Test
    void headerInjectOnlySiteOpensClientSpanWhenNoOuterSpanExists() throws Exception {
        instance().writeHeaders(new Object());

        assertEquals(1, spans.size(),
                "Messages sent outside an inbound request (e.g., from a scheduled job) must start a "
                        + "client span as trace root so downstream snapshots correlate");
        assertEquals(TraceContext.KIND_CLIENT, spans.get(0)[4]);
        assertEquals(0, TraceContext.depth(), "Synthesized span must be closed on method exit");
        assertEquals(0, events.size(), "Inject-only site still records zero probe events");
    }

    @Test
    void nestedHeaderInjectionWritesHeaderOnlyOnce() throws Exception {
        assertTrue(TraceContext.enterServer(INBOUND, 1));
        instance().writeHeadersTwice(new Object());

        assertEquals(1, probe.writeCount,
                "Writing twice would append duplicate traceparent headers on append-only carriers "
                        + "like Kafka headers and double-count injections");
        assertEquals(1, TraceContext.depth(), "Outer span must remain active");
        TraceContext.exit();
    }

    @Test
    void capturedInboundHeaderCanBeRetrievedByTargetObject() throws Exception {
        probe.inboundHeader = INBOUND;
        Object call = new Object();

        Object returned = instance().startCall(call, new Object());

        assertSame(call, returned, "Return value must not be altered");
        assertEquals(INBOUND, ProbeRuntime.takeTraceHeader(call),
                "Captured header must be retrievable using the call object as key");
        assertEquals(0, events.size(), "Capture-only site records no probe events");
        assertEquals(0, spans.size(), "Capture-only site opens no span; span lifecycle belongs to the subsequent handler method");
    }

    @Test
    void capturedInboundHeaderIsRemovedAfterFirstRetrieval() throws Exception {
        probe.inboundHeader = INBOUND;
        Object call = new Object();
        instance().startCall(call, new Object());

        assertEquals(INBOUND, ProbeRuntime.takeTraceHeader(call));
        assertEquals(null, ProbeRuntime.takeTraceHeader(call),
                "Captured header must be removed upon retrieval to avoid unbounded table growth");
    }

    // ---------------- Target fixture setup ----------------

    private Sample instance() throws Exception {
        return newSample(null);
    }

    private Sample newSample(Object inbound) throws Exception {
        Class<?> type = instrumented();
        Object target = type.getDeclaredConstructor(Object.class).newInstance(inbound);
        return new Sample(type, target);
    }

    /** Reflective wrapper around the transformed class loaded by an isolated ClassLoader. */
    private static final class Sample {
        private final Class<?> type;
        private final Object target;

        Sample(Class<?> type, Object target) {
            this.type = type;
            this.target = target;
        }

        void send(Object destination, Object message) throws Exception {
            invoke("send", new Class<?>[]{Object.class, Object.class}, destination, message);
        }

        Object receive() throws Exception {
            return invoke("receive", new Class<?>[0]);
        }

        Object receiveAndThrow() throws Exception {
            return invoke("receiveAndThrow", new Class<?>[0]);
        }

        void writeHeaders(Object headers) throws Exception {
            invoke("writeHeaders", new Class<?>[]{Object.class}, headers);
        }

        void writeHeadersTwice(Object headers) throws Exception {
            invoke("writeHeadersTwice", new Class<?>[]{Object.class}, headers);
        }

        Object startCall(Object call, Object headers) throws Exception {
            return invoke("startCall", new Class<?>[]{Object.class, Object.class}, call, headers);
        }

        private Object invoke(String name, Class<?>[] types, Object... args) throws Exception {
            try {
                return type.getMethod(name, types).invoke(target, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                // Unwrap InvocationTargetException so assertions see the target method's own RuntimeException.
                if (e.getCause() instanceof RuntimeException) {
                    throw (RuntimeException) e.getCause();
                }
                throw e;
            }
        }
    }

    private Class<?> instrumented() throws Exception {
        byte[] original = readBytes();
        byte[] rewritten = new ProbeTransformer(registry).transform(
                getClass().getClassLoader(), SAMPLE_INTERNAL, null, null, original);
        assertNotNull(rewritten, "Target class was not transformed; test suite would verify nothing");
        // Override loadClass with child-first resolution for SAMPLE. Parent-first delegation would
        // load the untransformed class from the test classpath and pass assertions without testing
        // transformed bytecode.
        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve)
                    throws ClassNotFoundException {
                if (name.equals(SAMPLE)) {
                    Class<?> already = findLoadedClass(name);
                    if (already == null) {
                        already = defineClass(name, rewritten, 0, rewritten.length);
                    }
                    if (resolve) {
                        resolveClass(already);
                    }
                    return already;
                }
                return super.loadClass(name, resolve);
            }
        };
        Class<?> loaded = Class.forName(SAMPLE, true, loader);
        assertSame(loader, loaded.getClassLoader(),
                "Loaded class did not come from the transforming ClassLoader");
        return loaded;
    }

    private static byte[] readBytes() throws IOException {
        try (InputStream in = TraceInterceptPlanTest.class.getClassLoader()
                .getResourceAsStream(SAMPLE_INTERNAL + ".class")) {
            assertNotNull(in, "Could not locate target class bytecode resource");
            return in.readAllBytes();
        }
    }

    /** Recording test probe that captures callback arguments for test assertions. */
    private final class RecordingProbe implements Probe, ProbeRegistry.PrefixHinted {
        Object payloadSource;
        Object written;
        int writeCount;
        Object readFrom;
        Object captured;
        String inboundHeader;
        /** Whether this probe acts as a server entry or client exit in the current test. */
        boolean serverSide;

        @Override
        public String name() {
            return "sample";
        }

        @Override
        public String displayName() {
            return "Sample";
        }

        @Override
        public String[] classPrefixes() {
            return new String[]{"sample/"};
        }

        @Override
        public boolean matchesClass(String internalClassName) {
            return internalClassName.startsWith("sample/");
        }

        @Override
        public int traceKind() {
            return serverSide ? TRACE_SERVER : TRACE_CLIENT;
        }

        @Override
        public int traceKind(int eventType) {
            return traceKind();
        }

        @Override
        public String resolvePayload(int eventType, Object source) {
            payloadSource = source;
            return "sample";
        }

        @Override
        public boolean writeTraceparent(Object target, String traceparent) {
            written = target;
            writeCount++;
            return true;
        }

        @Override
        public String readTraceparent(Object source) {
            readFrom = source;
            return inboundHeader;
        }

        @Override
        public String captureTraceparent(Object source) {
            captured = source;
            return inboundHeader;
        }

        @Override
        public InterceptPlan planFor(String internalClassName, String methodName,
                                     String descriptor, int access) {
            switch (methodName) {
                case "send":
                    // Resolve payload from argument 0 and inject trace header into argument 1.
                    return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, 0, -1, 0).traceFrom(1);
                case "receive":
                case "receiveAndThrow":
                    return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, 0, -1, -2)
                            .traceFrom(InterceptPlan.TRACE_FROM_RETURN);
                case "writeHeaders":
                case "writeHeadersTwice":
                    return new InterceptPlan(InterceptPlan.KIND_TRACE_INJECT, 0, -1, 0);
                case "startCall":
                    return new InterceptPlan(InterceptPlan.KIND_TRACE_CAPTURE, 0, -1, 0)
                            .traceFrom(1);
                default:
                    return null;
            }
        }
    }
}
