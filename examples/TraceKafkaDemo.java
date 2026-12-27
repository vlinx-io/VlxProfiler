import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.Properties;

/**
 * Cross-process Kafka request tracing target: one process produces records and another polls them,
 * linking spans across both snapshots under the same trace.
 *
 * <h2>What It Demonstrates</h2>
 *
 * <p>The producer writes the current hop into Kafka record {@code Headers} (string keys with byte
 * array values, analogous to HTTP headers), and the consumer extracts and continues it on poll.
 *
 * <h2>Why One Record per Poll</h2>
 *
 * <p>The consumer configures {@code max.poll.records=1}. A single {@code poll} returns a batch of
 * records that may come from different traces, and the probe links the poll span to the first
 * record carrying a trace header. Polling one record at a time makes exact span-count verification
 * possible while faithfully reflecting that batch-level limitation.
 *
 * <h2>Why Produce Completes Before Consume Starts</h2>
 *
 * <p>Running producer and consumer sequentially yields deterministic span counts. Running them
 * concurrently causes a variable number of empty polls depending on machine speed, which prevents
 * exact span-count checks.
 *
 * <p>Usage:
 * <pre>
 *   java TraceKafkaDemo produce 127.0.0.1:18793 &lt;topic-name&gt;
 *   java TraceKafkaDemo consume 127.0.0.1:18793 &lt;topic-name&gt;
 * </pre>
 */
public class TraceKafkaDemo {

    /** Number of records to produce. Read via reflection by verification harnesses. */
    public static final int MESSAGES = 12;

    /** Maximum consecutive empty polls before exiting so the process never hangs. */
    private static final int MAX_EMPTY_POLLS = 40;

    public static void main(String[] args) throws Exception {
        String role = args.length > 0 ? args[0] : "produce";
        String bootstrap = args.length > 1 ? args[1] : "127.0.0.1:18793";
        String topic = args.length > 2 ? args[2] : "vlx-trace";

        if ("consume".equals(role)) {
            consume(bootstrap, topic);
        } else {
            produce(bootstrap, topic);
        }
    }

    private static void produce(String bootstrap, String topic) throws Exception {
        Properties props = new Properties();
        props.put("bootstrap.servers", bootstrap);
        props.put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        props.put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        props.put("acks", "all");
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            for (int i = 0; i < MESSAGES; i++) {
                // Block on the returned Future: the producer probe measures this send duration.
                producer.send(new ProducerRecord<>(topic, "k" + i, "order-" + i)).get();
            }
        }
        System.out.println("Produced " + MESSAGES + " records");
    }

    private static void consume(String bootstrap, String topic) {
        Properties props = new Properties();
        props.put("bootstrap.servers", bootstrap);
        props.put("key.deserializer",
                "org.apache.kafka.common.serialization.StringDeserializer");
        props.put("value.deserializer",
                "org.apache.kafka.common.serialization.StringDeserializer");
        props.put("group.id", "vlx-trace-" + System.nanoTime());
        props.put("auto.offset.reset", "earliest");
        // Poll one record at a time so each poll maps cleanly to a single trace for exact checks.
        props.put("max.poll.records", "1");

        int got = 0;
        int empty = 0;
        String firstHeader = null;
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(Collections.singletonList(topic));
            while (got < MESSAGES && empty < MAX_EMPTY_POLLS) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) {
                    empty++;
                    continue;
                }
                for (ConsumerRecord<String, String> record : records) {
                    got++;
                    if (firstHeader == null) {
                        var header = record.headers().lastHeader("traceparent");
                        if (header != null) {
                            firstHeader = new String(header.value(), StandardCharsets.UTF_8);
                        }
                    }
                }
            }
        }
        System.out.println("Consumed " + got + " records (" + empty + " empty polls)");
        // Print once for independent W3C Trace Context format validation.
        System.out.println("Message traceparent = " + firstHeader);
    }
}
