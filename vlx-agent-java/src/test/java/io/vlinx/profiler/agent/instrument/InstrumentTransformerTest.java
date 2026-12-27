package io.vlinx.profiler.agent.instrument;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import sample.InstrumentSample;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link InstrumentTransformer} produces valid bytecode accepted by the JVM class
 * file verifier and records exact invocation counts across normal methods, constructors, and
 * exception paths.
 */
class InstrumentTransformerTest {

    private static final ClassLoader APP_LOADER =
            InstrumentTransformerTest.class.getClassLoader();

    /** Stub {@link InstrumentTransformer.MethodIds} counter used when no native agent is loaded. */
    private static final class Counter implements InstrumentTransformer.MethodIds {
        private final AtomicInteger next = new AtomicInteger();

        @Override
        public int idOf(String dottedClassName, String methodName, String descriptor) {
            return next.getAndIncrement();
        }
    }

    @BeforeEach
    void setUp() {
        InstrumentRuntime.clearAll();
        InstrumentRuntime.setRecording(true);
    }

    @AfterEach
    void tearDown() {
        InstrumentRuntime.setRecording(false);
        InstrumentRuntime.clearAll();
    }

    private static byte[] bytesOf(Class<?> type) throws IOException {
        String path = type.getName().replace('.', '/') + ".class";
        try (InputStream in = APP_LOADER.getResourceAsStream(path)) {
            assertNotNull(in, "Could not read " + path);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /** Transforms {@code type} and defines the resulting bytes as a live class to trigger verification. */
    private static Class<?> transformAndLoad(Class<?> type, InstrumentFilter filter)
            throws Exception {
        InstrumentTransformer transformer =
                new InstrumentTransformer(filter, 1000, new Counter());
        String internal = type.getName().replace('.', '/');
        byte[] transformed = transformer.transform(APP_LOADER, internal, null, null, bytesOf(type));
        assertNotNull(transformed, "Expected target class to be instrumented");
        assertEquals(1, transformer.instrumentedClasses());
        return new SingleClassLoader(APP_LOADER, type.getName(), transformed).loadTarget();
    }

    /** Defines the transformed bytecode in an isolated child loader alongside the original class. */
    private static final class SingleClassLoader extends ClassLoader {
        private final String name;
        private final byte[] bytes;

        SingleClassLoader(ClassLoader parent, String name, byte[] bytes) {
            super(parent);
            this.name = name;
            this.bytes = bytes;
        }

        Class<?> loadTarget() {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    @Test
    void plainMethodInvocationsAreCountedExactly() throws Exception {
        Class<?> loaded = transformAndLoad(InstrumentSample.class,
                InstrumentFilter.parse("profiled:" + InstrumentSample.class.getName()));
        Object sample = loaded.getConstructor(int.class).newInstance(10);
        java.lang.reflect.Method plain = loaded.getMethod("plain", int.class);
        for (int i = 0; i < 100; i++) {
            assertEquals(10 + i, plain.invoke(sample, i));
        }
        // 1 constructor call + 100 plain() calls.
        assertEquals(101, InstrumentRuntime.invocationCount());
    }

    @Test
    void instrumentedConstructorPassesBytecodeVerification() throws Exception {
        Class<?> loaded = transformAndLoad(InstrumentSample.class,
                InstrumentFilter.parse("profiled:" + InstrumentSample.class.getName()));
        // Instantiation triggers bytecode verification; covering instructions before super()
        // with an exception handler would throw VerifyError here.
        Object sample = loaded.getConstructor(int.class).newInstance(1);
        assertNotNull(sample);
        assertEquals(1, InstrumentRuntime.invocationCount());
    }

    @Test
    void nestedCallsFormTwoLevelsInCallTree() throws Exception {
        Class<?> loaded = transformAndLoad(InstrumentSample.class,
                InstrumentFilter.parse("profiled:" + InstrumentSample.class.getName()));
        Object sample = loaded.getConstructor(int.class).newInstance(0);
        loaded.getMethod("callsOther", int.class).invoke(sample, 5);
        // 1 constructor + 1 callsOther + 2 nested plain calls.
        assertEquals(4, InstrumentRuntime.invocationCount());
        // Nodes: constructor, callsOther, and plain under callsOther.
        assertEquals(3, InstrumentRuntime.nodeCount());
    }

    @Test
    void throwingMethodCountsOnceAndPropagatesOriginalException() throws Exception {
        Class<?> loaded = transformAndLoad(InstrumentSample.class,
                InstrumentFilter.parse("profiled:" + InstrumentSample.class.getName()));
        Object sample = loaded.getConstructor(int.class).newInstance(0);
        java.lang.reflect.Method throwsUp = loaded.getMethod("throwsUp");
        java.lang.reflect.InvocationTargetException wrapped = assertThrows(
                java.lang.reflect.InvocationTargetException.class,
                () -> throwsUp.invoke(sample));
        assertTrue(wrapped.getCause() instanceof IllegalStateException,
                "Instrumentation must preserve the thrown exception");
        // 1 constructor + 1 throwsUp; must not double-count at both ATHROW and catch-all handler.
        assertEquals(2, InstrumentRuntime.invocationCount());
    }

    @Test
    void methodInternalCatchBlockStillHandlesExceptionsBeforeFallbackHandler() throws Exception {
        Class<?> loaded = transformAndLoad(InstrumentSample.class,
                InstrumentFilter.parse("profiled:" + InstrumentSample.class.getName()));
        Object sample = loaded.getConstructor(int.class).newInstance(0);
        // The fallback handler must be registered after user try/catch blocks in the exception table.
        assertEquals(-1, loaded.getMethod("catchesItself").invoke(sample));
    }

    @Test
    void compactClassCreatesNodesOnlyAtEntryAndFoldsNestedCalls() throws Exception {
        Class<?> loaded = transformAndLoad(InstrumentSample.class,
                InstrumentFilter.parse("compact:" + InstrumentSample.class.getName()));
        Object sample = loaded.getConstructor(int.class).newInstance(0);
        loaded.getMethod("callsOther", int.class).invoke(sample, 5);

        // Constructor and reflective callsOther are both compact entries; the two nested plain
        // calls inside callsOther fold into callsOther.
        assertEquals(2, InstrumentRuntime.nodeCount());
        assertEquals(2, InstrumentRuntime.invocationCount());
        assertEquals(2, InstrumentRuntime.compactFoldedCount());
    }

    @Test
    void compactClassesAreTrackedSeparatelyFromProfiledClasses() throws Exception {
        InstrumentTransformer transformer = new InstrumentTransformer(
                InstrumentFilter.parse("compact:" + InstrumentSample.class.getName()),
                1000, new Counter());
        assertNotNull(transformer.transform(APP_LOADER,
                InstrumentSample.class.getName().replace('.', '/'), null, null,
                bytesOf(InstrumentSample.class)));
        assertEquals(1, transformer.instrumentedClasses());
        assertEquals(1, transformer.compactClasses());
    }

    @Test
    void classesExcludedByFilterAreNotInstrumented() throws Exception {
        InstrumentTransformer transformer = new InstrumentTransformer(
                InstrumentFilter.parse("profiled:com.nothing"), 1000, new Counter());
        assertNull(transformer.transform(APP_LOADER,
                InstrumentSample.class.getName().replace('.', '/'), null, null, bytesOf(InstrumentSample.class)));
        assertEquals(0, transformer.instrumentedClasses());
    }

    @Test
    void classesLoadedByBootstrapLoaderAreNeverInstrumented() throws Exception {
        // Null loader denotes the bootstrap class loader, which cannot resolve InstrumentRuntime.
        InstrumentTransformer transformer = new InstrumentTransformer(
                InstrumentFilter.parse("profiled:" + InstrumentSample.class.getName()), 1000, new Counter());
        assertNull(transformer.transform(null,
                InstrumentSample.class.getName().replace('.', '/'), null, null, bytesOf(InstrumentSample.class)));
        assertEquals(0, transformer.instrumentedClasses());
    }

    @Test
    void stopsAndCountsSkippedClassesOnceMaxClassCapIsReached() throws Exception {
        InstrumentTransformer transformer = new InstrumentTransformer(
                InstrumentFilter.parse("profiled:" + InstrumentSample.class.getName()), 1, new Counter());
        String internal = InstrumentSample.class.getName().replace('.', '/');
        byte[] bytes = bytesOf(InstrumentSample.class);
        assertNotNull(transformer.transform(APP_LOADER, internal, null, null, bytes));
        assertNull(transformer.transform(APP_LOADER, internal, null, null, bytes));
        assertEquals(1, transformer.instrumentedClasses());
        assertEquals(1, transformer.skippedByCap());
    }
}
