package sample;

/**
 * Target fixtures for streaming paired probe instrumentation: initiator frame, dispatch site,
 * and event listener shapes.
 *
 * <p>Modeled after LangChain4j 1.0.1: the model name is available only in the outer
 * {@link FakeStreamingModel#chat} frame, the HTTP request is dispatched downstream via
 * {@link FakeHttpClient#execute}, and stream chunks and completion arrive on the listener.
 * Two listener classes are provided: {@link FakeListener} implements {@link FakeSseListener},
 * whereas {@link FakeNotListener} defines identically named methods without implementing the
 * interface (serving as a negative fixture for interface-based class matching).
 *
 * <p>Placed in {@code sample} because the transformer skips {@code io.vlinx.profiler.*} classes.
 */
public final class StreamProbeSamples {

    private StreamProbeSamples() {
    }

    /** Simulated {@code ServerSentEventListener}. */
    public interface FakeSseListener {
        void onEvent(String event);

        void onClose();

        void onError(Throwable error);
    }

    /** Simulated {@code JdkHttpClient} that dispatches a request asynchronously and returns immediately. */
    public static final class FakeHttpClient {
        /** Most recently submitted listener, exposed so tests can drive synthetic chunks and close events. */
        public FakeSseListener lastListener;

        public void execute(String request, Object parser, FakeSseListener listener) {
            this.lastListener = listener;
        }
    }

    /** Simulated {@code OpenAiStreamingChatModel} acting as the initiator frame. */
    public static final class FakeStreamingModel {
        private final FakeHttpClient http = new FakeHttpClient();

        public FakeHttpClient http() {
            return http;
        }

        /** Starts a stream; the model name exists only at this layer while the inner client sees only the listener. */
        public void chat(String model, Runnable onDone) {
            http.execute("POST /chat", new Object(), new FakeListener(onDone));
        }

        /** Initiator frame that throws before dispatch; thread-local correlation state must still be cleared. */
        public void chatThrowing(String model) {
            throw new IllegalStateException("failed on start");
        }

        /** Dispatch site where the pairing key is the return value and the event kind is fixed in the plan. */
        public FakeListener open(String model) {
            return new FakeListener(null);
        }
    }

    /** Simulated {@code StreamingRequestExecutor$2}. */
    public static final class FakeListener implements FakeSseListener {
        final Runnable onDone;
        public int events;

        FakeListener(Runnable onDone) {
            this.onDone = onDone;
        }

        @Override
        public void onEvent(String event) {
            events++;
        }

        @Override
        public void onClose() {
            if (onDone != null) {
                onDone.run();
            }
        }

        @Override
        public void onError(Throwable error) {
        }
    }

    /**
     * Simulated reactive {@code Flux} that emits items upon subscription.
     *
     * <p>{@link #onItem} and {@link #onEnd} represent wrapper callbacks attached by the probe
     * (corresponding to {@code doOnNext} and {@code doFinally} on a real {@code Flux}).
     */
    public static class FakeFlux {
        private final int items;
        private final boolean fail;
        /** Callback attached by the probe wrapper; invoked once per emitted item. */
        public Runnable onItem;
        /** Callback attached by the probe wrapper; invoked on termination with {@code true} on error. */
        public java.util.function.Consumer<Boolean> onEnd;

        public FakeFlux(int items, boolean fail) {
            this.items = items;
            this.fail = fail;
        }

        /** Subscribes to the stream, emitting items in order before terminating; returns the item count seen. */
        public int subscribe() {
            int seen = 0;
            for (int i = 0; i < items; i++) {
                seen++;
                if (onItem != null) {
                    onItem.run();
                }
            }
            if (onEnd != null) {
                onEnd.accept(fail);
            }
            if (fail) {
                throw new IllegalStateException("stream broken");
            }
            return seen;
        }
    }

    /** Simulated {@code OpenAiApi} returning a stream whose items and completion occur on the caller side. */
    public static final class FakeStreamingApi {
        /** Returns a stream expected to be wrapped by the probe on method exit. */
        public FakeFlux chatCompletionStream(String model, int items, boolean fail) {
            return new FakeFlux(items, fail);
        }

        /** Returns a primitive value; return-value wrapping does not apply and must be skipped by the transformer. */
        public int countStreams(String model) {
            return 1;
        }
    }

    /** Shares method names with {@link FakeSseListener} without implementing the interface; must not be instrumented. */
    public static final class FakeNotListener {
        public void onEvent(String event) {
        }

        public void onClose() {
        }
    }
}
