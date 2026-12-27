package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.trace.TraceContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Verifies cross-process Request Tracing interception points across the four middleware probes,
 * and ensures <b>no extra trace-only interception points are added when tracing is disabled</b>.
 *
 * <p>The second guarantee matters just as much as the first. Interception points added purely
 * for header injection (such as Kafka {@code send}) do not record probe events and only make
 * sense when tracing is enabled. Without this gate, sessions with tracing disabled would still
 * pay instrumentation overhead on hot paths like Kafka message production.
 *
 * <p>End-to-end round-trip durations and cross-snapshot trace correlation are verified against
 * live containers by {@code tools/checkpoint.sh}. These unit tests guard the exact method targets.
 */
class MiddlewareTracePlanTest {

    private static final int PUBLIC = 0x0001;

    @AfterEach
    void tearDown() {
        TraceContext.setEnabled(false);
    }

    // ---------------- Kafka ----------------

    private final KafkaProbe kafka = new KafkaProbe();

    private static final String PRODUCER = "org/apache/kafka/clients/producer/KafkaProducer";
    private static final String SEND_DESC =
            "(Lorg/apache/kafka/clients/producer/ProducerRecord;)Ljava/util/concurrent/Future;";

    @Test
    void kafkaProducerIsNotInstrumentedWhenTracingDisabled() {
        TraceContext.setEnabled(false);
        assertNull(kafka.planFor(PRODUCER, "send", SEND_DESC, PUBLIC));
        assertEquals(false, kafka.matchesClass(PRODUCER),
                "Class itself should not match when tracing is disabled, avoiding ASM parsing");
    }

    @Test
    void kafkaSendOnlyInjectsHeaderWithoutRecordingEventWhenTracingEnabled() {
        TraceContext.setEnabled(true);
        Probe.InterceptPlan plan = kafka.planFor(PRODUCER, "send", SEND_DESC, PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.KIND_TRACE_INJECT, plan.kind,
                "send() is asynchronous and only measures enqueueing; inject headers here "
                        + "while duration continues to be measured at ProduceRequestResult.await");
        assertEquals(0, plan.payloadObjectArgIndex,
                "Headers must be injected into argument 0 (ProducerRecord)");
    }

    @Test
    void kafkaAwaitCannotWriteHeaderAndIsNotTraceBoundary() {
        assertEquals(Probe.TRACE_NONE, kafka.traceKind(KafkaProbe.EVENT_SEND),
                "The record has already been sent when await() runs; treating it as a client "
                        + "boundary would count every message as a failed injection");
        assertEquals(Probe.TRACE_SERVER, kafka.traceKind(KafkaProbe.EVENT_POLL));
        assertEquals(Probe.TRACE_CLIENT, kafka.traceKind(KafkaProbe.EVENT_PRODUCE));
    }

    @Test
    void kafkaPollReadsHeadersFromReturnValue() {
        Probe.InterceptPlan plan = kafka.planFor(
                "org/apache/kafka/clients/consumer/KafkaConsumer", "poll",
                "(Ljava/time/Duration;)Lorg/apache/kafka/clients/consumer/ConsumerRecords;",
                PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.TRACE_FROM_RETURN, plan.traceObjectArgIndex,
                "Fetched ConsumerRecords batch is the return value and does not exist on entry");
    }

    // ---------------- JMS ----------------

    private final JmsProbe jms = new JmsProbe();

    @Test
    void jmsSendResolvesPayloadAndHeadersFromDifferentArguments() {
        Probe.InterceptPlan plan = jms.planFor("org/apache/activemq/artemis/jms/client/X",
                "send", "(Ljakarta/jms/Destination;Ljakarta/jms/Message;)V", PUBLIC);
        assertNotNull(plan);
        assertEquals(0, plan.payloadObjectArgIndex, "Payload string comes from Destination");
        assertEquals(1, plan.traceObjectArgIndex,
                "Headers must be written to Message; writing to Destination would not reach consumers");
    }

    @Test
    void jmsSendMessageOnlyOverloadUsesFirstArgumentForHeaders() {
        Probe.InterceptPlan plan = jms.planFor("org/apache/activemq/artemis/jms/client/X",
                "send", "(Ljakarta/jms/Message;)V", PUBLIC);
        assertNotNull(plan);
        assertEquals(-2, plan.payloadObjectArgIndex,
                "Payload string can only be queried from the MessageProducer receiver");
        assertEquals(0, plan.traceObjectArgIndex);
    }

    @Test
    void jmsSendWithDeliveryOptionsFindsMessageArgument() {
        // send(destination, message, deliveryMode, priority, timeToLive)
        Probe.InterceptPlan plan = jms.planFor("org/apache/activemq/artemis/jms/client/X",
                "send", "(Ljakarta/jms/Destination;Ljakarta/jms/Message;IIJ)V", PUBLIC);
        assertNotNull(plan);
        assertEquals(1, plan.traceObjectArgIndex);
    }

    @Test
    void jmsReceiveReadsHeadersFromReturnValue() {
        Probe.InterceptPlan plan = jms.planFor("org/apache/activemq/artemis/jms/client/X",
                "receive", "(J)Ljakarta/jms/Message;", PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.TRACE_FROM_RETURN, plan.traceObjectArgIndex);
    }

    @Test
    void jmsSendAndReceiveHaveOppositeTraceBoundaries() {
        assertEquals(Probe.TRACE_CLIENT, jms.traceKind(JmsProbe.EVENT_SEND));
        assertEquals(Probe.TRACE_SERVER, jms.traceKind(JmsProbe.EVENT_RECEIVE),
                "send is an outbound boundary while receive is an inbound boundary; "
                        + "a single probe-level traceKind cannot represent both");
    }

    // ---------------- gRPC ----------------

    private final GrpcClientProbe grpcClient = new GrpcClientProbe();
    private final GrpcServerProbe grpcServer = new GrpcServerProbe();

    private static final String CALL_IMPL = "io/grpc/internal/ClientCallImpl";
    private static final String START_DESC =
            "(Lio/grpc/ClientCall$Listener;Lio/grpc/Metadata;)V";
    private static final String HANDLER = "io/grpc/stub/ServerCalls$UnaryServerCallHandler";
    private static final String START_CALL_DESC =
            "(Lio/grpc/ServerCall;Lio/grpc/Metadata;)Lio/grpc/ServerCall$Listener;";

    @Test
    void grpcUsesDedicatedStartHooksEvenWhenTracingDisabled() {
        TraceContext.setEnabled(false);
        assertEquals(Probe.InterceptPlan.KIND_GRPC_START, grpcClient.planFor(CALL_IMPL, "start", START_DESC, PUBLIC).kind);
        assertEquals(Probe.InterceptPlan.KIND_GRPC_SERVER_START, grpcServer.planFor(HANDLER, "startCall", START_CALL_DESC, PUBLIC).kind);
    }

    @Test
    void grpcClientInjectsHeadersInStartLayerNotTimingLayer() {
        TraceContext.setEnabled(true);
        Probe.InterceptPlan plan = grpcClient.planFor(CALL_IMPL, "start", START_DESC, PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.KIND_GRPC_START, plan.kind);
        assertEquals(1, plan.traceObjectArgIndex, "Headers must be written into argument 1 (Metadata)");
        assertEquals(Probe.TRACE_CLIENT_ELSEWHERE, grpcClient.traceKind(),
                "The timing layer only opens the span; treating it as a regular client boundary "
                        + "would record a failed injection on every call even though headers were written");
    }

    @Test
    void grpcServerCapturesInboundHeadersAtStartCall() {
        TraceContext.setEnabled(true);
        Probe.InterceptPlan plan = grpcServer.planFor(HANDLER, "startCall", START_CALL_DESC,
                PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.KIND_GRPC_SERVER_START, plan.kind);
        assertEquals(0, plan.payloadObjectArgIndex, "Key is the ServerCall for this invocation");
        assertEquals(1, plan.traceObjectArgIndex, "Headers are read from argument 1 (Metadata)");
        assertEquals(Probe.TRACE_SERVER, grpcServer.traceKind());
    }

    @Test
    void grpcOnHalfCloseRemainsSplitPoint() {
        TraceContext.setEnabled(true);
        Probe.InterceptPlan plan = grpcServer.planFor(
                "io/grpc/stub/ServerCalls$UnaryServerCallHandler$UnaryServerCallListener",
                "onHalfClose", "()V", PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.KIND_SPLIT, plan.kind,
                "Split point must stay on onHalfClose; user handler code has not run yet in startCall");
    }
}
