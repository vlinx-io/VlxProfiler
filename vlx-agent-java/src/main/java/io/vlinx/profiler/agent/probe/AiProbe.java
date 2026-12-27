package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AI / LLM client probe: records latency for each chat completion, embedding, or streaming chat
 * request, and accumulates prompt/completion/total token usage counters.
 *
 * <p>Event payloads record only {@code "<action> <model>"}, such as {@code chat gpt-4o-mini} or
 * {@code embed text-embedding-3-small}. Prompts and responses are never captured so sensitive user
 * content cannot enter snapshots and event grouping by model remains meaningful.
 *
 * <h2>Spring AI Interception Points</h2>
 *
 * <ul>
 *   <li><b>Blocking chat &amp; embeddings</b>: {@code OpenAiApi.chatCompletionEntity(request, headers)}
 *       and {@code OpenAiApi.embeddings(request)} perform synchronous {@code RestClient} HTTP
 *       round-trips. Higher-level {@code OpenAiChatModel.call(Prompt)} is intentionally skipped
 *       because tool-calling loops inside it can perform multiple round-trips per call.</li>
 *   <li><b>Streaming chat</b>: {@code OpenAiApi.chatCompletionStream(request, headers)} returns a
 *       Reactor {@code Flux}. Because stream consumption happens asynchronously in caller
 *       subscribers without a dedicated per-request listener class, {@link #wrapStream} wraps the
 *       returned {@code Flux} via reflection with {@code doOnNext} and {@code doFinally}
 *       ({@link InterceptPlan#KIND_STREAM_WRAP}). Using {@code doFinally} covers completion, error,
 *       and cancellation so cancelled streams never linger in the pending table.</li>
 *   <li><b>Token accounting</b>: {@code ChatResponseMetadata.Builder.usage(Usage)} is intercepted
 *       with {@link InterceptPlan#ATTACH_STORE_OBJECT} to read token counts without emitting a
 *       synthetic event, deduplicating {@code MessageAggregator} stream rollups.</li>
 * </ul>
 *
 * <h2>LangChain4j Interception Points</h2>
 *
 * <ul>
 *   <li><b>Blocking chat &amp; embeddings</b>: {@code DefaultOpenAiClient.chatCompletion} and
 *       {@code embedding} attach the resolved {@code "<action> <model>"} payload and event type
 *       onto the returned {@code RequestExecutor} ({@link InterceptPlan#ATTACH_STORE_OBJECT_TYPED}),
 *       and {@code RequestExecutor.execute()} looks them up on the blocking round-trip
 *       ({@link InterceptPlan#ATTACH_LOOKUP_TYPED}). Unattached executor calls (e.g. moderation or
 *       image endpoints) are ignored.</li>
 *   <li><b>Streaming chat</b>: {@code OpenAiStreamingChatModel.doChat} opens a thread-local stream
 *       scope ({@link InterceptPlan#KIND_STREAM_SCOPE}) carrying {@code "stream <model>"},
 *       {@code JdkHttpClient.execute} starts the stream keyed by the {@code ServerSentEventListener}
 *       argument ({@link InterceptPlan#KIND_STREAM_BEGIN}), and anonymous listener implementations
 *       under {@code StreamingRequestExecutor$} report chunks and termination via {@code onEvent},
 *       {@code onClose}, and {@code onError}.</li>
 *   <li><b>Token accounting</b>: {@code OpenAiUtils.tokenUsageFrom(Usage)} accumulates token counts
 *       for both synchronous and streaming responses.</li>
 * </ul>
 */
final class AiProbe implements Probe, ProbeRegistry.PrefixHinted {

    /** Synchronous chat completion request. */
    static final int EVENT_CHAT = 0;
    /** Synchronous embedding request. */
    static final int EVENT_EMBED = 1;
    /** Streaming chat completion measured from request dispatch until stream termination. */
    static final int EVENT_CHAT_STREAM = 2;

    private static final String OPENAI_API = "org/springframework/ai/openai/api/OpenAiApi";
    /** {@code chatCompletionStream(request, headers)} returning {@code Flux}. */
    private static final String CHAT_STREAM_DESC =
            "(Lorg/springframework/ai/openai/api/OpenAiApi$ChatCompletionRequest;"
                    + "Lorg/springframework/util/MultiValueMap;)"
                    + "Lreactor/core/publisher/Flux;";
    private static final String METADATA_BUILDER =
            "org/springframework/ai/chat/metadata/ChatResponseMetadata$Builder";

    private static final String CHAT_DESC =
            "(Lorg/springframework/ai/openai/api/OpenAiApi$ChatCompletionRequest;"
                    + "Lorg/springframework/util/MultiValueMap;)"
                    + "Lorg/springframework/http/ResponseEntity;";
    private static final String EMBED_DESC =
            "(Lorg/springframework/ai/openai/api/OpenAiApi$EmbeddingRequest;)"
                    + "Lorg/springframework/http/ResponseEntity;";
    private static final String USAGE_DESC =
            "(Lorg/springframework/ai/chat/metadata/Usage;)"
                    + "Lorg/springframework/ai/chat/metadata/ChatResponseMetadata$Builder;";

    // ---- LangChain4j synchronous client ----

    private static final String LC4J_CLIENT =
            "dev/langchain4j/model/openai/internal/DefaultOpenAiClient";
    private static final String LC4J_EXECUTOR =
            "dev/langchain4j/model/openai/internal/RequestExecutor";
    private static final String LC4J_UTILS =
            "dev/langchain4j/model/openai/internal/OpenAiUtils";

    private static final String LC4J_CHAT_DESC =
            "(Ldev/langchain4j/model/openai/internal/chat/ChatCompletionRequest;)"
                    + "Ldev/langchain4j/model/openai/internal/SyncOrAsyncOrStreaming;";
    private static final String LC4J_EMBED_DESC =
            "(Ldev/langchain4j/model/openai/internal/embedding/EmbeddingRequest;)"
                    + "Ldev/langchain4j/model/openai/internal/SyncOrAsync;";
    private static final String LC4J_EXECUTE_DESC = "()Ljava/lang/Object;";
    private static final String LC4J_USAGE_DESC =
            "(Ldev/langchain4j/model/openai/internal/shared/Usage;)"
                    + "Ldev/langchain4j/model/openai/OpenAiTokenUsage;";

    // ---- LangChain4j streaming path ----

    /** Streaming model initiator frame holding {@code ChatRequest.modelName()}. */
    private static final String LC4J_STREAMING_MODEL =
            "dev/langchain4j/model/openai/OpenAiStreamingChatModel";
    private static final String LC4J_STREAM_CHAT_DESC =
            "(Ldev/langchain4j/model/chat/request/ChatRequest;"
                    + "Ldev/langchain4j/model/chat/response/StreamingChatResponseHandler;)V";
    /** Default LangChain4j HTTP client SSE dispatch point. */
    private static final String LC4J_JDK_HTTP = "dev/langchain4j/http/client/jdk/JdkHttpClient";
    private static final String LC4J_SSE_EXECUTE_DESC =
            "(Ldev/langchain4j/http/client/HttpRequest;"
                    + "Ldev/langchain4j/http/client/sse/ServerSentEventParser;"
                    + "Ldev/langchain4j/http/client/sse/ServerSentEventListener;)V";
    /**
     * Prefix for anonymous inner classes inside {@code StreamingRequestExecutor}; filtered by
     * implemented interface in {@link #matchesClassHeader}.
     */
    private static final String LC4J_LISTENER_PREFIX =
            "dev/langchain4j/model/openai/internal/StreamingRequestExecutor$";
    private static final String LC4J_SSE_LISTENER =
            "dev/langchain4j/http/client/sse/ServerSentEventListener";
    private static final String LC4J_ON_EVENT_DESC =
            "(Ldev/langchain4j/http/client/sse/ServerSentEvent;)V";
    private static final String LC4J_ON_ERROR_DESC = "(Ljava/lang/Throwable;)V";

    /**
     * Per-class cached model-name getter ({@code model()} on OpenAI wire DTOs or
     * {@code modelName()} on LangChain4j {@code ChatRequest}).
     */
    private static final ClassValue<Method> MODELS = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            Method model = PayloadAccessors.find(type, "model", true);
            return model != PayloadAccessors.NONE ? model
                    : PayloadAccessors.find(type, "modelName", true);
        }
    };

    /** Per-class cached token usage accessors. */
    private static final ClassValue<UsageAccessor> USAGES = new ClassValue<UsageAccessor>() {
        @Override
        protected UsageAccessor computeValue(Class<?> type) {
            return UsageAccessor.of(type);
        }
    };

    /**
     * Process-wide atomic token counters reported into snapshot metadata on exit.
     */
    private static final AtomicLong PROMPT_TOKENS = new AtomicLong();
    private static final AtomicLong COMPLETION_TOKENS = new AtomicLong();
    private static final AtomicLong TOTAL_TOKENS = new AtomicLong();
    /** Number of responses that reported non-zero token usage. */
    private static final AtomicLong ACCOUNTED_CALLS = new AtomicLong();

    @Override
    public String name() {
        return "ai";
    }

    @Override
    public String displayName() {
        return "AI";
    }

    /**
     * Keeps payload strings raw because digits inside model identifiers (e.g. {@code gpt-4o},
     * {@code text-embedding-3-small}) are part of the model name and must not be normalized away.
     */
    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{OPENAI_API, METADATA_BUILDER, LC4J_CLIENT, LC4J_EXECUTOR,
                LC4J_UTILS, LC4J_STREAMING_MODEL, LC4J_JDK_HTTP, LC4J_LISTENER_PREFIX};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        return OPENAI_API.equals(internalClassName)
                || METADATA_BUILDER.equals(internalClassName)
                || LC4J_CLIENT.equals(internalClassName)
                || LC4J_EXECUTOR.equals(internalClassName)
                || LC4J_UTILS.equals(internalClassName)
                || LC4J_STREAMING_MODEL.equals(internalClassName)
                || LC4J_JDK_HTTP.equals(internalClassName)
                || internalClassName.startsWith(LC4J_LISTENER_PREFIX);
    }

    /**
     * Among anonymous inner classes under {@code StreamingRequestExecutor$}, accepts only the one
     * implementing {@code ServerSentEventListener}.
     */
    @Override
    public boolean matchesClassHeader(String internalClassName, String superName,
                                      String[] interfaces) {
        if (!internalClassName.startsWith(LC4J_LISTENER_PREFIX)) {
            return true;
        }
        if (interfaces == null) {
            return false;
        }
        for (String itf : interfaces) {
            if (LC4J_SSE_LISTENER.equals(itf)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        // Skip abstract, native, bridge, and synthetic methods.
        if ((access & 0x0400) != 0 || (access & 0x0100) != 0
                || (access & 0x0040) != 0 || (access & 0x1000) != 0) {
            return null;
        }
        if (OPENAI_API.equals(internalClassName)) {
            if ("chatCompletionEntity".equals(methodName) && CHAT_DESC.equals(descriptor)) {
                // Intercept only the two-argument overload with headers; the single-argument
                // overload delegates directly to this one.
                return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_CHAT, -1, 0);
            }
            if ("embeddings".equals(methodName) && EMBED_DESC.equals(descriptor)) {
                return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_EMBED, -1, 0);
            }
            if ("chatCompletionStream".equals(methodName)
                    && CHAT_STREAM_DESC.equals(descriptor)) {
                return new InterceptPlan(InterceptPlan.KIND_STREAM_WRAP, EVENT_CHAT_STREAM,
                        -1, 0);
            }
            return null;
        }
        if (METADATA_BUILDER.equals(internalClassName) && "usage".equals(methodName)
                && USAGE_DESC.equals(descriptor)) {
            // Side-effect-only hook to record token usage without emitting an event.
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_CHAT, -1, 0,
                    InterceptPlan.ATTACH_STORE_OBJECT, -1);
        }
        if (LC4J_CLIENT.equals(internalClassName)) {
            if ("chatCompletion".equals(methodName) && LC4J_CHAT_DESC.equals(descriptor)) {
                return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_CHAT, -1, 0,
                        InterceptPlan.ATTACH_STORE_OBJECT_TYPED, -1);
            }
            if ("embedding".equals(methodName) && LC4J_EMBED_DESC.equals(descriptor)) {
                return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_EMBED, -1, 0,
                        InterceptPlan.ATTACH_STORE_OBJECT_TYPED, -1);
            }
            return null;
        }
        if (LC4J_EXECUTOR.equals(internalClassName) && "execute".equals(methodName)
                && LC4J_EXECUTE_DESC.equals(descriptor)) {
            // Blocking HTTP round-trip; event type and payload come from the attached entry.
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, -1, -1, -1,
                    InterceptPlan.ATTACH_LOOKUP_TYPED);
        }
        if (LC4J_UTILS.equals(internalClassName) && "tokenUsageFrom".equals(methodName)
                && LC4J_USAGE_DESC.equals(descriptor)) {
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_CHAT, -1, 0,
                    InterceptPlan.ATTACH_STORE_OBJECT, -1);
        }
        if (LC4J_STREAMING_MODEL.equals(internalClassName) && "doChat".equals(methodName)
                && LC4J_STREAM_CHAT_DESC.equals(descriptor)) {
            return new InterceptPlan(InterceptPlan.KIND_STREAM_SCOPE, EVENT_CHAT_STREAM, -1, 0);
        }
        if (LC4J_JDK_HTTP.equals(internalClassName) && "execute".equals(methodName)
                && LC4J_SSE_EXECUTE_DESC.equals(descriptor)) {
            // Keyed by argument 2 (the ServerSentEventListener); ignored if no stream scope is active.
            return new InterceptPlan(InterceptPlan.KIND_STREAM_BEGIN, -1, -1, -1)
                    .asyncKey(2);
        }
        if (internalClassName.startsWith(LC4J_LISTENER_PREFIX)) {
            if ("onEvent".equals(methodName) && LC4J_ON_EVENT_DESC.equals(descriptor)) {
                return new InterceptPlan(InterceptPlan.KIND_STREAM_ITEM, EVENT_CHAT_STREAM, -1, -1)
                        .asyncKey(InterceptPlan.ASYNC_KEY_RECEIVER);
            }
            if ("onClose".equals(methodName) && "()V".equals(descriptor)) {
                return new InterceptPlan(InterceptPlan.KIND_STREAM_END, EVENT_CHAT_STREAM, -1, -1)
                        .asyncKey(InterceptPlan.ASYNC_KEY_RECEIVER);
            }
            if ("onError".equals(methodName) && LC4J_ON_ERROR_DESC.equals(descriptor)) {
                return new InterceptPlan(InterceptPlan.KIND_STREAM_FAIL, EVENT_CHAT_STREAM, -1, -1)
                        .asyncKey(InterceptPlan.ASYNC_KEY_RECEIVER);
            }
            return null;
        }
        return null;
    }

    /**
     * Resolves the {@code "<action> <model>"} payload string from the request object without
     * touching prompt content.
     */
    @Override
    public String resolvePayload(int eventType, Object source) {
        String action = eventType == EVENT_EMBED ? "embed"
                : eventType == EVENT_CHAT_STREAM ? "stream" : "chat";
        if (source == null) {
            return action;
        }
        Method model = MODELS.get(source.getClass());
        if (model == PayloadAccessors.NONE) {
            return action;
        }
        try {
            String name = PayloadAccessors.stringify(model.invoke(source));
            return name == null ? action : action + " " + name;
        } catch (Throwable t) {
            return action;
        }
    }

    /**
     * Wraps a Spring AI streaming {@code Flux} return value with {@code doOnNext} and
     * {@code doFinally} callbacks to observe chunk arrival and stream termination.
     *
     * <p>Methods are looked up on the public {@code reactor.core.publisher.Flux} class rather than
     * package-private operator subclasses (such as {@code FluxMap}). Falls back to returning
     * {@code returned} unchanged on any reflective failure.
     */
    @Override
    public Object wrapStream(int probeId, int eventType, Object returned, Object key) {
        FluxHooks hooks = FLUX_HOOKS.get(returned.getClass());
        if (hooks == FluxHooks.NONE) {
            return returned;
        }
        try {
            Object withItems = hooks.doOnNext.invoke(returned,
                    (java.util.function.Consumer<Object>) item ->
                            ProbeRuntime.onStreamItem(probeId, key));
            return hooks.doFinally.invoke(withItems,
                    (java.util.function.Consumer<Object>) signal ->
                            ProbeRuntime.onStreamEnd(probeId, key,
                                    "onError".equals(String.valueOf(signal))));
        } catch (Throwable t) {
            return returned;
        }
    }

    /** Cached {@code Flux.doOnNext} and {@code Flux.doFinally} handles per concrete publisher class. */
    private static final ClassValue<FluxHooks> FLUX_HOOKS = new ClassValue<FluxHooks>() {
        @Override
        protected FluxHooks computeValue(Class<?> type) {
            try {
                Class<?> flux = Class.forName("reactor.core.publisher.Flux", false,
                        type.getClassLoader());
                if (!flux.isAssignableFrom(type)) {
                    return FluxHooks.NONE;
                }
                Method doOnNext = flux.getMethod("doOnNext", java.util.function.Consumer.class);
                Method doFinally = flux.getMethod("doFinally", java.util.function.Consumer.class);
                return new FluxHooks(doOnNext, doFinally);
            } catch (Throwable t) {
                return FluxHooks.NONE;
            }
        }
    };

    /** Pair of reflective {@code Flux.doOnNext} and {@code Flux.doFinally} methods. */
    private static final class FluxHooks {
        static final FluxHooks NONE = new FluxHooks(null, null);

        final Method doOnNext;
        final Method doFinally;

        FluxHooks(Method doOnNext, Method doFinally) {
            this.doOnNext = doOnNext;
            this.doFinally = doFinally;
        }
    }

    /**
     * Filters out the duplicate {@code Usage} rollup constructed by Spring AI's
     * {@code MessageAggregator} after the final streaming chunk has already reported usage.
     */
    private static boolean isAggregatedUsage(Object usage) {
        return usage.getClass().getName()
                .startsWith("org.springframework.ai.chat.model.MessageAggregator");
    }

    /**
     * Accumulates prompt, completion, and total token counts from a {@code Usage} instance and
     * returns {@code null} so no payload attachment entry is stored.
     */
    @Override
    public String resolvePayload(Object first, Object second) {
        if (first == null) {
            return null;
        }
        if (isAggregatedUsage(first)) {
            return null;
        }
        UsageAccessor accessor = USAGES.get(first.getClass());
        long prompt = accessor.read(accessor.prompt, first);
        long completion = accessor.read(accessor.completion, first);
        long total = accessor.read(accessor.total, first);
        if (total <= 0) {
            total = prompt + completion;
        }
        if (prompt <= 0 && completion <= 0 && total <= 0) {
            return null;
        }
        PROMPT_TOKENS.addAndGet(prompt);
        COMPLETION_TOKENS.addAndGet(completion);
        TOTAL_TOKENS.addAndGet(total);
        ACCOUNTED_CALLS.incrementAndGet();
        return null;
    }

    /**
     * Publishes accumulated token totals to native snapshot metadata if at least one call reported
     * usage.
     */
    @Override
    public void publishStats(int probeId) {
        long calls = ACCOUNTED_CALLS.get();
        if (calls <= 0) {
            return;
        }
        ProbeNative.noteProbeStat(probeId, "tokens.calls", Long.toString(calls));
        ProbeNative.noteProbeStat(probeId, "tokens.prompt",
                Long.toString(PROMPT_TOKENS.get()));
        ProbeNative.noteProbeStat(probeId, "tokens.completion",
                Long.toString(COMPLETION_TOKENS.get()));
        ProbeNative.noteProbeStat(probeId, "tokens.total", Long.toString(TOTAL_TOKENS.get()));
    }

    /** Resets accumulated token counters for unit testing. */
    static void resetTokens() {
        PROMPT_TOKENS.set(0);
        COMPLETION_TOKENS.set(0);
        TOTAL_TOKENS.set(0);
        ACCOUNTED_CALLS.set(0);
    }

    static long promptTokens() {
        return PROMPT_TOKENS.get();
    }

    static long completionTokens() {
        return COMPLETION_TOKENS.get();
    }

    static long totalTokens() {
        return TOTAL_TOKENS.get();
    }

    static long accountedCalls() {
        return ACCOUNTED_CALLS.get();
    }

    /** Reflective getters for prompt, completion, and total token counts on a usage DTO. */
    private static final class UsageAccessor {
        final Method prompt;
        final Method completion;
        final Method total;

        UsageAccessor(Method prompt, Method completion, Method total) {
            this.prompt = prompt;
            this.completion = completion;
            this.total = total;
        }

        static UsageAccessor of(Class<?> type) {
            // Spring AI uses getPromptTokens() while LangChain4j uses promptTokens().
            return new UsageAccessor(
                    either(type, "getPromptTokens", "promptTokens"),
                    either(type, "getCompletionTokens", "completionTokens"),
                    either(type, "getTotalTokens", "totalTokens"));
        }

        private static Method either(Class<?> type, String first, String second) {
            // Pass leaf=false so boxed Integer/Long return types are accepted.
            Method found = PayloadAccessors.find(type, first, false);
            return found != PayloadAccessors.NONE ? found
                    : PayloadAccessors.find(type, second, false);
        }

        long read(Method getter, Object usage) {
            if (getter == PayloadAccessors.NONE) {
                return 0;
            }
            try {
                Object value = getter.invoke(usage);
                return value instanceof Number ? ((Number) value).longValue() : 0;
            } catch (Throwable t) {
                return 0;
            }
        }
    }
}
