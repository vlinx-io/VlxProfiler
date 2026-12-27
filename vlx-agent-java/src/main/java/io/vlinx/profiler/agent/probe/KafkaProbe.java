package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.trace.TraceContext;
import io.vlinx.profiler.agent.trace.Traceparent;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Kafka probe: records producer broker-ack wait times and consumer {@code poll} durations.
 *
 * <p>Payloads have the form {@code send orders-2} (topic and partition) on the producer side and
 * {@code poll orders} on the consumer side.
 *
 * <h2>Why producer timing intercepts {@code ProduceRequestResult.await} instead of {@code KafkaProducer.send}</h2>
 *
 * <p>{@code KafkaProducer.send()} is asynchronous: it serializes the record, appends it to
 * {@code RecordAccumulator}, and returns immediately while a background {@code Sender} thread
 * transmits batches to the broker. Timing {@code send()} only measures in-memory serialization.
 *
 * <p>Actual blocking wait occurs when the caller awaits {@code FutureRecordMetadata.get()}, which
 * delegates to {@code ProduceRequestResult.await()} (backed by a {@code CountDownLatch} released on
 * broker acknowledgment) and exposes {@code topicPartition()}. Fire-and-forget asynchronous sends
 * that never await the returned {@code Future} are intentionally not timed as synchronous round trips.
 *
 * <h2>Consumer side</h2>
 *
 * <p>Intercepts {@code KafkaConsumer.poll}, whose duration includes time spent waiting for records.
 */
final class KafkaProbe implements Probe, ProbeRegistry.PrefixHinted {

    /** Matches {@code ProbeTransformer.RECEIVER_ARG}: resolve payload from {@code this}. */
    private static final int RECEIVER_ARG = -2;

    static final int EVENT_SEND = 0;
    static final int EVENT_POLL = 1;
    /**
     * Header-injection-only hook at {@code KafkaProducer.send}.
     *
     * <p>Emits <b>no probe timing event</b> (send latency is still measured exclusively by
     * {@link #EVENT_SEND} on {@code ProduceRequestResult.await}), used solely to inject
     * {@code traceparent} into {@code ProducerRecord.headers()} before dispatch and label the trace
     * span {@code send <topic>}.
     */
    static final int EVENT_PRODUCE = 2;

    private static final String PRODUCE_RESULT =
            "org/apache/kafka/clients/producer/internals/ProduceRequestResult";
    private static final String CONSUMER = "org/apache/kafka/clients/consumer/KafkaConsumer";
    private static final String PRODUCER = "org/apache/kafka/clients/producer/KafkaProducer";

    /** Cached reflective getters per concrete Kafka client class. */
    private static final ClassValue<Accessor> ACCESSORS = new ClassValue<Accessor>() {
        @Override
        protected Accessor computeValue(Class<?> type) {
            return Accessor.of(type);
        }
    };

    @Override
    public String name() {
        return "kafka";
    }

    @Override
    public String displayName() {
        return "Kafka";
    }

    /**
     * Topic names are static logical identifiers; raw grouping prevents distinct topics such as
     * {@code orders-2024} and {@code orders-2025} from being merged by numeric normalization.
     */
    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{"org/apache/kafka/clients/"};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        if (PRODUCE_RESULT.equals(internalClassName) || CONSUMER.equals(internalClassName)) {
            return true;
        }
        // Only instrument KafkaProducer when distributed tracing is enabled so non-tracing sessions
        // pay zero overhead on KafkaProducer.send().
        return TraceContext.isEnabled() && PRODUCER.equals(internalClassName);
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        // Skip abstract, native, bridge, and synthetic methods.
        if ((access & 0x0400) != 0 || (access & 0x0100) != 0
                || (access & 0x0040) != 0 || (access & 0x1000) != 0) {
            return null;
        }
        if (PRODUCE_RESULT.equals(internalClassName) && "await".equals(methodName)) {
            // Match both no-arg await() and timed await(long, TimeUnit); resolve topicPartition from 'this'.
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_SEND, -1, RECEIVER_ARG);
        }
        if (CONSUMER.equals(internalClassName) && "poll".equals(methodName)
                && descriptor.endsWith(")Lorg/apache/kafka/clients/consumer/ConsumerRecords;")) {
            // Extract inbound traceparent headers from the returned ConsumerRecords batch on exit.
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_POLL, -1, RECEIVER_ARG)
                    .traceFrom(InterceptPlan.TRACE_FROM_RETURN);
        }
        if (TraceContext.isEnabled() && PRODUCER.equals(internalClassName)
                && "send".equals(methodName)
                && descriptor.startsWith("(Lorg/apache/kafka/clients/producer/ProducerRecord;")) {
            // Inject traceparent into ProducerRecord headers without recording a probe timing event;
            // headers become read-only once dispatched, so injection cannot wait until await().
            return new InterceptPlan(InterceptPlan.KIND_TRACE_INJECT, EVENT_PRODUCE, -1, 0);
        }
        return null;
    }

    /**
     * Resolve the event payload using read-only getters ({@code topicPartition()},
     * {@code subscription()}, {@code assignment()}, {@code topic()}) that never alter offsets or perform I/O.
     */
    @Override
    public String resolvePayload(int eventType, Object source) {
        if (source == null) {
            return null;
        }
        Accessor accessor = ACCESSORS.get(source.getClass());
        if (eventType == EVENT_PRODUCE) {
            // Source is ProducerRecord; partition is typically unassigned before send().
            return prefixed(invokeString(accessor.topic, source));
        }
        if (eventType == EVENT_SEND) {
            String partition = topicPartitionOf(accessor.topicPartition, source);
            return partition == null ? "send" : "send " + partition;
        }
        String topics = subscribedTopics(accessor, source);
        return topics == null ? "poll" : "poll " + topics;
    }

    /** Format {@code <topic>-<partition>} (e.g. {@code orders-2}) from {@code ProduceRequestResult}. */
    private static String topicPartitionOf(Method getter, Object source) {
        if (getter == PayloadAccessors.NONE) {
            return null;
        }
        try {
            Object tp = getter.invoke(source);
            if (tp == null) {
                return null;
            }
            String name = PayloadAccessors.stringify(
                    PayloadAccessors.find(tp.getClass(), "topic", true).invoke(tp));
            if (name == null) {
                return null;
            }
            String index = PayloadAccessors.stringify(
                    PayloadAccessors.find(tp.getClass(), "partition", true).invoke(tp));
            return index == null ? name : name + "-" + index;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Summarize the consumer's current subscribed or assigned topics as {@code <first>} or
     * {@code <first> +N} so multi-topic subscriptions do not explode payload cardinality.
     */
    private static String subscribedTopics(Accessor accessor, Object consumer) {
        String fromSubscription = firstTopic(accessor.subscription, consumer, false);
        if (fromSubscription != null) {
            return fromSubscription;
        }
        // Fallback for manual partition assignment via KafkaConsumer.assign()
        return firstTopic(accessor.assignment, consumer, true);
    }

    private static String firstTopic(Method getter, Object consumer, boolean fromPartitions) {
        if (getter == PayloadAccessors.NONE) {
            return null;
        }
        try {
            Object value = getter.invoke(consumer);
            if (!(value instanceof Set) || ((Set<?>) value).isEmpty()) {
                return null;
            }
            Set<?> set = (Set<?>) value;
            Object first = set.iterator().next();
            String name;
            if (fromPartitions) {
                name = PayloadAccessors.stringify(
                        PayloadAccessors.find(first.getClass(), "topic", true).invoke(first));
            } else {
                name = first instanceof String ? (String) first : null;
            }
            if (name == null) {
                return null;
            }
            return set.size() == 1 ? name : name + " +" + (set.size() - 1);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String prefixed(String topic) {
        return topic == null ? "send" : "send " + topic;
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

    /** Cached payload getters for a Kafka producer/consumer/record class. */
    private static final class Accessor {
        final Method topicPartition;
        final Method subscription;
        final Method assignment;
        /** {@code topic()} on {@code ProducerRecord}. */
        final Method topic;

        Accessor(Method topicPartition, Method subscription, Method assignment, Method topic) {
            this.topicPartition = topicPartition;
            this.subscription = subscription;
            this.assignment = assignment;
            this.topic = topic;
        }

        static Accessor of(Class<?> type) {
            // Resolve via PayloadAccessors on public declaring types to avoid IllegalAccessException
            // on package-private internal classes.
            return new Accessor(PayloadAccessors.find(type, "topicPartition", false),
                    PayloadAccessors.find(type, "subscription", false),
                    PayloadAccessors.find(type, "assignment", false),
                    PayloadAccessors.find(type, "topic", true));
        }
    }

    // ---------------- Distributed tracing ----------------

    /**
     * Kafka participates in distributed tracing on both producer dispatch ({@link #EVENT_PRODUCE})
     * and consumer batch polling ({@link #EVENT_POLL}).
     */
    @Override
    public int traceKind() {
        return TRACE_SERVER;
    }

    @Override
    public int traceKind(int eventType) {
        if (eventType == EVENT_POLL) {
            return TRACE_SERVER;
        }
        if (eventType == EVENT_PRODUCE) {
            return TRACE_CLIENT;
        }
        // EVENT_SEND is ProduceRequestResult.await(), after the record has already been dispatched.
        return TRACE_NONE;
    }

    /**
     * Inject {@code traceparent} as UTF-8 bytes into {@code ProducerRecord.headers()} at the entry
     * of {@code KafkaProducer.send}, while record headers are still mutable.
     */
    @Override
    public boolean writeTraceparent(Object target, String traceparent) {
        if (target == null || traceparent == null) {
            return false;
        }
        Method headers = RECORD_HEADERS.get(target.getClass());
        if (headers == TraceAccessors.NONE) {
            return false;
        }
        try {
            Object bag = headers.invoke(target);
            if (bag == null) {
                return false;
            }
            Method add = HEADER_WRITERS.get(bag.getClass());
            if (add == TraceAccessors.NONE) {
                return false;
            }
            add.invoke(bag, Traceparent.HEADER, traceparent.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Return the first {@code traceparent} found in a polled {@code ConsumerRecords} batch when a
     * single header is requested; batch tracing normally calls {@link #readTraceparents(Object)}.
     */
    @Override
    public String readTraceparent(Object source) {
        String[] all = readTraceparents(source);
        return all == null || all.length == 0 ? null : all[0];
    }

    /**
     * Extract up to {@link #MAX_TRACES_PER_BATCH} distinct trace IDs from the first
     * {@link #SCAN_LIMIT} records of a polled {@code ConsumerRecords} batch.
     *
     * <p>A single {@code poll()} frequently returns messages originating from multiple upstream
     * traces; emitting a shared-duration consumer span for each distinct trace preserves end-to-end
     * continuity across all of them (flagged via {@code trace.batchShared}).
     */
    @Override
    public String[] readTraceparents(Object source) {
        if (!(source instanceof Iterable)) {
            return null;
        }
        String[] found = null;
        int count = 0;
        try {
            int scanned = 0;
            for (Object record : (Iterable<?>) source) {
                if (record == null || ++scanned > SCAN_LIMIT) {
                    break;
                }
                String header = headerOf(record);
                if (header == null) {
                    continue;
                }
                if (found == null) {
                    found = new String[MAX_TRACES_PER_BATCH];
                }
                // Deduplicate by trace ID so batches containing many records from one trace emit one span
                if (containsTrace(found, count, header)) {
                    continue;
                }
                found[count++] = header;
                if (count >= MAX_TRACES_PER_BATCH) {
                    break;
                }
            }
        } catch (Throwable ignored) {
            // Never propagate exceptions thrown while iterating application record collections
        }
        if (count == 0) {
            return null;
        }
        String[] exact = new String[count];
        System.arraycopy(found, 0, exact, 0, count);
        return exact;
    }

    /**
     * Deduplicate headers by trace ID rather than full string equality so two records produced
     * under different upstream parent spans of the same trace are not recorded twice in one poll.
     */
    private static boolean containsTrace(String[] seen, int count, String header) {
        for (int i = 0; i < count; i++) {
            if (Traceparent.sameTrace(seen[i], header)) {
                return true;
            }
        }
        return false;
    }

    /** Maximum number of records scanned per {@code poll()} batch when extracting trace headers. */
    private static final int SCAN_LIMIT = 64;

    /** Maximum number of distinct traces linked to a single {@code poll()} batch. */
    private static final int MAX_TRACES_PER_BATCH = 8;

    private static String headerOf(Object record) {
        Method headers = RECORD_HEADERS.get(record.getClass());
        if (headers == TraceAccessors.NONE) {
            return null;
        }
        try {
            Object bag = headers.invoke(record);
            if (bag == null) {
                return null;
            }
            Method last = HEADER_READERS.get(bag.getClass());
            if (last == TraceAccessors.NONE) {
                return null;
            }
            Object header = last.invoke(bag, Traceparent.HEADER);
            if (header == null) {
                return null;
            }
            Method value = TraceAccessors.find(header.getClass(), "value");
            if (value == TraceAccessors.NONE) {
                return null;
            }
            Object bytes = value.invoke(header);
            return bytes instanceof byte[]
                    ? new String((byte[]) bytes, StandardCharsets.UTF_8) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** {@code headers()} on {@code ProducerRecord} and {@code ConsumerRecord}. */
    private static final ClassValue<Method> RECORD_HEADERS = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            return TraceAccessors.find(type, "headers");
        }
    };

    private static final ClassValue<Method> HEADER_WRITERS = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            return TraceAccessors.find(type, "add", String.class, byte[].class);
        }
    };

    private static final ClassValue<Method> HEADER_READERS = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            return TraceAccessors.find(type, "lastHeader", String.class);
        }
    };
}
