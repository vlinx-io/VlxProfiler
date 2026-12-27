package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.transform.ProbeTransformer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end bytecode transformation tests for async correlation and typed object attachment.
 *
 * <p>{@code LongTailProbePlanTest} verifies method selection and {@code ProbeRuntimeAsyncTest}
 * verifies runtime hook accounting; this test verifies the <b>ASM instructions emitted by
 * {@link ProbeTransformer}</b> by transforming, loading, and executing target classes to catch
 * {@link VerifyError}s or operand stack ordering bugs.
 */
class ProbeAsyncTransformTest {

    /** Assigned ID of the test probe in the registry (placed after built-in probes). */
    private int probeId;
    private static final int EVENT_ASYNC = 2;

    private static final String CLIENT = "sample/AsyncProbeSamples$FakeClient";
    private static final String TOKEN = "sample/AsyncProbeSamples$FakeToken";
    private static final String EXECUTOR = "sample/AsyncProbeSamples$FakeExecutor";

    // ---------------- Fake probe ----------------

    /** Emits async and typed-attachment plans for the three sample classes. */
    private static final class AsyncProbe implements Probe, ProbeRegistry.PrefixHinted {
        @Override
        public String name() {
            return "fakeasync";
        }

        @Override
        public String displayName() {
            return "FakeAsync";
        }

        @Override
        public String[] classPrefixes() {
            return new String[]{CLIENT, TOKEN, EXECUTOR};
        }

        @Override
        public boolean matchesClass(String internalClassName) {
            return CLIENT.equals(internalClassName) || TOKEN.equals(internalClassName)
                    || EXECUTOR.equals(internalClassName);
        }

        @Override
        public String resolvePayload(int eventType, Object source) {
            if (source == null) {
                return null;
            }
            return (eventType == 1 ? "embed " : "chat ") + source;
        }

        @Override
        public InterceptPlan planFor(String internalClassName, String methodName,
                                     String descriptor, int access) {
            if (CLIENT.equals(internalClassName)) {
                if ("send".equals(methodName)) {
                    return new InterceptPlan(InterceptPlan.KIND_ASYNC_BEGIN, EVENT_ASYNC, -1, 0);
                }
                if ("sendStage".equals(methodName)) {
                    return new InterceptPlan(InterceptPlan.KIND_ASYNC_BEGIN, EVENT_ASYNC, -1, 0);
                }
                if ("open".equals(methodName)) {
                    return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, 1, -1, 0,
                            InterceptPlan.ATTACH_STORE_OBJECT_TYPED, -1);
                }
                return null;
            }
            if (TOKEN.equals(internalClassName) && "deliver".equals(methodName)) {
                return new InterceptPlan(InterceptPlan.KIND_ASYNC_END, EVENT_ASYNC, -1, -1)
                        .asyncKey(InterceptPlan.ASYNC_KEY_RECEIVER);
            }
            if (EXECUTOR.equals(internalClassName) && "execute".equals(methodName)) {
                return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, -1, -1, -1,
                        InterceptPlan.ATTACH_LOOKUP_TYPED);
            }
            return null;
        }
    }

    // ---------------- Test harness ----------------

    /** Captures probe events forwarded to the sink. */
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

    /**
     * Defines transformed bytecode for the three sample classes in an isolated loader while
     * delegating everything else to the parent class loader.
     */
    private static final class Rewritten extends ClassLoader {
        private final Map<String, byte[]> classes;

        Rewritten(Map<String, byte[]> classes) {
            super(ProbeAsyncTransformTest.class.getClassLoader());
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
    private Class<?> clientClass;
    private Object client;

    @BeforeEach
    void setUp() throws Exception {
        sink = new RecordingSink();
        ProbePayloadCache.reset();
        ProbePayloadCache.setInterner(sink.interner());
        ProbeRuntime.reset();
        ProbeRuntime.setSink(sink);
        AsyncProbe probe = new AsyncProbe();

        ProbeRegistry registry = ProbeRegistry.createDefault();
        registry.enableOnly(new String[0]);
        registry.register(probe);
        probeId = registry.idOf(probe);
        assertTrue(probeId >= 0, "Fake probe should be registered with a valid ID");

        // All three probeId-indexed runtime tables must cover probeId.
        int[] kinds = new int[probeId + 1];
        kinds[probeId] = ProbePayloadCache.KIND_RAW;
        Probe[] resolvers = new Probe[probeId + 1];
        resolvers[probeId] = probe;
        ProbeRuntime.setPayloadKinds(kinds);
        ProbeRuntime.setSplitProbes(new boolean[probeId + 1]);
        ProbeRuntime.setPayloadResolvers(resolvers);
        ProbeRuntime.setRecording(true);

        ProbeTransformer transformer = new ProbeTransformer(registry);
        ClassLoader appLoader = ProbeAsyncTransformTest.class.getClassLoader();
        Map<String, byte[]> rewritten = new LinkedHashMap<>();
        for (String internalName : new String[]{CLIENT, TOKEN, EXECUTOR}) {
            byte[] out = transformer.transform(appLoader, internalName, null, null,
                    bytesOf(internalName));
            assertNotNull(out, internalName + " should be transformed");
            rewritten.put(internalName.replace('/', '.'), out);
        }

        Rewritten loader = new Rewritten(rewritten);
        clientClass = loader.loadClass(CLIENT.replace('/', '.'));
        client = clientClass.getDeclaredConstructor().newInstance();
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
        try (InputStream in = ProbeAsyncTransformTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(in, "Class resource not found for " + internalName);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    // ---------------- Test cases ----------------

    @Test
    void instrumentedBytecodePairsAsyncCallKeyedByReturnValue() throws Exception {
        Method send = clientClass.getMethod("send", String.class);
        Object token = send.invoke(client, "select 1");
        assertNotNull(token, "Caller must still receive the original return value");
        assertEquals(0, sink.events.size(), "No event should be emitted on async initiation");

        Thread.sleep(20);
        Method deliver = token.getClass().getMethod("deliver", Object.class);
        deliver.invoke(token, "ok");

        assertEquals(1, sink.events.size(), "Exactly one event should be recorded upon delivery");
        long[] event = sink.events.get(0);
        assertEquals(probeId, event[0]);
        assertEquals(EVENT_ASYNC, event[1]);
        assertEquals(sink.idOf("chat select 1"), (int) event[2],
                "Payload should match the string resolved at initiation time");
        assertTrue(event[4] >= 15_000_000L,
                "Duration should cover the full async wait, recorded "
                        + event[4] / 1_000_000 + " ms");
    }

    @Test
    void instrumentedBytecodeHandlesCompletionStageReturnKey() throws Exception {
        Method sendStage = clientClass.getMethod("sendStage", String.class);
        Object stage = sendStage.invoke(client, "select 2");
        assertTrue(stage instanceof CompletableFuture);
        assertEquals(0, sink.events.size());

        Thread.sleep(20);
        ((CompletableFuture<Object>) stage).complete("ok");

        assertEquals(1, sink.events.size());
        assertTrue(sink.events.get(0)[4] >= 15_000_000L,
                "Duration should cover the full async wait, recorded "
                        + sink.events.get(0)[4] / 1_000_000 + " ms");
    }

    @Test
    void instrumentedBytecodeStoresAndLooksUpTypedAttachment() throws Exception {
        Method open = clientClass.getMethod("open", String.class);
        Object executor = open.invoke(client, "text-embedding-3-small");
        assertNotNull(executor);
        assertEquals(0, sink.events.size(), "Creating the executor must not emit an event");

        Method execute = executor.getClass().getMethod("execute");
        assertEquals("text-embedding-3-small", execute.invoke(executor),
                "Original return value must pass through unchanged");

        assertEquals(1, sink.events.size());
        long[] event = sink.events.get(0);
        assertEquals(1, event[1],
                "Event type should be the attached value 1 rather than the placeholder -1");
        assertEquals(sink.idOf("embed text-embedding-3-small"), (int) event[2]);
    }

    @Test
    void unattachedExecutorRecordsNoEvent() throws Exception {
        Class<?> executorClass = client.getClass().getClassLoader()
                .loadClass(EXECUTOR.replace('/', '.'));
        Object executor = executorClass.getDeclaredConstructor(String.class)
                .newInstance("nobody-attached");
        // Direct constructor is not instrumented, so no typed payload attachment exists on executor.
        executorClass.getMethod("execute").invoke(executor);
        assertEquals(0, sink.events.size());
    }
}
