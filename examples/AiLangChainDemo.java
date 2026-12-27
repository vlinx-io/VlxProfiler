import com.sun.net.httpserver.HttpServer;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.data.embedding.Embedding;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * LangChain4j target application for the AI probe: sends repeated requests
 * to a local mock OpenAI server.
 *
 * <p>Its structure mirrors {@code AiDemo} (the Spring AI target) and verifies the
 * same invariants: call counts, elapsed time, token counts, and that zero prompt
 * text leaks into the snapshot. Testing a second client is necessary because the
 * instrumentation points differ completely: in Spring AI, timing and model name
 * are available at the same layer, whereas in LangChain4j the model name is only
 * visible at {@code chatCompletion(request)} while the blocking round trip happens
 * later in the no-arg {@code execute()} method. This demo therefore also verifies
 * that <b>both the description string and event kind are attached and retrieved
 * across methods without mix-ups</b>.
 *
 * <p><b>Why not call a real LLM?</b> For three reasons: test environments may not
 * have outbound internet access, real API calls incur cost, and token counts vary
 * between responses so assertions cannot verify exact numbers. Instead, this demo
 * starts a local mock server using {@code com.sun.net.httpserver} that serves the
 * OpenAI endpoints and returns fixed JSON with hardcoded {@code usage} fields.
 *
 * <p>The mock server sleeps for {@link #SERVER_DELAY_MS} ms before each response
 * so timing assertions can distinguish real network round trips from mere request
 * object construction (milliseconds vs. hundreds of nanoseconds).
 *
 * <p>Both chat completions and embeddings are invoked with deliberately different
 * counts. Because both operations execute through the same {@code execute()}
 * method in LangChain4j, failing to propagate the event kind alongside the
 * description would collapse them into one type.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... -javaagent:dist/vlx-agent.jar=probes=ai \
 *        -cp langchain4j-open-ai.jar:...:classes AiLangChainDemo [port]
 * </pre>
 */
public class AiLangChainDemo {

    /** Listening port for the mock server (bound to 127.0.0.1 only). */
    public static final int PORT = 18843;

    /** Number of chat completion calls. */
    public static final int CHAT_CALLS = 18;
    /** Number of embedding calls (distinct from CHAT_CALLS to verify separate event kinds). */
    public static final int EMBED_CALLS = 7;

    /** Model name for chat completions (suffix of the probe description string). */
    public static final String CHAT_MODEL = "gpt-4o-mini";
    /** Model name for embeddings. */
    public static final String EMBED_MODEL = "text-embedding-3-small";

    /** Artificial delay in milliseconds before each mock server response. */
    public static final int SERVER_DELAY_MS = 3;

    /** Fixed prompt token count per chat completion response. */
    public static final int PROMPT_TOKENS = 13;
    /** Fixed completion token count per chat completion response. */
    public static final int COMPLETION_TOKENS = 5;
    /** Total token count per chat completion response. */
    public static final int TOTAL_TOKENS = PROMPT_TOKENS + COMPLETION_TOKENS;

    /** Fixed token count per embedding response (embeddings have no completion tokens). */
    public static final int EMBED_TOKENS = 4;

    /** Fixed JSON response body for chat completions with hardcoded usage fields. */
    private static final String CHAT_BODY = "{"
            + "\"id\":\"chatcmpl-vlx\","
            + "\"object\":\"chat.completion\","
            + "\"created\":1735689600,"
            + "\"model\":\"" + CHAT_MODEL + "\","
            + "\"choices\":[{\"index\":0,\"finish_reason\":\"stop\","
            + "\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}],"
            + "\"usage\":{\"prompt_tokens\":" + PROMPT_TOKENS
            + ",\"completion_tokens\":" + COMPLETION_TOKENS
            + ",\"total_tokens\":" + TOTAL_TOKENS + "}"
            + "}";

    /** Fixed JSON response body for embeddings; a 3D vector suffices since values are unused. */
    private static final String EMBED_BODY = "{"
            + "\"object\":\"list\","
            + "\"model\":\"" + EMBED_MODEL + "\","
            + "\"data\":[{\"object\":\"embedding\",\"index\":0,"
            + "\"embedding\":[0.1,0.2,0.3]}],"
            + "\"usage\":{\"prompt_tokens\":" + EMBED_TOKENS
            + ",\"total_tokens\":" + EMBED_TOKENS + "}"
            + "}";

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;

        // Bind strictly to IPv4 loopback; this server is only used by the in-process client.
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        server.createContext("/v1/chat/completions", exchange -> reply(exchange, CHAT_BODY));
        server.createContext("/v1/embeddings", exchange -> reply(exchange, EMBED_BODY));
        server.start();
        System.out.println("Mock OpenAI server started on 127.0.0.1:" + port);

        String baseUrl = "http://127.0.0.1:" + port + "/v1";
        OpenAiChatModel chat = OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                // The mock server ignores the API key, but the client requires a non-empty value.
                .apiKey("vlx-not-a-real-key")
                .modelName(CHAT_MODEL)
                .build();
        OpenAiEmbeddingModel embed = OpenAiEmbeddingModel.builder()
                .baseUrl(baseUrl)
                .apiKey("vlx-not-a-real-key")
                .modelName(EMBED_MODEL)
                .build();

        long promptTokens = 0;
        long completionTokens = 0;
        long totalTokens = 0;
        long t0 = System.nanoTime();

        for (int i = 0; i < CHAT_CALLS; i++) {
            ChatResponse response = chat.chat(ChatRequest.builder()
                    .messages(dev.langchain4j.data.message.UserMessage.from("Question " + i))
                    .build());
            promptTokens += response.tokenUsage().inputTokenCount();
            completionTokens += response.tokenUsage().outputTokenCount();
            totalTokens += response.tokenUsage().totalTokenCount();
        }

        long embedTokens = 0;
        for (int i = 0; i < EMBED_CALLS; i++) {
            Response<List<Embedding>> response = embed.embedAll(
                    List.of(TextSegment.from("Text segment " + i)));
            embedTokens += response.tokenUsage().totalTokenCount();
        }

        long elapsed = System.nanoTime() - t0;
        server.stop(0);

        // Tally tokens independently on the caller side to cross-check against probe records.
        // The two totals come from separate paths: here from response getters,
        // and in the probe from bytecode instrumentation hooks.
        System.out.printf("Done: %d chat calls (%s), %d embed calls (%s), "
                        + "prompt tokens=%d, completion tokens=%d, total tokens=%d, embed tokens=%d, "
                        + "elapsed=%.1f ms, avg=%.0f us/call%n",
                CHAT_CALLS, CHAT_MODEL, EMBED_CALLS, EMBED_MODEL,
                promptTokens, completionTokens, totalTokens, embedTokens,
                elapsed / 1e6, elapsed / 1000.0 / (CHAT_CALLS + EMBED_CALLS));
    }

    /** Sends a hardcoded JSON response after a short artificial delay. */
    private static void reply(com.sun.net.httpserver.HttpExchange exchange, String body)
            throws java.io.IOException {
        // Drain the request body before responding to avoid connection reset on the client.
        exchange.getRequestBody().readAllBytes();
        try {
            Thread.sleep(SERVER_DELAY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
