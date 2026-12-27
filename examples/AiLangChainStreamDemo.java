import com.sun.net.httpserver.HttpServer;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Streaming target application for the AI probe: sends repeated streaming chat
 * requests via LangChain4j's streaming model to a local mock OpenAI server.
 *
 * <p>Unlike {@code AiLangChainDemo} (synchronous request/response), this target
 * exercises streaming delivery (send one request, receive chunks incrementally,
 * followed by a completion or error signal). It verifies that the probe's
 * streaming path handles all of the following correctly:
 *
 * <ul>
 *   <li>One event is recorded per stream with description {@code stream <model>};
 *       individual chunks are not recorded as separate events.</li>
 *   <li>Elapsed time spans the entire stream from request dispatch to termination,
 *       not just request submission.</li>
 *   <li>Chunk counts, completed streams, failed streams, and time-to-first-chunk
 *       are accurately accounted in META counters.</li>
 *   <li>Token counts match (the final streaming chunk carries {@code usage}).</li>
 *   <li>Streaming calls are not misclassified as synchronous chat completions,
 *       and no prompt text leaks into the snapshot.</li>
 * </ul>
 *
 * <p>The mock server implements the OpenAI endpoint and emits SSE chunks with a
 * {@link #CHUNK_DELAY_MS} ms pause between chunks so full-stream timing can be
 * clearly distinguished from dispatch-only timing (tens of microseconds vs.
 * multiple milliseconds).
 *
 * <p>Additionally, {@link #FAILED_CALLS} requests include {@link #FAIL_MARKER} in
 * their prompt so the mock server returns HTTP 500. The client routes non-2xx
 * responses to the error callback, and the probe must record them as failed
 * streams rather than dropping them.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... -javaagent:dist/vlx-agent.jar=probes=ai \
 *        -cp langchain4j-open-ai.jar:...:classes AiLangChainStreamDemo [port]
 * </pre>
 */
public class AiLangChainStreamDemo {

    /** Listening port for the mock server (bound to 127.0.0.1 only). */
    public static final int PORT = 18844;

    /** Number of streaming chat calls that complete normally. */
    public static final int STREAM_CALLS = 9;
    /** Number of streaming chat calls where the server returns HTTP 500. */
    public static final int FAILED_CALLS = 2;

    /** Model name (suffix of the probe description string). */
    public static final String CHAT_MODEL = "gpt-4o-mini";

    /** Number of content-bearing chunks per stream. */
    public static final int CHUNKS = 4;
    /**
     * Total SSE events emitted per stream: content chunks, one usage-only chunk,
     * and one {@code [DONE]} sentinel.
     *
     * <p>{@code [DONE]} is included because LangChain4j's SSE parser invokes its
     * listener for every {@code data:} block and lets the listener recognize the
     * sentinel. The probe counts listener invocations.
     */
    public static final int EVENTS_PER_STREAM = CHUNKS + 2;
    /** Artificial pause in milliseconds between chunks. */
    public static final int CHUNK_DELAY_MS = 4;

    /** Fixed prompt token count returned in the final usage chunk. */
    public static final int PROMPT_TOKENS = 13;
    /** Fixed completion token count. */
    public static final int COMPLETION_TOKENS = 5;
    /** Total token count. */
    public static final int TOTAL_TOKENS = PROMPT_TOKENS + COMPLETION_TOKENS;

    /** Prompts containing this marker trigger an HTTP 500 response from the mock server. */
    public static final String FAIL_MARKER = "__vlx_fail__";

    private static final String CHUNK_HEAD = "{"
            + "\"id\":\"chatcmpl-vlx\","
            + "\"object\":\"chat.completion.chunk\","
            + "\"created\":1735689600,"
            + "\"model\":\"" + CHAT_MODEL + "\",";

    /** Final chunk carrying only usage with empty choices (OpenAI include_usage format). */
    private static final String USAGE_CHUNK = CHUNK_HEAD
            + "\"choices\":[],"
            + "\"usage\":{\"prompt_tokens\":" + PROMPT_TOKENS
            + ",\"completion_tokens\":" + COMPLETION_TOKENS
            + ",\"total_tokens\":" + TOTAL_TOKENS + "}"
            + "}";

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;

        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        server.createContext("/v1/chat/completions", AiLangChainStreamDemo::stream);
        server.start();
        System.out.println("Mock OpenAI server started on 127.0.0.1:" + port);

        OpenAiStreamingChatModel model = OpenAiStreamingChatModel.builder()
                .baseUrl("http://127.0.0.1:" + port + "/v1")
                .apiKey("vlx-not-a-real-key")
                .modelName(CHAT_MODEL)
                .build();

        AtomicLong promptTokens = new AtomicLong();
        AtomicLong completionTokens = new AtomicLong();
        AtomicLong totalTokens = new AtomicLong();
        AtomicInteger partials = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        long t0 = System.nanoTime();

        for (int i = 0; i < STREAM_CALLS + FAILED_CALLS; i++) {
            boolean shouldFail = i >= STREAM_CALLS;
            String question = shouldFail ? "Question " + i + " " + FAIL_MARKER : "Question " + i;
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            model.chat(ChatRequest.builder().messages(UserMessage.from(question)).build(),
                    new StreamingChatResponseHandler() {
                        @Override
                        public void onPartialResponse(String partialResponse) {
                            partials.incrementAndGet();
                        }

                        @Override
                        public void onCompleteResponse(ChatResponse response) {
                            promptTokens.addAndGet(response.tokenUsage().inputTokenCount());
                            completionTokens.addAndGet(response.tokenUsage().outputTokenCount());
                            totalTokens.addAndGet(response.tokenUsage().totalTokenCount());
                            completed.incrementAndGet();
                            done.countDown();
                        }

                        @Override
                        public void onError(Throwable t) {
                            error.set(t);
                            failed.incrementAndGet();
                            done.countDown();
                        }
                    });
            if (!done.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Stream " + i + " did not finish within 30s");
            }
            if (shouldFail != (error.get() != null)) {
                throw new IllegalStateException("Stream " + i + " expected to "
                        + (shouldFail ? "fail" : "succeed") + ", but "
                        + (error.get() != null ? "failed: " + error.get() : "succeeded"));
            }
        }

        long elapsed = System.nanoTime() - t0;
        server.stop(0);

        // Tally counts independently on the caller side to cross-check against probe records.
        System.out.printf("Done: %d succeeded, %d failed streaming calls (%s), "
                        + "received %d content chunks, prompt tokens=%d, completion tokens=%d, total tokens=%d, "
                        + "elapsed=%.1f ms, avg=%.0f us/call%n",
                completed.get(), failed.get(), CHAT_MODEL, partials.get(),
                promptTokens.get(), completionTokens.get(), totalTokens.get(),
                elapsed / 1e6, elapsed / 1000.0 / (STREAM_CALLS + FAILED_CALLS));
    }

    /** Emits a response stream in SSE format, or HTTP 500 when FAIL_MARKER is present. */
    private static void stream(com.sun.net.httpserver.HttpExchange exchange)
            throws java.io.IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (body.contains(FAIL_MARKER)) {
            byte[] error = "{\"error\":{\"message\":\"vlx: intentional failure\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, error.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(error);
            }
            return;
        }
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.getResponseHeaders().add("Cache-Control", "no-cache");
        // Length 0 enables chunked transfer encoding so chunks flush incrementally.
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            for (int i = 0; i < CHUNKS; i++) {
                pause();
                boolean last = i == CHUNKS - 1;
                String chunk = CHUNK_HEAD
                        + "\"choices\":[{\"index\":0,"
                        + "\"delta\":{" + (i == 0 ? "\"role\":\"assistant\"," : "")
                        + "\"content\":\"chunk" + i + "\"},"
                        + "\"finish_reason\":" + (last ? "\"stop\"" : "null") + "}]"
                        + "}";
                send(out, chunk);
            }
            pause();
            send(out, USAGE_CHUNK);
            send(out, "[DONE]");
        }
    }

    private static void send(OutputStream out, String data) throws java.io.IOException {
        out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void pause() {
        try {
            Thread.sleep(CHUNK_DELAY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
