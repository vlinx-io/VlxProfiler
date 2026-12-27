import com.sun.net.httpserver.HttpServer;

import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Target application for the AI probe: sends repeated chat completion requests
 * to a local mock OpenAI server.
 *
 * <p><b>Why not call a real LLM?</b> For three reasons: test environments may not
 * have outbound internet access, real API calls incur cost, and token counts vary
 * between responses so assertions cannot verify exact numbers. Instead, this demo
 * starts a lightweight local server using {@code com.sun.net.httpserver} that
 * implements the OpenAI endpoint and returns fixed JSON with hardcoded {@code usage}
 * fields, making the total token count a known constant for exact verification.
 *
 * <p>The mock server sleeps for {@link #SERVER_DELAY_MS} ms before each response.
 * This is not to simulate model latency, but to ensure timing assertions verify
 * true end-to-end round-trip duration: if the probe only intercepted request
 * construction, measured durations would be a few hundred nanoseconds rather than
 * milliseconds.
 *
 * <p>Call counts and token counts are exposed as constants so test verifiers can
 * read them via reflection instead of duplicating literals.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... -javaagent:dist/vlx-agent.jar=probes=ai \
 *        -cp spring-ai-openai.jar:...:classes AiDemo [port]
 * </pre>
 */
public class AiDemo {

    /** Listening port for the mock server (bound to 127.0.0.1 only). */
    public static final int PORT = 19877;

    /** Number of chat completion requests to issue. */
    public static final int CHAT_CALLS = 25;

    /** Model name, which becomes the suffix of the probe description string. */
    public static final String MODEL = "gpt-4o-mini";

    /** Artificial delay in milliseconds before each mock server response. */
    public static final int SERVER_DELAY_MS = 3;

    /** Fixed prompt token count returned by the mock server per call. */
    public static final int PROMPT_TOKENS = 11;
    /** Fixed completion token count returned by the mock server per call. */
    public static final int COMPLETION_TOKENS = 7;
    /** Total token count per call. */
    public static final int TOTAL_TOKENS = PROMPT_TOKENS + COMPLETION_TOKENS;

    /** Fixed JSON response body with hardcoded usage counts for exact reconciliation. */
    private static final String RESPONSE_BODY = "{"
            + "\"id\":\"chatcmpl-vlx\","
            + "\"object\":\"chat.completion\","
            + "\"created\":1735689600,"
            + "\"model\":\"" + MODEL + "\","
            + "\"choices\":[{\"index\":0,\"finish_reason\":\"stop\","
            + "\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}],"
            + "\"usage\":{\"prompt_tokens\":" + PROMPT_TOKENS
            + ",\"completion_tokens\":" + COMPLETION_TOKENS
            + ",\"total_tokens\":" + TOTAL_TOKENS + "}"
            + "}";

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;

        // Bind strictly to IPv4 loopback; this server is only used by the in-process client.
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            // Drain the request body before responding to avoid connection reset on the client.
            exchange.getRequestBody().readAllBytes();
            try {
                Thread.sleep(SERVER_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = RESPONSE_BODY.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        System.out.println("Mock OpenAI server started on 127.0.0.1:" + port);

        OpenAiApi api = OpenAiApi.builder()
                .baseUrl("http://127.0.0.1:" + port)
                // The mock server ignores the API key, but the client requires a non-empty value.
                .apiKey("vlx-not-a-real-key")
                .build();
        OpenAiChatModel model = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder().model(MODEL).build())
                .build();

        long promptTokens = 0;
        long completionTokens = 0;
        long totalTokens = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < CHAT_CALLS; i++) {
            ChatResponse response = model.call(new Prompt("Question " + i));
            Usage usage = response.getMetadata().getUsage();
            promptTokens += usage.getPromptTokens();
            completionTokens += usage.getCompletionTokens();
            totalTokens += usage.getTotalTokens();
        }
        long elapsed = System.nanoTime() - t0;

        server.stop(0);

        // Tally tokens independently on the caller side to cross-check against probe records.
        // The two totals come from separate paths: here from response getters,
        // and in the probe from bytecode instrumentation hooks.
        System.out.printf("Done: %d calls to %s, prompt tokens=%d, completion tokens=%d, total tokens=%d, "
                        + "elapsed=%.1f ms, avg=%.0f us/call%n",
                CHAT_CALLS, MODEL, promptTokens, completionTokens, totalTokens,
                elapsed / 1e6, elapsed / 1000.0 / CHAT_CALLS);
    }
}
