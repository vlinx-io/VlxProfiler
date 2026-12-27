package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.transform.ProbeTransformer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import sample.StreamProbeSamples;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end bytecode transformation tests for the five streaming interception plan kinds
 * ({@code KIND_STREAM_SCOPE}, {@code KIND_STREAM_BEGIN}, {@code KIND_STREAM_ITEM},
 * {@code KIND_STREAM_END}, and {@code KIND_STREAM_FAIL}), plus class-header interface filtering.
 */
class ProbeStreamTransformTest {

    private int probeId;
    private static final int EVENT_STREAM = 2;

    private static final String MODEL = "sample/StreamProbeSamples$FakeStreamingModel";
    private static final String HTTP = "sample/StreamProbeSamples$FakeHttpClient";
    private static final String LISTENER = "sample/StreamProbeSamples$FakeListener";
    private static final String NOT_LISTENER = "sample/StreamProbeSamples$FakeNotListener";
    private static final String SSE = "sample/StreamProbeSamples$FakeSseListener";

    // ---------------- Stub streaming probe ----------------

    /** Emits streaming interception plans modeled after LangChain4j SSE streaming. */
    private static final class StreamProbe implements Probe, ProbeRegistry.PrefixHinted {
        @Override
        public String name() {
            return "fakestream";
        }

        @Override
        public String displayName() {
            return "FakeStream";
        }

        @Override
        public String[] classPrefixes() {
            return new String[]{"sample/StreamProbeSamples$"};
        }

        @Override
        public boolean matchesClass(String internalClassName) {
            return internalClassName.startsWith("sample/StreamProbeSamples$");
        }

        /** For classes ending in {@code Listener}, accept only those implementing {@link #SSE}. */
        @Override
        public boolean matchesClassHeader(String internalClassName, String superName,
                                          String[] interfaces) {
            if (!internalClassName.endsWith("Listener")) {
                return true;
            }
            for (String itf : interfaces) {
                if (SSE.equals(itf)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public String resolvePayload(int eventType, Object source) {
            return source == null ? null : "stream " + source;
        }

        @Override
        public InterceptPlan planFor(String internalClassName, String methodName,
                                     String descriptor, int access) {
            if (MODEL.equals(internalClassName)) {
                if ("chat".equals(methodName) || "chatThrowing".equals(methodName)) {
                    return new InterceptPlan(InterceptPlan.KIND_STREAM_SCOPE, EVENT_STREAM, -1, 0);
                }
                if ("open".equals(methodName)) {
                    // Return value is the stream key with a fixed event type (no outer scope needed)
                    return new InterceptPlan(InterceptPlan.KIND_STREAM_BEGIN, EVENT_STREAM, -1, 0);
                }
                return null;
            }
            if (HTTP.equals(internalClassName) && "execute".equals(methodName)) {
                return new InterceptPlan(InterceptPlan.KIND_STREAM_BEGIN, -1, -1, -1).asyncKey(2);
            }
            if (LISTENER.equals(internalClassName) || NOT_LISTENER.equals(internalClassName)) {
                if ("onEvent".equals(methodName)) {
                    return new InterceptPlan(InterceptPlan.KIND_STREAM_ITEM, EVENT_STREAM, -1, -1)
                            .asyncKey(InterceptPlan.ASYNC_KEY_RECEIVER);
                }
                if ("onClose".equals(methodName)) {
                    return new InterceptPlan(InterceptPlan.KIND_STREAM_END, EVENT_STREAM, -1, -1)
                            .asyncKey(InterceptPlan.ASYNC_KEY_RECEIVER);
                }
                if ("onError".equals(methodName)) {
                    return new InterceptPlan(InterceptPlan.KIND_STREAM_FAIL, EVENT_STREAM, -1, -1)
                            .asyncKey(InterceptPlan.ASYNC_KEY_RECEIVER);
                }
            }
            return null;
        }
    }

    // ---------------- Test harness ----------------

    private static final class RecordingSink implements ProbeRuntime.Sink {
        final List<long[]> events = new ArrayList<>();
        final Map<String, Integer> ids = new LinkedHashMap<>();

        @Override
        public synchronized void record(int probeId, int flags, int payloadIdx, int splitIdx,
                                        long durationNanos) {
            events.add(new long[]{probeId, flags, payloadIdx, splitIdx, durationNanos});
        }

        ProbePayloadCache.Interner interner() {
            return new ProbePayloadCache.Interner() {
                @Override
                public int intern(String template) {
                    return ids.computeIfAbsent(template, k -> ids.size() + 1);
                }

                @Override
                public void noteSample(int templateId, String rawExample) {
                }
            };
        }

        int idOf(String text) {
            Integer id = ids.get(text);
            return id == null ? -1 : id;
        }
    }

    /** Isolated class loader defining only the transformed target classes while delegating shared interfaces. */
    private static final class Rewritten extends ClassLoader {
        private final Map<String, byte[]> classes;

        Rewritten(Map<String, byte[]> classes) {
            super(ProbeStreamTransformTest.class.getClassLoader());
            this.classes = classes;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            byte[] bytes = classes.get(name);
            if (bytes == null) {
                return super.loadClass(name, resolve);
            }
            Class<?> found = findLoadedClass(name);
            if (found == null) {
                found = defineClass(name, bytes, 0, bytes.length);
            }
            if (resolve) {
                resolveClass(found);
            }
            return found;
        }
    }

    private RecordingSink sink;
    private ProbeTransformer transformer;
    private Class<?> modelClass;
    private Object model;
    private Object http;

    @BeforeEach
    void setUp() throws Exception {
        sink = new RecordingSink();
        ProbePayloadCache.reset();
        ProbePayloadCache.setInterner(sink.interner());
        ProbeRuntime.reset();
        ProbeRuntime.setSink(sink);
        StreamProbe probe = new StreamProbe();

        ProbeRegistry registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[0]);
        registry.register(probe);
        probeId = registry.idOf(probe);
        assertTrue(probeId >= 0, "Stub probe should be registered");

        int[] kinds = new int[probeId + 1];
        kinds[probeId] = ProbePayloadCache.KIND_RAW;
        Probe[] resolvers = new Probe[probeId + 1];
        resolvers[probeId] = probe;
        ProbeRuntime.setPayloadKinds(kinds);
        ProbeRuntime.setSplitProbes(new boolean[probeId + 1]);
        ProbeRuntime.setPayloadResolvers(resolvers);
        ProbeRuntime.setRecording(true);

        transformer = new ProbeTransformer(registry);
        ClassLoader appLoader = ProbeStreamTransformTest.class.getClassLoader();
        Map<String, byte[]> rewritten = new LinkedHashMap<>();
        for (String internalName : new String[]{MODEL, HTTP, LISTENER}) {
            byte[] out = transformer.transform(appLoader, internalName, null, null,
                    bytesOf(internalName));
            assertNotNull(out, internalName + " should be transformed");
            rewritten.put(internalName.replace('/', '.'), out);
        }

        Rewritten loader = new Rewritten(rewritten);
        modelClass = loader.loadClass(MODEL.replace('/', '.'));
        model = modelClass.getDeclaredConstructor().newInstance();
        http = modelClass.getMethod("http").invoke(model);
    }

    @AfterEach
    void tearDown() {
        ProbeRuntime.setRecording(false);
        ProbeRuntime.setSink(null);
        ProbeRuntime.setPayloadResolvers(null);
        ProbePayloadCache.setInterner(null);
        ProbeRuntime.reset();
        ProbePayloadCache.reset();
    }

    private static byte[] bytesOf(String internalName) throws IOException {
        try (InputStream in = ProbeStreamTransformTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(in, "Class resource not found: " + internalName);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /** Returns the most recent listener passed to the fake HTTP client. */
    private StreamProbeSamples.FakeSseListener lastListener() throws Exception {
        return (StreamProbeSamples.FakeSseListener) http.getClass()
                .getField("lastListener").get(http);
    }

    /** Delivers chunks and completion on a separate callback thread. */
    private static void deliver(StreamProbeSamples.FakeSseListener listener, int items,
                                boolean fail) throws InterruptedException {
        Thread worker = new Thread(() -> {
            try {
                for (int i = 0; i < items; i++) {
                    Thread.sleep(5);
                    listener.onEvent("chunk " + i);
                }
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (fail) {
                listener.onError(new IllegalStateException("stream broken"));
            } else {
                listener.onClose();
            }
        });
        worker.start();
        worker.join();
    }

    // ---------------- Test cases ----------------

    @Test
    void instrumentedScopeBindAndListenerBytecodePairsFullStream() throws Exception {
        AtomicInteger done = new AtomicInteger();
        Method chat = modelClass.getMethod("chat", String.class, Runnable.class);
        chat.invoke(model, "gpt-4o-mini", (Runnable) done::incrementAndGet);
        assertEquals(0, sink.events.size(), "Dispatch call itself should not emit an event");
        assertEquals(1, ProbeRuntime.streamOpened(probeId));

        StreamProbeSamples.FakeSseListener listener = lastListener();
        deliver(listener, 4, false);

        assertEquals(1, done.get(), "Application completion callback must still run");
        assertEquals(1, sink.events.size(), "Expected one event for the completed stream");
        long[] event = sink.events.get(0);
        assertEquals(probeId, event[0]);
        assertEquals(EVENT_STREAM, event[1]);
        assertEquals(sink.idOf("stream gpt-4o-mini"), (int) event[2],
                "Payload should be resolved from the model name in the initiation scope");
        assertTrue(event[4] >= 20_000_000L,
                "Duration should span until stream completion, recorded " + event[4] / 1_000_000 + " ms");
        assertEquals(4, ProbeRuntime.streamItems(probeId));
        assertEquals(1, ProbeRuntime.streamClosed(probeId));
    }

    @Test
    void dispatchWithoutInitiationScopeRecordsNothing() throws Exception {
        Method execute = http.getClass().getMethod("execute", String.class, Object.class,
                StreamProbeSamples.FakeSseListener.class);
        StreamProbeSamples.FakeSseListener stray = new StreamProbeSamples.FakeSseListener() {
            @Override
            public void onEvent(String event) {
            }

            @Override
            public void onClose() {
            }

            @Override
            public void onError(Throwable error) {
            }
        };
        execute.invoke(http, "POST /other", new Object(), stray);
        assertEquals(0, ProbeRuntime.streamOpened(probeId), "Unscoped HTTP streams must be ignored");
    }

    @Test
    void initiationScopeClearsSlotsWhenThrowing() throws Exception {
        Method chatThrowing = modelClass.getMethod("chatThrowing", String.class);
        assertThrows(Exception.class, () -> chatThrowing.invoke(model, "gpt-4o-mini"));

        Method execute = http.getClass().getMethod("execute", String.class, Object.class,
                StreamProbeSamples.FakeSseListener.class);
        execute.invoke(http, "POST /other", new Object(), lastListenerOrNew());
        assertEquals(0, ProbeRuntime.streamOpened(probeId),
                "Throwing initiation scope must clear thread-local slots in its finally block");
    }

    private StreamProbeSamples.FakeSseListener lastListenerOrNew() throws Exception {
        StreamProbeSamples.FakeSseListener last = lastListener();
        return last != null ? last : new StreamProbeSamples.FakeSseListener() {
            @Override
            public void onEvent(String event) {
            }

            @Override
            public void onClose() {
            }

            @Override
            public void onError(Throwable error) {
            }
        };
    }

    @Test
    void returnValueKeyStreamBeginPlanWorksEndToEnd() throws Exception {
        Method open = modelClass.getMethod("open", String.class);
        Object listener = open.invoke(model, "claude-sonnet");
        assertNotNull(listener, "Caller must still receive the returned listener");
        assertEquals(1, ProbeRuntime.streamOpened(probeId));

        deliver((StreamProbeSamples.FakeSseListener) listener, 2, false);
        assertEquals(1, sink.events.size());
        assertEquals(sink.idOf("stream claude-sonnet"), (int) sink.events.get(0)[2]);
        assertEquals(2, ProbeRuntime.streamItems(probeId));
    }

    @Test
    void instrumentedErrorCallbackSetsThrewFlag() throws Exception {
        modelClass.getMethod("chat", String.class, Runnable.class)
                .invoke(model, "gpt-4o-mini", (Runnable) () -> { });
        deliver(lastListener(), 1, true);
        assertEquals(1, sink.events.size());
        assertTrue((sink.events.get(0)[1] & ProbeRuntime.FLAG_THREW) != 0);
        assertEquals(1, ProbeRuntime.streamFailed(probeId));
    }

    @Test
    void classNotImplementingTargetInterfaceIsLeftUnmodified() throws Exception {
        // Method names match planFor, so only matchesClassHeader prevents bytecode modification
        byte[] out = transformer.transform(ProbeStreamTransformTest.class.getClassLoader(),
                NOT_LISTENER, null, null, bytesOf(NOT_LISTENER));
        assertNull(out, "Class not implementing the target interface must not be transformed");
    }
}
