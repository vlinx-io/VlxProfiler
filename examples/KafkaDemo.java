import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/**
 * Target workload connecting to a real Kafka broker: synchronously produces messages to
 * two topics and polls messages back from one of them.
 *
 * <p>The two topics receive intentionally different send counts so grouping by topic can be
 * verified against exact numbers.
 *
 * <p>Another key requirement is that recorded send latency reflects a real broker round-trip.
 * Because {@code producer.send()} is asynchronous and returns as soon as the record is appended
 * to the local accumulator (taking only hundreds of nanoseconds), each send immediately calls
 * {@code get()} to await broker acknowledgement.
 *
 * <p>The consumer executes a fixed {@link #POLL_COUNT} calls to {@code poll()} with a
 * {@link #POLL_TIMEOUT_MS} ms timeout so verification can assert an exact invocation count
 * instead of a non-deterministic loop.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... -javaagent:dist/vlx-agent.jar=probes=kafka \
 *        -cp kafka-clients.jar:...:classes KafkaDemo [127.0.0.1:18793]
 * </pre>
 */
public class KafkaDemo {

    public static final String ORDERS_TOPIC = "vlx-orders";
    public static final String AUDIT_TOPIC = "vlx-audit";

    /** Number of synchronous sends to the orders topic. */
    public static final int ORDERS_SENT = 300;
    /** Number of synchronous sends to the audit topic. */
    public static final int AUDIT_SENT = 120;

    /** Fixed number of consumer poll calls for deterministic verification. */
    public static final int POLL_COUNT = 40;
    /** Timeout per consumer poll call in milliseconds. */
    public static final int POLL_TIMEOUT_MS = 100;

    public static void main(String[] args) throws Exception {
        String bootstrap = args.length > 0 ? args[0] : "127.0.0.1:18793";

        Properties admin = new Properties();
        admin.put("bootstrap.servers", bootstrap);
        try (Admin client = Admin.create(admin)) {
            // Create single-partition topics so probe descriptions stay deterministic ("send vlx-orders-0").
            try {
                client.createTopics(List.of(new NewTopic(ORDERS_TOPIC, 1, (short) 1),
                        new NewTopic(AUDIT_TOPIC, 1, (short) 1))).all().get();
            } catch (Exception alreadyThere) {
                // Topics may already exist across repeated runs.
            }
        }

        Properties producerProps = new Properties();
        producerProps.put("bootstrap.servers", bootstrap);
        producerProps.put("key.serializer",
                "org.apache.kafka.common.serialization.StringSerializer");
        producerProps.put("value.serializer",
                "org.apache.kafka.common.serialization.StringSerializer");
        // Disable batching so every message performs its own broker round-trip.
        producerProps.put("linger.ms", "0");
        producerProps.put("batch.size", "1");
        producerProps.put("acks", "1");

        long t0 = System.nanoTime();
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(producerProps)) {
            for (int i = 0; i < ORDERS_SENT; i++) {
                // Always call get(); calling send() alone only measures an in-memory buffer copy.
                producer.send(new ProducerRecord<>(ORDERS_TOPIC, "k" + i, "order-" + i)).get();
            }
            for (int i = 0; i < AUDIT_SENT; i++) {
                producer.send(new ProducerRecord<>(AUDIT_TOPIC, "k" + i, "audit-" + i)).get();
            }
        }
        long sendNanos = System.nanoTime() - t0;

        Properties consumerProps = new Properties();
        consumerProps.put("bootstrap.servers", bootstrap);
        consumerProps.put("key.deserializer",
                "org.apache.kafka.common.serialization.StringDeserializer");
        consumerProps.put("value.deserializer",
                "org.apache.kafka.common.serialization.StringDeserializer");
        consumerProps.put("group.id", "vlx-demo-" + System.currentTimeMillis());
        consumerProps.put("auto.offset.reset", "earliest");

        int consumed = 0;
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProps)) {
            consumer.subscribe(Collections.singletonList(ORDERS_TOPIC));
            for (int i = 0; i < POLL_COUNT; i++) {
                ConsumerRecords<String, String> records =
                        consumer.poll(Duration.ofMillis(POLL_TIMEOUT_MS));
                for (ConsumerRecord<String, String> record : records) {
                    consumed += record.value().isEmpty() ? 0 : 1;
                }
            }
        }

        int sent = ORDERS_SENT + AUDIT_SENT;
        System.out.printf("Done: synchronously sent %d messages (%s=%d, %s=%d); "
                        + "polled %d times (%d records received); "
                        + "send phase %.1f ms (%.0f us/msg)%n",
                sent, ORDERS_TOPIC, ORDERS_SENT, AUDIT_TOPIC, AUDIT_SENT,
                POLL_COUNT, consumed, sendNanos / 1e6, sendNanos / 1000.0 / sent);
    }
}
