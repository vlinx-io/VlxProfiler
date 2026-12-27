package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies interception points selected by the middleware probes (Kafka, gRPC, and JMS).
 *
 * <p>Guards the exact target methods so instrumentation stays on real round-trip or lifecycle
 * boundaries rather than non-blocking buffer appends or lazy wrapper constructors.
 */
class MiddlewareProbePlanTest {

    private static final int PUBLIC = 0x0001;
    private static final int STATIC = 0x0008;
    private static final int ABSTRACT = 0x0400;
    private static final int SYNTHETIC = 0x1000;

    // ---------------- Kafka ----------------

    private final KafkaProbe kafka = new KafkaProbe();

    @Test
    void kafkaInterceptsBrokerAckLatchWaitRatherThanAccumulatorSend() {
        // KafkaProducer.send only appends to RecordAccumulator; broker ack wait happens in ProduceRequestResult.await
        assertNull(kafka.planFor("org/apache/kafka/clients/producer/KafkaProducer", "send",
                "(Lorg/apache/kafka/clients/producer/ProducerRecord;)"
                        + "Ljava/util/concurrent/Future;", PUBLIC));

        Probe.InterceptPlan plan = kafka.planFor(
                "org/apache/kafka/clients/producer/internals/ProduceRequestResult",
                "await", "()V", PUBLIC);
        assertNotNull(plan);
        assertEquals(KafkaProbe.EVENT_SEND, plan.eventType);
        // Resolve topicPartition() from the receiver ('this')
        assertEquals(-2, plan.payloadObjectArgIndex);
    }

    @Test
    void kafkaAlsoInterceptsTimedAwaitOverload() {
        assertNotNull(kafka.planFor(
                "org/apache/kafka/clients/producer/internals/ProduceRequestResult",
                "await", "(JLjava/util/concurrent/TimeUnit;)Z", PUBLIC));
    }

    @Test
    void kafkaConsumerInterceptsPoll() {
        Probe.InterceptPlan plan = kafka.planFor("org/apache/kafka/clients/consumer/KafkaConsumer",
                "poll", "(Ljava/time/Duration;)Lorg/apache/kafka/clients/consumer/ConsumerRecords;",
                PUBLIC);
        assertNotNull(plan);
        assertEquals(KafkaProbe.EVENT_POLL, plan.eventType);
    }

    @Test
    void kafkaIgnoresInternalPollHelpersNotReturningConsumerRecords() {
        assertNull(kafka.planFor("org/apache/kafka/clients/consumer/KafkaConsumer", "poll",
                "(J)V", PUBLIC));
    }

    @Test
    void kafkaSkipsSyntheticMethods() {
        assertNull(kafka.planFor(
                "org/apache/kafka/clients/producer/internals/ProduceRequestResult",
                "await", "()V", PUBLIC | SYNTHETIC));
    }

    @Test
    void kafkaMatchesOnlyProduceResultAndConsumerWhenTracingDisabled() {
        assertFalse(kafka.matchesClass("org/apache/kafka/clients/producer/KafkaProducer"));
        assertTrue(kafka.matchesClass(
                "org/apache/kafka/clients/producer/internals/ProduceRequestResult"));
        assertTrue(kafka.matchesClass("org/apache/kafka/clients/consumer/KafkaConsumer"));
    }

    // ---------------- gRPC ----------------

    private final GrpcClientProbe grpcClient = new GrpcClientProbe();
    private final GrpcServerProbe grpcServer = new GrpcServerProbe();

    @Test
    void grpcClientInterceptsFourArgBlockingUnaryOverload() {
        Probe.InterceptPlan plan = grpcClient.planFor("io/grpc/stub/ClientCalls",
                "blockingUnaryCall",
                "(Lio/grpc/Channel;Lio/grpc/MethodDescriptor;Lio/grpc/CallOptions;"
                        + "Ljava/lang/Object;)Ljava/lang/Object;", PUBLIC | STATIC);
        assertNotNull(plan);
        // Full method name comes from parameter 1 (MethodDescriptor)
        assertEquals(1, plan.payloadObjectArgIndex);
    }

    @Test
    void grpcAsyncUnaryCapturesScopeWhileTwoArgBlockingOverloadReliesOnTransportCall() {
        assertNotNull(grpcClient.planFor("io/grpc/stub/ClientCalls", "asyncUnaryCall",
                "(Lio/grpc/ClientCall;Ljava/lang/Object;Lio/grpc/stub/StreamObserver;)V",
                PUBLIC | STATIC));
        // Two-argument blockingUnaryCall lacks MethodDescriptor and is covered by transport start/close
        assertNull(grpcClient.planFor("io/grpc/stub/ClientCalls", "blockingUnaryCall",
                "(Lio/grpc/ClientCall;Ljava/lang/Object;)Ljava/lang/Object;", PUBLIC | STATIC));
    }

    /** Async streaming shapes open distinct scope event types; round-trip timing comes from transport start/onClose. */
    @Test
    void grpcAsyncStreamingShapesEachOpenDistinctStreamScopes() {
        Probe.InterceptPlan server = grpcClient.planFor("io/grpc/stub/ClientCalls",
                "asyncServerStreamingCall",
                "(Lio/grpc/ClientCall;Ljava/lang/Object;Lio/grpc/stub/StreamObserver;)V",
                PUBLIC | STATIC);
        assertNotNull(server);
        assertEquals(Probe.InterceptPlan.KIND_STREAM_SCOPE, server.kind);
        assertEquals(0, server.payloadObjectArgIndex,
                "full method name is resolved from the call metadata captured at newCall");

        String streamingDesc = "(Lio/grpc/ClientCall;Lio/grpc/stub/StreamObserver;)"
                + "Lio/grpc/stub/StreamObserver;";
        Probe.InterceptPlan client = grpcClient.planFor("io/grpc/stub/ClientCalls",
                "asyncClientStreamingCall", streamingDesc, PUBLIC | STATIC);
        Probe.InterceptPlan bidi = grpcClient.planFor("io/grpc/stub/ClientCalls",
                "asyncBidiStreamingCall", streamingDesc, PUBLIC | STATIC);
        assertNotNull(client);
        assertNotNull(bidi);
        assertEquals(Probe.InterceptPlan.KIND_STREAM_SCOPE, client.kind);
        assertEquals(Probe.InterceptPlan.KIND_STREAM_SCOPE, bidi.kind);
        assertTrue(server.eventType != client.eventType
                && client.eventType != bidi.eventType
                && server.eventType != bidi.eventType);
    }

    @Test
    void grpcMethodNameBindsAtPublicNewCallEntry() {
        Probe.InterceptPlan plan = grpcClient.planFor("io/grpc/internal/ManagedChannelImpl$RealChannel",
                "newCall", "(Lio/grpc/MethodDescriptor;Lio/grpc/CallOptions;)Lio/grpc/ClientCall;", PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.KIND_GRPC_METADATA, plan.kind);
        assertEquals(0, plan.payloadObjectArgIndex);
        assertNull(grpcClient.planFor("io/grpc/internal/ManagedChannelImpl$ChannelStreamProvider", "newStream",
                "(Lio/grpc/MethodDescriptor;Lio/grpc/CallOptions;Lio/grpc/Metadata;Lio/grpc/Context;)Lio/grpc/internal/ClientStream;", PUBLIC));
    }

    @Test
    void grpcListenerAndCallCaptureMessageCountsAndTerminalStatus() {
        String adapter = "io/grpc/stub/ClientCalls$StreamObserverToCallListenerAdapter";
        assertNull(grpcClient.planFor(adapter, "onStart", "()V", 0));
        assertEquals(Probe.InterceptPlan.KIND_GRPC_RECEIVE,
                grpcClient.planFor(adapter,"onMessage","(Ljava/lang/Object;)V",PUBLIC).kind);
        assertEquals(Probe.InterceptPlan.KIND_GRPC_CLOSE,
                grpcClient.planFor(adapter,"onClose","(Lio/grpc/Status;Lio/grpc/Metadata;)V",PUBLIC).kind);
        assertEquals(Probe.InterceptPlan.KIND_GRPC_START,
                grpcClient.planFor("io/grpc/internal/ClientCallImpl","start",
                        "(Lio/grpc/ClientCall$Listener;Lio/grpc/Metadata;)V",PUBLIC).kind);
        assertEquals(Probe.InterceptPlan.KIND_GRPC_SEND,
                grpcClient.planFor("io/grpc/internal/ClientCallImpl","sendMessage","(Ljava/lang/Object;)V",PUBLIC).kind);
    }

    @Test
    void grpcBlockingServerStreamingCorrelatesByQueuingListener() {
        Probe.InterceptPlan scope=grpcClient.planFor("io/grpc/stub/ClientCalls","blockingServerStreamingCall",
                "(Lio/grpc/Channel;Lio/grpc/MethodDescriptor;Lio/grpc/CallOptions;Ljava/lang/Object;)Ljava/util/Iterator;",PUBLIC|STATIC);
        assertNotNull(scope); assertEquals(Probe.InterceptPlan.KIND_STREAM_SCOPE,scope.kind);
        assertEquals(1,scope.payloadObjectArgIndex);
        assertNull(grpcClient.planFor("io/grpc/stub/ClientCalls$BlockingResponseStream","listener",
                "()Lio/grpc/stub/ClientCalls$StartableListener;",0));
        String queuing="io/grpc/stub/ClientCalls$BlockingResponseStream$QueuingListener";
        assertEquals(Probe.InterceptPlan.KIND_GRPC_RECEIVE,
                grpcClient.planFor(queuing,"onMessage","(Ljava/lang/Object;)V",PUBLIC).kind);
        assertEquals(Probe.InterceptPlan.KIND_GRPC_CLOSE,
                grpcClient.planFor(queuing,"onClose","(Lio/grpc/Status;Lio/grpc/Metadata;)V",PUBLIC).kind);
    }

    @Test
    void grpcClientMatchesStreamingAdapterAndChannelClasses() {
        assertTrue(grpcClient.matchesClass(
                "io/grpc/stub/ClientCalls$StreamObserverToCallListenerAdapter"));
        assertTrue(grpcClient.matchesClass("io/grpc/stub/ClientCalls$BlockingResponseStream"));
        assertTrue(grpcClient.matchesClass(
                "io/grpc/stub/ClientCalls$BlockingResponseStream$QueuingListener"));
        assertTrue(grpcClient.matchesClass(
                "io/grpc/internal/ManagedChannelImpl$ChannelStreamProvider"));
        assertTrue(grpcClient.matchesClass("io/grpc/internal/ManagedChannelImpl"));
    }

    @Test
    void grpcServerIsSplitProbeInterceptingUserDispatchCallback() {
        assertTrue(grpcServer.isSplit());
        assertFalse(grpcClient.isSplit());
        Probe.InterceptPlan plan = grpcServer.planFor(
                "io/grpc/stub/ServerCalls$UnaryServerCallHandler$UnaryServerCallListener",
                "onHalfClose", "()V", PUBLIC);
        assertNotNull(plan);
        assertEquals(Probe.InterceptPlan.KIND_SPLIT, plan.kind);
        assertEquals(-2, plan.payloadObjectArgIndex);
    }

    @Test
    void grpcServerStartCallCorrelatesCallWithoutEmittingHandlerSplitEvent() {
        // startCall only constructs and returns the listener before user service code runs
        assertEquals(Probe.InterceptPlan.KIND_GRPC_SERVER_START,grpcServer.planFor("io/grpc/stub/ServerCalls$UnaryServerCallHandler",
                "startCall", "(Lio/grpc/ServerCall;Lio/grpc/Metadata;)Lio/grpc/ServerCall$Listener;",
                PUBLIC).kind);
    }

    @Test
    void grpcClientAndServerProbesHaveDistinctNamesAndDisjointClassMatches() {
        assertEquals("grpcclient", grpcClient.name());
        assertEquals("grpc", grpcServer.name());
        assertFalse(grpcClient.matchesClass(
                "io/grpc/stub/ServerCalls$UnaryServerCallHandler$UnaryServerCallListener"));
        assertFalse(grpcServer.matchesClass("io/grpc/stub/ClientCalls"));
    }

    // ---------------- JMS ----------------

    private final JmsProbe jms = new JmsProbe();

    @Test
    void jmsInterceptsSynchronousSend() {
        Probe.InterceptPlan plan = jms.planFor(
                "org/apache/activemq/artemis/jms/client/ActiveMQMessageProducer", "send",
                "(Ljakarta/jms/Message;)V", PUBLIC);
        assertNotNull(plan);
        assertEquals(JmsProbe.EVENT_SEND, plan.eventType);
        // Parameter 0 is the Message, so destination is resolved from the producer receiver ('this')
        assertEquals(-2, plan.payloadObjectArgIndex);
    }

    @Test
    void jmsResolvesDestinationDirectlyFromLeadingDestinationParameter() {
        Probe.InterceptPlan plan = jms.planFor(
                "org/apache/activemq/artemis/jms/client/ActiveMQMessageProducer", "send",
                "(Ljakarta/jms/Destination;Ljakarta/jms/Message;)V", PUBLIC);
        assertNotNull(plan);
        assertEquals(0, plan.payloadObjectArgIndex);
    }

    @Test
    void jmsSkipsAsyncSendOverloadsWithCompletionListener() {
        assertNull(jms.planFor(
                "org/apache/activemq/artemis/jms/client/ActiveMQMessageProducer", "send",
                "(Ljakarta/jms/Message;Ljakarta/jms/CompletionListener;)V", PUBLIC));
        assertNull(jms.planFor(
                "org/apache/activemq/artemis/jms/client/ActiveMQMessageProducer", "send",
                "(Ljakarta/jms/Destination;Ljakarta/jms/Message;IIJ"
                        + "Ljakarta/jms/CompletionListener;)V", PUBLIC));
    }

    @Test
    void jmsInterceptsAllThreeReceiveForms() {
        for (String descriptor : new String[]{"()Ljakarta/jms/Message;",
                "(J)Ljakarta/jms/Message;"}) {
            Probe.InterceptPlan plan = jms.planFor(
                    "org/apache/activemq/artemis/jms/client/ActiveMQMessageConsumer", "receive",
                    descriptor, PUBLIC);
            assertNotNull(plan, descriptor);
            assertEquals(JmsProbe.EVENT_RECEIVE, plan.eventType);
        }
        assertNotNull(jms.planFor(
                "org/apache/activemq/artemis/jms/client/ActiveMQMessageConsumer", "receiveNoWait",
                "()Ljakarta/jms/Message;", PUBLIC));
    }

    @Test
    void jmsRecognizesLegacyJavaxPackage() {
        assertNotNull(jms.planFor("com/rabbitmq/jms/client/RMQMessageProducer", "send",
                "(Ljavax/jms/Message;)V", PUBLIC));
    }

    @Test
    void jmsSkipsAbstractMethods() {
        assertNull(jms.planFor(
                "org/apache/activemq/artemis/jms/client/ActiveMQMessageProducer", "send",
                "(Ljakarta/jms/Message;)V", PUBLIC | ABSTRACT));
    }

    // ---------------- ProbeRegistry ----------------

    @Test
    void middlewareProbesAreRegisteredAndMatchedByPrefixFilter() {
        ProbeRegistry registry = ProbeRegistry.createDefault();
        for (String name : new String[]{"kafka", "grpc", "grpcclient", "jms"}) {
            assertTrue(registry.contains(name), name + " is not registered");
        }
        assertTrue(registry.mightMatch(
                "org/apache/kafka/clients/producer/internals/ProduceRequestResult"));
        assertTrue(registry.mightMatch("io/grpc/stub/ClientCalls"));
        assertTrue(registry.mightMatch(
                "org/apache/activemq/artemis/jms/client/ActiveMQMessageProducer"));
    }
}
