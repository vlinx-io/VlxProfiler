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
 * Cross-process JMS request tracing target: one process sends messages and another receives them,
 * linking spans across both snapshots under the same trace.
 *
 * <h2>What It Demonstrates</h2>
 *
 * <p>The producer writes the current hop into the message's {@code traceparent} property, and the
 * consumer reads and continues it. JMS uses <b>message properties</b> rather than HTTP headers to
 * carry metadata alongside each message to consumers.
 *
 * <p>Each process records its own snapshot. Verification checks the <b>parent-child relationship</b>:
 * each receive span's parent must be a real span from the producer snapshot. Matching trace IDs
 * alone only proves a property was transmitted, not that its span context is valid.
 *
 * <h2>Why Produce Completes Before Consume Starts</h2>
 *
 * <p>Running the two processes sequentially ensures deterministic span counts. Running them
 * concurrently could cause empty {@code receive} timeouts on the consumer side, making exact span
 * count assertions impossible. Messages remain queued on the broker, so sequential execution does
 * not affect trace propagation.
 *
 * <p>Usage:
 * <pre>
 *   java TraceJmsDemo send    tcp://127.0.0.1:18794 &lt;queue-name&gt;
 *   java TraceJmsDemo receive tcp://127.0.0.1:18794 &lt;queue-name&gt;
 * </pre>
 */
public class TraceJmsDemo {

    /** Number of messages to send. Read via reflection by verification harnesses. */
    public static final int MESSAGES = 12;

    /** Maximum wait time per receive call, in milliseconds. */
    private static final int RECEIVE_TIMEOUT_MS = 5000;

    public static void main(String[] args) throws Exception {
        String role = args.length > 0 ? args[0] : "send";
        String url = args.length > 1 ? args[1] : "tcp://127.0.0.1:18794";
        String queueName = args.length > 2 ? args[2] : "vlx.trace";

        ConnectionFactory factory = new ActiveMQConnectionFactory(url);
        try (Connection connection = factory.createConnection("artemis", "artemis")) {
            connection.start();
            try (Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
                Queue queue = session.createQueue(queueName);
                if ("receive".equals(role)) {
                    receive(session, queue);
                } else {
                    send(session, queue);
                }
            }
        }
    }

    private static void send(Session session, Queue queue) throws Exception {
        try (MessageProducer producer = session.createProducer(queue)) {
            for (int i = 0; i < MESSAGES; i++) {
                producer.send(session.createTextMessage("order-" + i));
            }
        }
        System.out.println("Sent " + MESSAGES + " messages");
    }

    private static void receive(Session session, Queue queue) throws Exception {
        int got = 0;
        String firstHeader = null;
        try (MessageConsumer consumer = session.createConsumer(queue)) {
            for (int i = 0; i < MESSAGES; i++) {
                Message message = consumer.receive(RECEIVE_TIMEOUT_MS);
                if (message == null) {
                    break;
                }
                got++;
                if (firstHeader == null) {
                    // Print once for independent W3C Trace Context format validation.
                    firstHeader = message.getStringProperty("traceparent");
                }
                if (message instanceof TextMessage) {
                    ((TextMessage) message).getText();
                }
            }
        }
        System.out.println("Received " + got + " messages");
        System.out.println("Message traceparent = " + firstHeader);
    }
}
