package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.trace.TraceContext;
import io.vlinx.profiler.agent.trace.Traceparent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When a single inbound poll receives multiple traces, each distinct trace must record
 * its own server span.
 *
 * <p>A single Kafka {@code poll} returns a batch of records that often originate from
 * several distinct traces -- for example, three upstream services each publish one message
 * and the consumer fetches all three at once. Recording only the first header breaks the
 * remaining two traces in the consumer snapshot: the upstream snapshots show the outbound
 * sends, while the downstream snapshot is missing the corresponding consumer hops.
 *
 * <p>This test avoids depending on Kafka classes and uses a stub probe that returns
 * multiple inbound headers from one receive call. Header extraction from actual Kafka
 * records is covered by {@code MiddlewareTracePlanTest} and live Kafka integration targets.
 */
class TraceBatchTest {

    /** Three distinct traceparent headers from different traces. */
    private static final String TRACE_A =
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final String TRACE_B =
            "00-8a1b2c3d4e5f60718293a4b5c6d7e8f9-1a2b3c4d5e6f7a8b-01";
    private static final String TRACE_C =
            "00-0123456789abcdef0123456789abcdef-fedcba9876543210-01";
    /** Same trace ID as {@link #TRACE_A}, emitted from a different upstream span. */
    private static final String TRACE_A_OTHER_SPAN =
            "00-4bf92f3577b34da6a3ce929d0e0e4736-99f067aa0ba90299-01";

    private final List<long[]> spans = new ArrayList<>();

    @BeforeEach
    void setUp() {
        ProbeRuntime.reset();
        ProbeRuntime.setRecording(true);
        TraceContext.setEnabled(true);
        TraceContext.reset();
        spans.clear();
        TraceContext.setSink((hi, lo, span, parent, flags, kind, nameIdx, nanos, wait) ->
                spans.add(new long[]{hi, lo, span, parent, kind, nanos}));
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
    void pollBatchWithThreeTracesRecordsThreeSpans() {
        install(new BatchProbe(TRACE_A, TRACE_B, TRACE_C));

        poll();

        assertEquals(3, spans.size(), "Each trace in the batch must record a span");
        Set<String> traces = new LinkedHashSet<>();
        for (long[] span : spans) {
            traces.add(Traceparent.traceId(span[0], span[1]));
            assertEquals(TraceContext.KIND_SERVER, span[4], "Recorded batch spans must be server spans");
        }
        assertEquals(3, traces.size(), "All three recorded spans must carry distinct trace IDs");
        assertTrue(traces.contains("4bf92f3577b34da6a3ce929d0e0e4736"));
        assertTrue(traces.contains("8a1b2c3d4e5f60718293a4b5c6d7e8f9"));
        assertTrue(traces.contains("0123456789abcdef0123456789abcdef"));
        assertEquals(3, TraceContext.continuedCount(), "All three spans continue upstream traces");
    }

    @Test
    void additionalBatchSpansCountAsBatchShared() {
        install(new BatchProbe(TRACE_A, TRACE_B, TRACE_C));

        poll();

        // The poll duration belongs to the batch fetch itself and cannot be partitioned
        // per message, so all three spans carry the same duration. Counting shared spans
        // prevents callers from summing their durations as independent elapsed time.
        assertEquals(2, TraceContext.batchSharedCount(),
                "Two of the three spans share the batch poll duration");
        long first = spans.get(0)[5];
        for (long[] span : spans) {
            assertEquals(first, span[5], "All spans in the batch carry the same poll duration");
        }
    }

    @Test
    void singleTraceInBatchDoesNotCountAsShared() {
        install(new BatchProbe(TRACE_A));

        poll();

        assertEquals(1, spans.size());
        assertEquals(0, TraceContext.batchSharedCount(),
                "A batch with a single trace has no shared duration");
    }

    @Test
    void pollWithoutTraceHeadersRecordsNoSpans() {
        install(new BatchProbe());

        poll();

        // Messages without trace headers must not record spans; otherwise an untraced
        // consumer would emit thousands of disconnected single-span traces.
        assertEquals(0, spans.size());
    }

    /**
     * Multiple messages belonging to the same trace record only one span per poll.
     *
     * <p>If an upstream service publishes two messages from two different spans within the
     * same trace, their full {@code traceparent} strings differ in parent span ID while
     * sharing the same trace ID. Comparing whole strings would record duplicate spans for
     * the same trace in one poll.
     */
    @Test
    void multipleMessagesFromSameTraceRecordSingleSpan() {
        install(new BatchProbe(TRACE_A, TRACE_A_OTHER_SPAN, TRACE_B));

        poll();

        assertEquals(2, spans.size(), "Two messages from trace A collapse into one span, plus one for B");
    }

    /**
     * Simulates the Kafka {@code poll} entry/exit path.
     *
     * <p>Trace headers reside on the returned records and are unavailable on method entry,
     * so entry explicitly passes {@code null} for the trace source to avoid opening a new
     * root span before exit records the retroactive server spans.
     */
    private static void poll() {
        long token = ProbeRuntime.onEnterObject2(0, 0, new Object(), null);
        ProbeRuntime.onExitTraced(new Object(), 0, 0, token, false);
    }

    private static void install(Probe probe) {
        ProbeRuntime.setPayloadResolvers(new Probe[]{probe});
        ProbeRuntime.setTraceKinds(new int[]{probe.traceKind()});
        ProbeRuntime.setSplitProbes(new boolean[]{false});
        ProbeRuntime.setPayloadKinds(new int[]{ProbePayloadCache.KIND_RAW});
    }

    /**
     * Stub consumer probe that returns multiple inbound headers from a single receive call,
     * deduplicating by trace ID in the same way as the Kafka probe.
     */
    private static final class BatchProbe implements Probe {

        private final String[] headers;

        BatchProbe(String... headers) {
            this.headers = headers;
        }

        @Override
        public String[] readTraceparents(Object source) {
            List<String> out = new ArrayList<>();
            for (String header : headers) {
                boolean seen = false;
                for (String kept : out) {
                    if (Traceparent.sameTrace(kept, header)) {
                        seen = true;
                        break;
                    }
                }
                if (!seen) {
                    out.add(header);
                }
            }
            return out.isEmpty() ? null : out.toArray(new String[0]);
        }

        @Override
        public int traceKind() {
            return TRACE_SERVER;
        }

        @Override
        public String name() {
            return "batch";
        }

        @Override
        public String displayName() {
            return "Fake Consumer";
        }

        @Override
        public String resolvePayload(Object source) {
            return "poll orders";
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
