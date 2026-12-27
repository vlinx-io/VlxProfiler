package io.vlinx.profiler.agent.trace;

import io.vlinx.profiler.protocol.VlxFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Verifies observable cross-thread wait settlement behavior without rewriting bytecode or faking wait state. */
class TraceContextWaitSettlementTest {
    private static final class Event {
        final int flags;
        final long wall, wait;
        Event(int flags, long wall, long wait) { this.flags = flags; this.wall = wall; this.wait = wait; }
    }
    private final AtomicReference<Event> event = new AtomicReference<>();
    private final AtomicInteger records = new AtomicInteger();

    @BeforeEach void prepare() {
        TraceContext.reset(); TraceContext.setEnabled(true);
        TraceContext.setSink((a,b,c,d,flags,f,g,wall,wait) -> {
            event.set(new Event(flags, wall, wait)); records.incrementAndGet();
        });
    }
    @AfterEach void cleanup() {
        TraceContext.reset(); TraceContext.setEnabled(false); TraceContext.setSink(null);
    }

    @Test void zeroOrNonPositiveWaitDoesNotSetWaitMeasuredFlag() {
        assertTrue(TraceContext.enterServer(null, 0));
        TraceContext.noteWait(0); TraceContext.noteWait(-1);
        TraceContext.currentWaitState().interval(10, 10);
        TraceContext.currentWaitState().interval(10, 9);
        TraceContext.exit();
        assertEquals(0, event.get().wait);
        assertEquals(0, event.get().flags & 0x300);
    }

    @Test void waitUpdateLockDoesNotBlockRegularSpanExit() throws Exception {
        verifyBlockedWriter(false);
    }
    @Test void waitUpdateLockDoesNotBlockDetachedSpanFinish() throws Exception {
        verifyBlockedWriter(true);
    }

    private void verifyBlockedWriter(boolean detached) throws Exception {
        TraceContext.DetachedSpan span = detached ? TraceContext.beginDetachedServer(null, 0) : null;
        Object scope = detached ? TraceContext.adoptDetached(span) : null;
        if (!detached) { assertTrue(TraceContext.enterServer(null, 0)); }
        TraceContext.noteWait(1000);
        TraceContext.WaitState state = TraceContext.currentWaitState();
        if (detached) { TraceContext.leaveDetached(scope); }
        CountDownLatch locked = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread holder = new Thread(() -> {
            synchronized (state) {
                locked.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS), "close blocked behind update monitor"); }
                catch (Throwable t) { failure.set(t); }
            }
        });
        holder.start(); assertTrue(locked.await(5, TimeUnit.SECONDS));
        CountDownLatch started = new CountDownLatch(1);
        Thread worker = new Thread(() -> { started.countDown(); state.interval(1, 100001); });
        try {
            worker.start(); assertTrue(started.await(5, TimeUnit.SECONDS));
            if (detached) { TraceContext.finishDetached(span); }
            else { TraceContext.exit(); }
            assertEquals(1000, state.total());
        } finally { release.countDown(); holder.join(5000); worker.join(5000); }
        assertFalse(holder.isAlive());
        assertFalse(worker.isAlive());
        if (failure.get() != null) { throw new AssertionError(failure.get()); }
        assertEquals(1, records.get());
        assertEquals(1000, state.total());
        assertFalse(state.incomplete());
        assertEquals(0, state.interval(1, 100001));
        assertEquals(1000, state.total());
        assertEquals(0x100, event.get().flags & 0x300);
    }

    @Test void concurrentWaitUpdatesOnRegularSpanExitRemainConsistent() throws Exception {
        verifyRace(false);
    }
    @Test void concurrentWaitUpdatesOnDetachedSpanFinishRemainConsistent() throws Exception {
        verifyRace(true);
    }

    private void verifyRace(boolean detached) throws Exception {
        Phaser phases = new Phaser(2);
        AtomicReference<TraceContext.WaitState> state = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                while (!phases.isTerminated()) {
                    advance(phases);
                    if (phases.isTerminated()) { break; }
                    long end = System.nanoTime();
                    state.get().interval(end - 1, end);
                    advance(phases);
                }
            } catch (Throwable t) { failure.set(t); phases.forceTermination(); }
        }, "settlement-unit-updater");
        worker.start();
        try {
            for (int i = 0; i < 2000; i++) {
                TraceContext.DetachedSpan span = detached ? TraceContext.beginDetachedServer(null, 0) : null;
                Object scope = detached ? TraceContext.adoptDetached(span) : null;
                if (!detached) { assertTrue(TraceContext.enterServer(null, 0)); }
                state.set(TraceContext.currentWaitState());
                if (detached) { TraceContext.leaveDetached(scope); }
                advance(phases);
                for (int j = 0; j < (i & 127); j++) { Thread.onSpinWait(); }
                if (detached) { TraceContext.finishDetached(span); TraceContext.finishDetached(span); }
                else { TraceContext.exit(); }
                long frozen = state.get().total();
                boolean incomplete = state.get().incomplete();
                advance(phases);
                if (failure.get() != null) { throw new AssertionError(failure.get()); }
                assertEquals(frozen, state.get().total(), "late update after close");
                assertEquals(incomplete, state.get().incomplete(), "late completeness after close");
                Event actual = event.get();
                assertEquals(Math.min(actual.wall, frozen), actual.wait);
                if ((actual.flags & VlxFormat.TRACE_FLAG_WAIT_MEASURED) != 0
                        && (actual.flags & VlxFormat.TRACE_FLAG_WAIT_INCOMPLETE) == 0) {
                    assertTrue(actual.wait > 0, "mixed measured/zero observation");
                }
                assertEquals(i + 1, records.get());
                assertEquals(0, TraceContext.depth());
            }
        } finally {
            phases.forceTermination(); worker.interrupt(); worker.join(5000);
            assertFalse(worker.isAlive());
        }
    }

    @Test void concurrentFinishDetachedRecordsSpanAtMostOnce() throws Exception {
        TraceContext.DetachedSpan span = TraceContext.beginDetachedServer(null, 0);
        Thread[] workers = new Thread[8];
        CountDownLatch ready = new CountDownLatch(8), start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < workers.length; i++) {
            workers[i] = new Thread(() -> {
                try { ready.countDown(); assertTrue(start.await(5, TimeUnit.SECONDS)); TraceContext.finishDetached(span); }
                catch (Throwable t) { failure.set(t); }
            }); workers[i].start();
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS)); start.countDown();
        for (Thread worker : workers) { worker.join(5000); assertFalse(worker.isAlive()); }
        if (failure.get() != null) { throw new AssertionError(failure.get()); }
        assertEquals(1, records.get());
    }

    private static void advance(Phaser phases) throws Exception {
        phases.awaitAdvanceInterruptibly(phases.arrive(), 5, TimeUnit.SECONDS);
    }
}
