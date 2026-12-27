import com.sun.net.httpserver.HttpServer;

import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;

import reactor.core.publisher.Flux;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Spring AI streaming target application for the AI probe: sends streaming chat
 * requests to a local mock OpenAI server.
 *
 * <p>This is the counterpart to {@code AiLangChainStreamDemo}. While LangChain4j
 * exposes a per-stream handler object whose chunk and completion methods can be
 * intercepted directly, Spring AI's {@code OpenAiApi.chatCompletionStream} returns
 * a Reactor {@code Flux} where chunk and terminal callbacks live inside caller
 * lambdas. Consequently, the probe wraps the returned {@code Flux} with reporting
 * callbacks—one of the few places where the agent replaces a returned application
 * object.
 *
 * <p>In addition to verifying probe counts, this target verifies that <b>wrapping
 * does not alter the stream itself</b>: chunk count, content, order, and thrown
 * errors are checked on the caller side and must match an uninstrumented run
 * identically.
 *
 * <p>The mock server serves the OpenAI endpoint as SSE chunks with a
 * {@link #CHUNK_DELAY_MS} ms pause between chunks so full-stream timing can be
 * clearly distinguished from dispatch-only timing.
 *
 * <p>Additionally, {@link #FAILED_CALLS} requests include {@link #FAIL_MARKER} in
 * their prompt so the mock server returns HTTP 500; the probe must record these
 * as failed streams rather than dropping them.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... -javaagent:dist/vlx-agent.jar=probes=ai \
 *        -cp spring-ai-openai.jar:...:classes AiSpringStreamDemo [port]
 * </pre>
 */
public class AiSpringStreamDemo {

    /** Listening port for the mock server (bound to 127.0.0.1 only). */
    public static final int PORT = 18845;

    /** Number of streaming chat calls that complete normally. */
    public static final int STREAM_CALLS = 9;
    /** Number of streaming chat calls where the server returns HTTP 500. */
    public static final int FAILED_CALLS = 2;

    /** Model name (suffix of the probe description string). */
    public static final String CHAT_MODEL = "gpt-4o-mini";

    /** Number of content-bearing chunks per stream. */
    public static final int CHUNKS = 4;

    /**
     * Number of response objects delivered to the caller per stream.
     *
     * <p>One more than {@link #CHUNKS}: the usage-only chunk also becomes a
     * response object with empty content. The trailing {@code [DONE]} sentinel is
     * filtered out by Spring AI itself. The probe counts emitted Flux elements, so
     * assertions verify against this constant.
     */
    public static final int RESPONSES_PER_STREAM = CHUNKS + 1;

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
        server.createContext("/v1/chat/completions", AiSpringStreamDemo::stream);
        server.start();
        System.out.println("Mock OpenAI server started on 127.0.0.1:" + port);

        OpenAiApi api = OpenAiApi.builder()
                .baseUrl("http://127.0.0.1:" + port)
                // The mock server ignores the API key, but the client requires a non-empty value.
                .apiKey("vlx-not-a-real-key")
                .build();
        OpenAiChatModel model = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder().model(CHAT_MODEL).build())
                .build();

        AtomicInteger completed = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        int responses = 0;
        StringBuilder text = new StringBuilder();
        long t0 = System.nanoTime();

        for (int i = 0; i < STREAM_CALLS + FAILED_CALLS; i++) {
            boolean shouldFail = i >= STREAM_CALLS;
            String question = shouldFail ? "Question " + i + " " + FAIL_MARKER : "Question " + i;
            Flux<ChatResponse> flux = model.stream(new Prompt(question));
            StringBuilder one = new StringBuilder();
            Throwable error = null;
            try {
                // Consume the entire stream synchronously and concatenate every chunk so we can
                // verify wrapping does not alter emitted elements compared to an uninstrumented run.
                responses += flux.doOnNext(r -> one.append(contentOf(r)))
                        .collectList().block().size();
                completed.incrementAndGet();
            } catch (Throwable t) {
                error = t;
                failed.incrementAndGet();
            }
            if (shouldFail != (error != null)) {
                throw new IllegalStateException("Stream " + i + " expected to "
                        + (shouldFail ? "fail" : "succeed") + ", but "
                        + (error != null ? "failed: " + error : "succeeded"));
            }
            if (!shouldFail) {
                // Every successful stream must assemble the exact four chunks in order.
                // Any dropped, modified, or reordered chunk fails immediately here.
                String want = expectedText();
                if (!want.contentEquals(one)) {
                    throw new IllegalStateException("Stream " + i + " content mismatch: got \""
                            + one + "\", expected \"" + want + "\"");
                }
                text.setLength(0);
                text.append(one);
            }
        }

        long elapsed = System.nanoTime() - t0;
        server.stop(0);

        System.out.printf("Done: %d succeeded, %d failed streaming calls (%s), "
                        + "received %d response objects, assembled text=\"%s\", "
                        + "elapsed=%.1f ms, avg=%.0f us/call%n",
                completed.get(), failed.get(), CHAT_MODEL, responses, text,
                elapsed / 1e6, elapsed / 1000.0 / (STREAM_CALLS + FAILED_CALLS));
    }

    /** Expected concatenated text produced by one complete stream. */
    public static String expectedText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CHUNKS; i++) {
            sb.append("chunk").append(i);
        }
        return sb.toString();
    }

    /** Extracts text content from a response chunk, or empty string if absent. */
    private static String contentOf(ChatResponse response) {
        if (response == null || response.getResult() == null
                || response.getResult().getOutput() == null) {
            return "";
        }
        String content = response.getResult().getOutput().getText();
        return content == null ? "" : content;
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
            pause();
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
