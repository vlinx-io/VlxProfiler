package io.vlinx.profiler.agent.async;

import io.vlinx.profiler.agent.probe.ProbeRuntime;
import io.vlinx.profiler.agent.trace.TraceContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Verifies that wrapped tasks restore context on worker threads and always restore the
 * worker's prior context upon completion so pooled threads are never contaminated.
 */
class AsyncContextTest {

    @BeforeEach
    void setUp() {
        AsyncContext.setMode(AsyncMode.CALLSITE);
        AsyncContext.reset();
        ProbeRuntime.restoreSplit(0);
        TraceContext.setEnabled(false);
    }

    @AfterEach
    void tearDown() {
        AsyncContext.setMode(AsyncMode.OFF);
        ProbeRuntime.restoreSplit(0);
    }

    @Test
    void returnsOriginalTaskWithoutWrappingWhenOff() {
        AsyncContext.setMode(AsyncMode.OFF);
        ProbeRuntime.restoreSplit(42);
        Runnable task = () -> { };
        assertSame(task, AsyncContext.wrapRunnable(task));
        assertEquals(0, AsyncContext.wrappedCount());
    }

    @Test
    void returnsOriginalTaskWhenOutsideRequestContext() {
        // Background tasks submitted outside any active request should avoid wrapper allocations.
        ProbeRuntime.restoreSplit(0);
        Runnable task = () -> { };
        assertSame(task, AsyncContext.wrapRunnable(task));
        assertEquals(0, AsyncContext.carriedCount());
    }

    @Test
    void carriesAndRestoresContextAcrossThreads() throws Exception {
        ProbeRuntime.restoreSplit(77);
        AtomicInteger seen = new AtomicInteger(-1);
        Runnable wrapped = AsyncContext.wrapRunnable(() -> seen.set(ProbeRuntime.captureSplit()));
        assertNotSame(seen, wrapped);

        // Execute on a separate thread simulating a worker pool
        ProbeRuntime.restoreSplit(0);
        Thread other = new Thread(wrapped);
        other.start();
        other.join();

        assertEquals(77, seen.get());
        assertEquals(1, AsyncContext.carriedCount());
    }

    @Test
    void restoresPreviousThreadContextAfterCompletion() throws Exception {
        ProbeRuntime.restoreSplit(11);
        Runnable wrapped = AsyncContext.wrapRunnable(() -> { });

        int[] after = new int[1];
        Thread worker = new Thread(() -> {
            // Simulate a worker thread already executing under another request context
            ProbeRuntime.restoreSplit(99);
            wrapped.run();
            after[0] = ProbeRuntime.captureSplit();
        });
        worker.start();
        worker.join();

        assertEquals(99, after[0], "Prior thread context must be restored after task completion "
                + "so subsequent tasks on a pooled thread are not misattributed");
    }

    @Test
    void restoresPreviousThreadContextWhenTaskThrows() throws Exception {
        ProbeRuntime.restoreSplit(11);
        Runnable wrapped = AsyncContext.wrapRunnable(() -> {
            throw new IllegalStateException("task failed");
        });

        int[] after = new int[1];
        Thread worker = new Thread(() -> {
            ProbeRuntime.restoreSplit(99);
            try {
                wrapped.run();
            } catch (IllegalStateException expected) {
                // Application exceptions must propagate without leaving stale context behind
            }
            after[0] = ProbeRuntime.captureSplit();
        });
        worker.start();
        worker.join();

        assertEquals(99, after[0]);
    }

    @Test
    void propagatesTaskExceptionUnchanged() {
        ProbeRuntime.restoreSplit(5);
        Runnable wrapped = AsyncContext.wrapRunnable(() -> {
            throw new IllegalStateException("propagated as-is");
        });
        IllegalStateException thrown = assertThrows(IllegalStateException.class, wrapped::run);
        assertEquals("propagated as-is", thrown.getMessage());
    }

    @Test
    void preservesCallableAndSupplierReturnValues() throws Exception {
        ProbeRuntime.restoreSplit(5);
        Callable<String> callable = AsyncContext.wrapCallable(() -> "result")
                .getClass() == null ? null : castCallable(AsyncContext.wrapCallable(() -> "result"));
        assertEquals("result", callable.call());

        Supplier<String> supplier = castSupplier(AsyncContext.wrapSupplier(() -> "another result"));
        assertEquals("another result", supplier.get());
    }

    @SuppressWarnings("unchecked")
    private static Callable<String> castCallable(Callable<?> value) {
        return (Callable<String>) value;
    }

    @SuppressWarnings("unchecked")
    private static Supplier<String> castSupplier(Supplier<?> value) {
        return (Supplier<String>) value;
    }

    @Test
    void wrappedExecutorPropagatesContextToDispatchedTasks() throws Exception {
        ProbeRuntime.restoreSplit(31);
        Executor direct = Runnable::run;
        Executor wrapped = AsyncContext.wrapExecutor(direct);
        assertNotSame(direct, wrapped);

        ProbeRuntime.restoreSplit(0);
        AtomicInteger seen = new AtomicInteger(-1);
        wrapped.execute(() -> seen.set(ProbeRuntime.captureSplit()));
        assertEquals(31, seen.get());
        // Current thread context must be restored after dispatch returns
        assertEquals(0, ProbeRuntime.captureSplit());
    }

    @Test
    void skipsThreadPoolInternalRunnables() {
        // Internal java.util.concurrent Runnables (such as FutureTask or ThreadPoolExecutor$Worker)
        // must not be wrapped when lazily spawned inside a request.
        ProbeRuntime.restoreSplit(7);
        Runnable plumbing = new java.util.concurrent.FutureTask<>(() -> null);
        assertSame(plumbing, AsyncContext.wrapRunnable(plumbing));
    }

    @Test
    void doesNotDoubleWrapAlreadyWrappedTask() {
        ProbeRuntime.restoreSplit(7);
        Runnable once = AsyncContext.wrapRunnable(() -> { });
        assertSame(once, AsyncContext.wrapRunnable(once));
    }

    @Test
    void doesNotTreatSchedulerIdleGapAsWaitWithoutSuspension() throws Exception {
        // Two ordinary dispatched blocks on the same thread and span do not imply a continuation
        // suspension and must not synthesize wait time.
        TraceContext.setEnabled(true);
        TraceContext.reset();
        try {
            ProbeRuntime.restoreSplit(0);
            Runnable first = AsyncContext.wrapCoroutineTask(() -> { });
            Runnable second = AsyncContext.wrapCoroutineTask(() -> { });

            long[] waited = new long[1];
            Thread worker = new Thread(() -> {
                TraceContext.enterServer(null, 0);
                first.run();
                sleepQuietly(30);
                second.run();
                waited[0] = TraceContext.currentWaitNanos();
                TraceContext.exit();
            });
            worker.start();
            worker.join();

            assertEquals(0L, waited[0], "Thread scheduling gap must not substitute for actual continuation suspension");
            assertEquals(0, AsyncContext.coroutineWaitCount());
        } finally {
            TraceContext.setEnabled(false);
        }
    }

    @Test
    void doesNotAttributeIdleGapAcrossDifferentSpans() throws Exception {
        // Scheduling gaps between distinct spans must not be attributed as wait time to either span.
        TraceContext.setEnabled(true);
        TraceContext.reset();
        try {
            Runnable first = AsyncContext.wrapCoroutineTask(() -> { });
            Runnable second = AsyncContext.wrapCoroutineTask(() -> { });
            Thread worker = new Thread(() -> {
                TraceContext.enterServer(null, 0);
                first.run();
                TraceContext.exit();
                sleepQuietly(30);
                TraceContext.enterServer(null, 0);
                second.run();
                TraceContext.exit();
            });
            worker.start();
            worker.join();
            assertEquals(0, AsyncContext.coroutineWaitCount());
        } finally {
            TraceContext.setEnabled(false);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void returnsNullWhenWrappingNull() {
        ProbeRuntime.restoreSplit(3);
        org.junit.jupiter.api.Assertions.assertNull(AsyncContext.wrapRunnable(null));
        org.junit.jupiter.api.Assertions.assertNull(AsyncContext.wrapCallable(null));
        org.junit.jupiter.api.Assertions.assertNull(AsyncContext.wrapSupplier(null));
        org.junit.jupiter.api.Assertions.assertNull(AsyncContext.wrapExecutor(null));
    }
}
