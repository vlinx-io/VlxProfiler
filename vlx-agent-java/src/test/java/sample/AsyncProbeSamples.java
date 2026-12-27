package sample;

import java.util.concurrent.CompletableFuture;

/**
 * Target fixtures for asynchronous paired probe instrumentation, covering three async shapes.
 *
 * <p>Placed in the {@code sample} package rather than {@code io.vlinx.profiler.*} because
 * {@code ProbeGuard.isProfilerClass} skips all profiler-owned packages without rewriting a single byte.
 */
public final class AsyncProbeSamples {

    private AsyncProbeSamples() {
    }

    /** Simulated asynchronous client. */
    public static final class FakeClient {
        /** Dispatches a request and returns a correlation token used as the pairing key. */
        public FakeToken send(String query) {
            return new FakeToken(query);
        }

        /** Dispatches a request and returns a {@code CompletionStage} with built-in completion callbacks. */
        public CompletableFuture<String> sendStage(String query) {
            return new CompletableFuture<>();
        }

        /** Creates an executor carrying the pre-bound operation+model payload and event type. */
        public FakeExecutor open(String model) {
            return new FakeExecutor(model);
        }
    }

    /** Correlation token completed via {@link #deliver}, using itself as the pairing key. */
    public static final class FakeToken {
        final String query;

        FakeToken(String query) {
            this.query = query;
        }

        /** Completes the asynchronous operation with a result. */
        public void deliver(Object result) {
        }
    }

    /** Simulated LangChain4j executor holding pre-attached payload and event kind for lookup on execution. */
    public static final class FakeExecutor {
        final String model;

        public FakeExecutor(String model) {
            this.model = model;
        }

        /** Executes a blocking round-trip call. */
        public Object execute() {
            return model;
        }
    }
}
