package io.vlinx.profiler.agent.async;

import io.vlinx.profiler.agent.trace.TraceContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link AsyncTaskTransformer} invokes {@code AsyncContext.finish} exactly
 * once per task execution across normal, throwing, and {@code try-finally} exit paths so
 * caller {@link TraceContext} spans are never over-popped.
 */
class AsyncTaskTransformerTest {

    @BeforeEach
    void setUp() {
        TraceContext.setEnabled(true);
        TraceContext.reset();
        TraceContext.setSink((hi, lo, span, parent, flags, kind, nameIdx, nanos, wait) -> { });
        AsyncContext.setMode(AsyncMode.TASK);
        AsyncContext.reset();
    }

    @AfterEach
    void tearDown() {
        AsyncContext.setMode(AsyncMode.OFF);
        TraceContext.setSink(null);
        TraceContext.setEnabled(false);
        TraceContext.reset();
    }

    @Test
    void finishesContextOnlyOnceWhenTaskThrows() throws Exception {
        Class<?> type = instrument("sample.AsyncTaskSamples$ThrowingTask");
        // Establish a caller span BEFORE constructing the task, since TASK mode captures
        // context at constructor exit.
        assertTrue(TraceContext.enterServer(null, 1));
        assertEquals(1, TraceContext.depth());
        Runnable task = newTask(type);

        assertThrows(IllegalStateException.class, task::run);

        assertEquals(1, TraceContext.depth(),
                "Caller span must remain on the stack after a throwing task exits; "
                        + "extra finish() calls would pop the caller's span");
        TraceContext.exit();
        assertEquals(0, TraceContext.depth());
    }

    @Test
    void finishesContextOnlyOnceWithTryFinally() throws Exception {
        // javac emits an explicit ATHROW for try-finally rethrows inside the protected range.
        Class<?> type = instrument("sample.AsyncTaskSamples$FinallyTask");
        assertTrue(TraceContext.enterServer(null, 1));
        Runnable task = newTask(type);
        assertThrows(IllegalStateException.class, task::run);
        assertEquals(1, TraceContext.depth());
        TraceContext.exit();
    }

    @Test
    void finishesContextOnlyOnceOnNormalCompletion() throws Exception {
        Class<?> type = instrument("sample.AsyncTaskSamples$PlainTask");
        assertTrue(TraceContext.enterServer(null, 1));
        Runnable task = newTask(type);
        task.run();
        assertEquals(1, TraceContext.depth());
        TraceContext.exit();
    }

    /** Instantiates a task while the caller's active context is on the stack. */
    private static Runnable newTask(Class<?> type) throws Exception {
        return (Runnable) type.getDeclaredConstructor().newInstance();
    }

    /** Transforms {@code className} and loads the rewritten bytes in a child-first class loader. */
    private Class<?> instrument(String className) throws Exception {
        String internal = className.replace('.', '/');
        byte[] original = readBytes(internal);
        byte[] rewritten = new AsyncTaskTransformer().transform(
                getClass().getClassLoader(), internal, null, null, original);
        assertNotNull(rewritten, className + " was not transformed");
        // Override loadClass for child-first loading of className so parent delegation does
        // not return the uninstrumented class from the test classpath.
        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve)
                    throws ClassNotFoundException {
                if (name.equals(className)) {
                    Class<?> already = findLoadedClass(name);
                    if (already == null) {
                        already = defineClass(name, rewritten, 0, rewritten.length);
                    }
                    if (resolve) {
                        resolveClass(already);
                    }
                    return already;
                }
                return super.loadClass(name, resolve);
            }
        };
        Class<?> loaded = Class.forName(className, true, loader);
        assertSame(loader, loaded.getClassLoader(),
                "Loaded uninstrumented class instead of transformed bytecode");
        return loaded;
    }

    private static byte[] readBytes(String internalName) throws IOException {
        try (InputStream in = AsyncTaskTransformerTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(in, "Bytecode resource not found for " + internalName);
            return in.readAllBytes();
        }
    }

}
