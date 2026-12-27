import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;

import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;

/**
 * Target workload connecting to a real JMS broker: sends messages to two queues and
 * consumes them back from one queue.
 *
 * <p>The two queues receive intentionally different message counts so grouping by destination
 * can be verified against exact numbers.
 *
 * <p>Messages are sent with default persistent delivery. Because the Artemis client waits for
 * broker persistence and acknowledgement on durable sends ({@code blockOnDurableSend} is on
 * by default), each send measures a real broker round-trip rather than an unacknowledged
 * local buffer write.
 *
 * <p>Consumption runs a fixed {@link #RECEIVE_COUNT} iterations with a maximum timeout of
 * {@link #RECEIVE_TIMEOUT_MS} ms per call so verification checks can assert an exact count.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... -javaagent:dist/vlx-agent.jar=probes=jms \
 *        -cp artemis-jakarta-client.jar:...:classes JmsDemo [tcp://127.0.0.1:18794]
 * </pre>
 */
public class JmsDemo {

    public static final String ORDERS_QUEUE = "vlx.orders";
    public static final String AUDIT_QUEUE = "vlx.audit";

    /** Number of messages sent to the orders queue. */
    public static final int ORDERS_SENT = 200;
    /** Number of messages sent to the audit queue. */
    public static final int AUDIT_SENT = 60;

    /** Number of receive calls issued against the orders queue. */
    public static final int RECEIVE_COUNT = 200;
    /** Maximum wait time per receive call in milliseconds. */
    public static final int RECEIVE_TIMEOUT_MS = 2000;

    public static void main(String[] args) throws Exception {
        String url = args.length > 0 ? args[0] : "tcp://127.0.0.1:18794";
        String user = args.length > 1 ? args[1] : "artemis";
        String password = args.length > 2 ? args[2] : "artemis";

        ConnectionFactory factory = new ActiveMQConnectionFactory(url);
        long t0 = System.nanoTime();
        int received = 0;
        int bytes = 0;

        try (Connection connection = factory.createConnection(user, password)) {
            connection.start();
            try (Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
                Queue orders = session.createQueue(ORDERS_QUEUE);
                Queue audit = session.createQueue(AUDIT_QUEUE);

                try (MessageProducer producer = session.createProducer(orders)) {
                    for (int i = 0; i < ORDERS_SENT; i++) {
                        producer.send(session.createTextMessage("order-" + i));
                    }
                }
                try (MessageProducer producer = session.createProducer(audit)) {
                    for (int i = 0; i < AUDIT_SENT; i++) {
                        producer.send(session.createTextMessage("audit-" + i));
                    }
                }
                long sendNanos = System.nanoTime() - t0;

                try (MessageConsumer consumer = session.createConsumer(orders)) {
                    for (int i = 0; i < RECEIVE_COUNT; i++) {
                        Message message = consumer.receive(RECEIVE_TIMEOUT_MS);
                        if (message instanceof TextMessage) {
                            received++;
                            bytes += ((TextMessage) message).getText().length();
                        }
                    }
                }

                int sent = ORDERS_SENT + AUDIT_SENT;
                System.out.printf("Done: sent %d messages (%s=%d, %s=%d); "
                                + "issued %d receives (%d messages, %d chars); "
                                + "send phase %.1f ms (%.0f us/msg)%n",
                        sent, ORDERS_QUEUE, ORDERS_SENT, AUDIT_QUEUE, AUDIT_SENT,
                        RECEIVE_COUNT, received, bytes,
                        sendNanos / 1e6, sendNanos / 1000.0 / sent);
            }
        }
    }
}
