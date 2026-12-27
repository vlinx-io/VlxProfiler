package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.trace.Traceparent;

import java.lang.reflect.Method;

/**
 * JMS probe: records message send and receive durations grouped by destination (queue or topic).
 *
 * <p>Payloads have the form {@code send orders} or {@code receive orders}.
 *
 * <h2>Target classes</h2>
 *
 * <p>{@code jakarta.jms.MessageProducer} and {@code MessageConsumer} are interfaces without method
 * bodies, so concrete broker client packages are matched by prefix and methods are recognized by
 * descriptor signatures referencing {@code jakarta.jms.Message} or {@code javax.jms.Message}.
 *
 * <h2>Synchronous vs. asynchronous sends</h2>
 *
 * <p>Default JMS delivery is {@code PERSISTENT}, for which broker clients (such as Artemis with
 * {@code blockOnDurableSend=true}) block on broker disk sync and acknowledgment. Non-persistent
 * sends return immediately without broker ack and naturally measure near-zero latency. Overloads
 * accepting a {@code CompletionListener} are asynchronous and intentionally skipped here so
 * sub-microsecond enqueue times are not mixed into synchronous send metrics.
 */
final class JmsProbe implements Probe, ProbeRegistry.PrefixHinted {

    /** Matches {@code ProbeTransformer.RECEIVER_ARG}: resolve payload from {@code this}. */
    private static final int RECEIVER_ARG = -2;

    static final int EVENT_SEND = 0;
    static final int EVENT_RECEIVE = 1;

    private static final String MESSAGE_JAKARTA = "Ljakarta/jms/Message;";
    private static final String MESSAGE_JAVAX = "Ljavax/jms/Message;";
    private static final String DEST_JAKARTA = "(Ljakarta/jms/";
    private static final String DEST_JAVAX = "(Ljavax/jms/";

    private static final ClassValue<Accessor> ACCESSORS = new ClassValue<Accessor>() {
        @Override
        protected Accessor computeValue(Class<?> type) {
            return Accessor.of(type);
        }
    };

    @Override
    public String name() {
        return "jms";
    }

    @Override
    public String displayName() {
        return "JMS";
    }

    /** Queue and topic names are fixed logical identifiers and require no literal normalization. */
    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    @Override
    public String[] classPrefixes() {
        // Common JMS broker client packages; unlisted vendor clients can be covered via CustomProbe.
        return new String[]{
                // ActiveMQ Artemis (both jakarta and javax clients share this package)
                "org/apache/activemq/artemis/jms/client/",
                // ActiveMQ 5
                "org/apache/activemq/ActiveMQMessage",
                // Qpid JMS (AMQP)
                "org/apache/qpid/jms/",
                // IBM MQ
                "com/ibm/mq/jakarta/jms/", "com/ibm/mq/jms/",
                // RabbitMQ JMS client
                "com/rabbitmq/jms/client/",
        };
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        for (String prefix : classPrefixes()) {
            if (internalClassName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        // Skip abstract, native, bridge, and synthetic methods to avoid verify errors or double counting.
        if ((access & 0x0400) != 0 || (access & 0x0100) != 0
                || (access & 0x0040) != 0 || (access & 0x1000) != 0) {
            return null;
        }
        if ("send".equals(methodName) && isSyncSend(descriptor)) {
            // If parameter 0 is an explicit Destination, resolve the destination name from arg 0;
            // otherwise (send(Message, ...)), resolve the default destination from the producer (this).
            int argIndex = startsWithDestination(descriptor) ? 0 : RECEIVER_ARG;
            InterceptPlan plan =
                    new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_SEND, -1, argIndex);
            // Payload comes from the Destination/producer, whereas traceparent must be injected into the Message argument.
            return plan.traceFrom(messageArgIndex(descriptor));
        }
        if (isReceive(methodName, descriptor)) {
            // The received Message is the return value and can only be read for traceparent on method exit.
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_RECEIVE, -1, RECEIVER_ARG)
                    .traceFrom(InterceptPlan.TRACE_FROM_RETURN);
        }
        return null;
    }

    /**
     * Check whether {@code send} is a synchronous JMS send: must accept a {@code Message} parameter
     * and must not accept a {@code CompletionListener}.
     */
    private static boolean isSyncSend(String descriptor) {
        if (!descriptor.contains(MESSAGE_JAKARTA) && !descriptor.contains(MESSAGE_JAVAX)) {
            return false;
        }
        return !descriptor.contains("CompletionListener;");
    }

    /**
     * Find the parameter index of {@code Message} across {@code send(Message)},
     * {@code send(Destination, Message)}, and {@code send(Destination, Message, int, int, long)}.
     */
    private static int messageArgIndex(String descriptor) {
        int end = descriptor.indexOf(')');
        int index = 0;
        int i = 1;
        while (i > 0 && i < end) {
            char c = descriptor.charAt(i);
            if (c == 'L') {
                int semi = descriptor.indexOf(';', i);
                if (semi < 0 || semi > end) {
                    return -1;
                }
                String type = descriptor.substring(i, semi + 1);
                if (MESSAGE_JAKARTA.equals(type) || MESSAGE_JAVAX.equals(type)) {
                    return index;
                }
                i = semi + 1;
            } else if (c == '[') {
                i++;
                continue;   // Array dimension prefix belongs to the current parameter
            } else {
                i++;
            }
            index++;
        }
        return -1;
    }

    private static boolean startsWithDestination(String descriptor) {
        if (!descriptor.startsWith(DEST_JAKARTA) && !descriptor.startsWith(DEST_JAVAX)) {
            return false;
        }
        // Matches leading Destination, Queue, or Topic parameters, excluding leading Message overloads.
        return !descriptor.startsWith("(" + MESSAGE_JAKARTA)
                && !descriptor.startsWith("(" + MESSAGE_JAVAX);
    }

    /**
     * Match {@code receive()}, {@code receive(long)}, and {@code receiveNoWait()} returning a JMS
     * {@code Message}. {@code receiveNoWait} is included so tight non-blocking polling loops are visible.
     */
    private static boolean isReceive(String methodName, String descriptor) {
        if (!"receive".equals(methodName) && !"receiveNoWait".equals(methodName)) {
            return false;
        }
        return descriptor.endsWith(")" + MESSAGE_JAKARTA)
                || descriptor.endsWith(")" + MESSAGE_JAVAX);
    }

    /**
     * Resolve the destination name from a {@code Destination}, {@code MessageProducer}, or
     * {@code MessageConsumer} using read-only no-arg getters without touching the message body.
     */
    @Override
    public String resolvePayload(int eventType, Object source) {
        String verb = eventType == EVENT_SEND ? "send" : "receive";
        String destination = destinationNameOf(source, true);
        return destination == null ? verb : verb + " " + destination;
    }

    /**
     * @param mayRecurse {@code true} when {@code source} may be a producer/consumer wrapping a {@code Destination}
     */
    private static String destinationNameOf(Object source, boolean mayRecurse) {
        if (source == null) {
            return null;
        }
        Accessor accessor = ACCESSORS.get(source.getClass());
        String name = invokeString(accessor.queueName, source);
        if (name != null) {
            return name;
        }
        name = invokeString(accessor.topicName, source);
        if (name != null) {
            return name;
        }
        if (!mayRecurse) {
            return null;
        }
        for (Method getter : new Method[]{accessor.destination, accessor.queue, accessor.topic}) {
            if (getter == PayloadAccessors.NONE) {
                continue;
            }
            try {
                Object dest = getter.invoke(source);
                String resolved = destinationNameOf(dest, false);
                if (resolved != null) {
                    return resolved;
                }
            } catch (Throwable ignored) {
                // Try next destination getter
            }
        }
        return null;
    }

    private static String invokeString(Method getter, Object target) {
        if (getter == PayloadAccessors.NONE) {
            return null;
        }
        try {
            return PayloadAccessors.stringify(getter.invoke(target));
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * JMS acts as a distributed tracing boundary in both directions: outbound on send, inbound on
     * receive. The no-arg {@link #traceKind()} enables tracing participation; direction is selected
     * per event type in {@link #traceKind(int)}.
     */
    @Override
    public int traceKind() {
        return TRACE_CLIENT;
    }

    @Override
    public int traceKind(int eventType) {
        return eventType == EVENT_RECEIVE ? TRACE_SERVER : TRACE_CLIENT;
    }

    /**
     * Inject {@code traceparent} as a JMS String message property via {@code setStringProperty}.
     *
     * <p>{@code traceparent} is a valid Java/JMS property identifier (letters only, no hyphens).
     * Returns {@code false} without mutating private fields if the message is in read-only mode.
     */
    @Override
    public boolean writeTraceparent(Object target, String traceparent) {
        if (target == null || traceparent == null) {
            return false;
        }
        Method setter = PROPERTY_WRITERS.get(target.getClass());
        if (setter == TraceAccessors.NONE) {
            return false;
        }
        try {
            setter.invoke(target, Traceparent.HEADER, traceparent);
            return true;
        } catch (Throwable t) {
            // Message properties are read-only (e.g. re-sending a received message without clearing properties)
            return false;
        }
    }

    /** Read {@code traceparent} from a received JMS {@code Message}, or {@code null} if absent. */
    @Override
    public String readTraceparent(Object source) {
        if (source == null) {
            return null;
        }
        Method getter = PROPERTY_READERS.get(source.getClass());
        if (getter == TraceAccessors.NONE) {
            return null;
        }
        try {
            Object value = getter.invoke(source, Traceparent.HEADER);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static final ClassValue<Method> PROPERTY_WRITERS = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            return TraceAccessors.find(type, "setStringProperty", String.class, String.class);
        }
    };

    private static final ClassValue<Method> PROPERTY_READERS = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            return TraceAccessors.find(type, "getStringProperty", String.class);
        }
    };

    /** Cached destination getters for a producer, consumer, or destination implementation class. */
    private static final class Accessor {
        final Method queueName;
        final Method topicName;
        final Method destination;
        final Method queue;
        final Method topic;

        Accessor(Method queueName, Method topicName, Method destination, Method queue,
                 Method topic) {
            this.queueName = queueName;
            this.topicName = topicName;
            this.destination = destination;
            this.queue = queue;
            this.topic = topic;
        }

        static Accessor of(Class<?> type) {
            // Resolve via PayloadAccessors on public JMS interfaces so package-private broker
            // implementation classes do not trigger IllegalAccessException.
            return new Accessor(PayloadAccessors.find(type, "getQueueName", true),
                    PayloadAccessors.find(type, "getTopicName", true),
                    PayloadAccessors.find(type, "getDestination", false),
                    PayloadAccessors.find(type, "getQueue", false),
                    PayloadAccessors.find(type, "getTopic", false));
        }
    }
}
