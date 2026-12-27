package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.transform.ProbeTransformer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import sample.StreamProbeSamples;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bytecode transformation and fallback tests for {@code KIND_STREAM_WRAP}, where the probe wraps
 * the stream object returned to application code.
 *
 * <p>Because return-value wrapping replaces the reference seen by application code, failure safety
 * is critical: if {@link Probe#wrapStream} throws an exception or returns {@code null}, the caller
 * must still receive the original unwrapped stream object and zero events should be recorded.
 */
class ProbeStreamWrapTransformTest {

    private static final int EVENT_STREAM = 2;
    private static final String API = "sample/StreamProbeSamples$FakeStreamingApi";

    /** Configurable wrapping behavior per test case. */
    private enum WrapMode {
        /** Attach item/completion callbacks normally. */
        NORMAL,
        /** Throw an exception inside {@code wrapStream}. */
        THROW,
        /** Return {@code null} from {@code wrapStream}. */
        NULL,
        /** Return the original object without attaching callbacks. */
        PASS_THROUGH
    }

    private static WrapMode wrapMode = WrapMode.NORMAL;

    /** Stub probe modeled after reactive stream wrapping (e.g. Spring AI {@code Flux}). */
    private static final class WrapProbe implements Probe, ProbeRegistry.PrefixHinted {
        @Override
        public String name() {
            return "fakewrap";
        }

        @Override
        public String displayName() {
            return "FakeWrap";
        }

        @Override
        public String[] classPrefixes() {
            return new String[]{"sample/StreamProbeSamples$"};
        }

        @Override
        public boolean matchesClass(String internalClassName) {
            return API.equals(internalClassName);
        }

        @Override
        public String resolvePayload(int eventType, Object source) {
            return source == null ? null : "stream " + source;
        }

        @Override
        public Object wrapStream(int probeId, int eventType, Object returned, Object key) {
            switch (wrapMode) {
                case THROW:
                    throw new IllegalStateException("wrap failed");
                case NULL:
                    return null;
                case PASS_THROUGH:
                    return returned;
                default:
                    break;
            }
            StreamProbeSamples.FakeFlux flux = (StreamProbeSamples.FakeFlux) returned;
            flux.onItem = () -> ProbeRuntime.onStreamItem(probeId, key);
            flux.onEnd = failed -> ProbeRuntime.onStreamEnd(probeId, key, failed);
            return flux;
        }

        @Override
        public InterceptPlan planFor(String internalClassName, String methodName,
                                     String descriptor, int access) {
            if (!API.equals(internalClassName)) {
                return null;
            }
            if ("chatCompletionStream".equals(methodName) || "countStreams".equals(methodName)) {
                // countStreams returns primitive int; ProbeTransformer must reject wrapping it
                return new InterceptPlan(InterceptPlan.KIND_STREAM_WRAP, EVENT_STREAM, -1, 0);
            }
            return null;
        }
    }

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

    /** Isolated class loader defining only the transformed target API class. */
    private static final class Rewritten extends ClassLoader {
        private final Map<String, byte[]> classes;

        Rewritten(Map<String, byte[]> classes) {
            super(ProbeStreamWrapTransformTest.class.getClassLoader());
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
    private Object api;

    @BeforeEach
    void setUp() throws Exception {
        wrapMode = WrapMode.NORMAL;
        sink = new RecordingSink();
        ProbePayloadCache.reset();
        ProbePayloadCache.setInterner(sink.interner());
        ProbeRuntime.reset();
        ProbeRuntime.setSink(sink);
        WrapProbe probe = new WrapProbe();

        ProbeRegistry registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[0]);
        registry.register(probe);
        int probeId = registry.idOf(probe);
        assertTrue(probeId >= 0, "Stub wrap probe should be registered");

        int[] kinds = new int[probeId + 1];
        kinds[probeId] = ProbePayloadCache.KIND_RAW;
        Probe[] resolvers = new Probe[probeId + 1];
        resolvers[probeId] = probe;
        ProbeRuntime.setPayloadKinds(kinds);
        ProbeRuntime.setSplitProbes(new boolean[probeId + 1]);
        ProbeRuntime.setPayloadResolvers(resolvers);
        ProbeRuntime.setRecording(true);

        ProbeTransformer transformer = new ProbeTransformer(registry);
        ClassLoader appLoader = ProbeStreamWrapTransformTest.class.getClassLoader();
        byte[] out = transformer.transform(appLoader, API, null, null, bytesOf(API));
        assertNotNull(out, "Streaming API class should be transformed");
        Map<String, byte[]> rewritten = new LinkedHashMap<>();
        rewritten.put(API.replace('/', '.'), out);
        Rewritten loader = new Rewritten(rewritten);
        api = loader.loadClass(API.replace('/', '.')).getDeclaredConstructor().newInstance();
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

    /** Invokes {@code chatCompletionStream} on the instrumented API instance. */
    private StreamProbeSamples.FakeFlux call(int items, boolean fail) throws Exception {
        return (StreamProbeSamples.FakeFlux) api.getClass()
                .getMethod("chatCompletionStream", String.class, int.class, boolean.class)
                .invoke(api, "gpt-4o-mini", items, fail);
    }

    @Test
    void wrappedStreamRecordsSingleEventAfterCompletion() throws Exception {
        StreamProbeSamples.FakeFlux flux = call(4, false);
        assertEquals(4, flux.subscribe(), "Subscriber item count must not be altered by wrapping");

        assertEquals(1, sink.events.size(), "One completed stream should emit one event");
        long[] event = sink.events.get(0);
        assertEquals(sink.idOf("stream gpt-4o-mini"), (int) event[2], "Expected action + model payload");
        assertTrue(event[4] > 0, "Duration should cover dispatch through stream completion");
    }

    @Test
    void failedWrappedStreamRecordsEventWithThrewFlag() throws Exception {
        StreamProbeSamples.FakeFlux flux = call(2, true);
        assertThrows(IllegalStateException.class, flux::subscribe, "Stream exception must propagate unchanged");

        assertEquals(1, sink.events.size(), "Failed stream must still emit one event");
        assertTrue((sink.events.get(0)[1] & ProbeRuntime.FLAG_THREW) != 0, "Error flag bit must be set");
    }

    @Test
    void callerReceivesOriginalStreamWhenWrapThrows() throws Exception {
        wrapMode = WrapMode.THROW;
        StreamProbeSamples.FakeFlux flux = call(3, false);
        assertNotNull(flux, "Original stream must be returned when wrapStream throws");
        assertEquals(3, flux.subscribe(), "Unwrapped stream must execute normally");
        assertEquals(0, sink.events.size(), "Unwrapped stream should not emit events");
    }

    @Test
    void callerReceivesOriginalStreamWhenWrapReturnsNull() throws Exception {
        wrapMode = WrapMode.NULL;
        StreamProbeSamples.FakeFlux flux = call(3, false);
        assertNotNull(flux, "Original stream must be returned when wrapStream returns null");
        assertEquals(3, flux.subscribe());
        assertEquals(0, sink.events.size(), "Unwrapped stream should not emit events");
    }

    @Test
    void passThroughWrapLeavesOriginalStreamUnmodified() throws Exception {
        wrapMode = WrapMode.PASS_THROUGH;
        StreamProbeSamples.FakeFlux flux = call(2, false);
        assertSame(null, flux.onItem, "Pass-through mode leaves callbacks unattached");
        assertEquals(2, flux.subscribe());
        assertEquals(0, sink.events.size(), "No completion signal means no event emitted");
    }

    @Test
    void concurrentWrappedStreamsTrackIndependently() throws Exception {
        StreamProbeSamples.FakeFlux first = call(2, false);
        StreamProbeSamples.FakeFlux second = call(5, false);
        assertNotSame(first, second, "Each call creates a distinct stream");

        second.subscribe();
        first.subscribe();

        assertEquals(2, sink.events.size(), "Two independent streams must emit two events");
    }

    @Test
    void primitiveReturnMethodIsSkippedByTransformer() throws Exception {
        // ProbeTransformer must guard against KIND_STREAM_WRAP on primitive-returning methods
        // prior to bytecode emission so class verification succeeds.
        int count = (int) api.getClass().getMethod("countStreams", String.class)
                .invoke(api, "gpt-4o-mini");
        assertEquals(1, count, "Primitive-returning method must run unchanged");
        assertEquals(0, sink.events.size(), "No stream events should be recorded");
    }

    private static byte[] bytesOf(String internalName) throws IOException {
        try (InputStream in = ProbeStreamWrapTransformTest.class.getClassLoader()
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
}
