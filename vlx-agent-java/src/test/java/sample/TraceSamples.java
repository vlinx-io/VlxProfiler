package sample;

/**
 * Target fixture for cross-process distributed tracing interception plans.
 *
 * <p>Method bodies are intentionally minimal because the test suite verifies the emitted
 * instrumentation bytecode rather than business logic. Method names and parameter shapes mirror
 * real middleware APIs: {@code send(destination, message)} for JMS producers, {@code receive()}
 * for JMS/Kafka consumers, and {@code startCall(call, headers)} for gRPC servers.
 */
public class TraceSamples {

    /** Preconfigured message returned by {@link #receive()}. */
    private final Object inbound;

    public TraceSamples(Object inbound) {
        this.inbound = inbound;
    }

    /** JMS producer shape: payload is resolved from argument 0 while trace header is injected into argument 1. */
    public void send(Object destination, Object message) {
        if (destination == null && message == null) {
            throw new IllegalArgumentException("both destination and message are null");
        }
    }

    /** Consumer shape: the message is returned by the method and does not exist yet on method entry. */
    public Object receive() {
        return inbound;
    }

    /** Header-injection-only shape: injects trace headers into the argument without recording a probe event. */
    public void writeHeaders(Object headers) {
        if (headers == null) {
            throw new IllegalArgumentException("missing headers");
        }
    }

    /**
     * Reentrant header injection: mirrors Kafka's {@code send(record)} delegating to
     * {@code send(record, null)} where both overloads match. Without a reentrancy guard, a single
     * send would inject duplicate headers onto the same message.
     */
    public void writeHeadersTwice(Object headers) {
        writeHeaders(headers);
    }

    /** gRPC server shape: correlation key is argument 0 and inbound metadata headers are argument 1. */
    public Object startCall(Object call, Object headers) {
        return call;
    }

    /** Consumer method that throws on exit, verifying proper cleanup on exceptional paths. */
    public Object receiveAndThrow() {
        throw new IllegalStateException("receive failed");
    }
}
