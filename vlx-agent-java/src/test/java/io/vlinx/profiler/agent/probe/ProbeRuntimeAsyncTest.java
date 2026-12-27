package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies cross-thread pairing of asynchronous probe calls where dispatch happens on one thread
 * and completion arrives on another.
 *
 * <p>Covers three core invariants:
 *
 * <ul>
 *   <li><b>Duration spans the full wait</b> rather than just the sub-microsecond dispatch call.</li>
 *   <li><b>Synchronous wrappers are not double-counted</b> when a driver implements sync calls on
 *       top of its async pipeline.</li>
 *   <li><b>Enclosing split context is captured at dispatch time</b> so completion on an unrelated
 *       callback thread still attributes the call to the originating endpoint.</li>
 * </ul>
 */
class ProbeRuntimeAsyncTest {

    private static final int PROBE_HTTP = 0;
    private static final int PROBE_CASSANDRA = 1;

    private static final int EVENT_SYNC = 0;
    private static final int EVENT_ASYNC = 2;

    /** Captures events emitted to the runtime sink for test assertions. */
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

        synchronized List<long[]> of(int probeId) {
            List<long[]> out = new ArrayList<>();
            for (long[] e : events) {
                if (e[0] == probeId) {
                    out.add(e);
                }
            }
            return out;
        }
    }

    /** Stub probe that resolves payloads via {@link String#valueOf(Object)}. */
    private static final class FakeProbe implements Probe {
        @Override
        public String name() {
            return "fake";
        }

        @Override
        public String displayName() {
            return "Fake";
        }

        @Override
        public boolean matchesClass(String internalClassName) {
            return false;
        }

        @Override
        public InterceptPlan planFor(String internalClassName, String methodName,
                                     String descriptor, int access) {
            return null;
        }

        @Override
        public String resolvePayload(int eventType, Object source) {
            return source == null ? null : String.valueOf(source);
        }
    }

    private RecordingSink sink;

    @BeforeEach
    void setUp() {
        sink = new RecordingSink();
        ProbePayloadCache.reset();
        ProbePayloadCache.setInterner(sink.interner());
        ProbeRuntime.reset();
        ProbeRuntime.setSink(sink);
        ProbeRuntime.setPayloadKinds(new int[]{ProbePayloadCache.KIND_URL,
                ProbePayloadCache.KIND_RAW});
        ProbeRuntime.setSplitProbes(new boolean[]{true, false});
        ProbeRuntime.setPayloadResolvers(new Probe[]{new FakeProbe(), new FakeProbe()});
        ProbeRuntime.setRecording(true);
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

    @Test
    void durationCoversFullRoundTripNotJustDispatch() throws Exception {
        Object key = new Object();
        long token = ProbeRuntime.onAsyncBegin(PROBE_CASSANDRA);
        ProbeRuntime.onAsyncBind(key, PROBE_CASSANDRA, EVENT_ASYNC, "select 1", token);

        // Complete after a delay on a different thread to simulate a real network round trip
        Thread worker = new Thread(() -> {
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ProbeRuntime.onAsyncEnd(PROBE_CASSANDRA, key);
        });
        worker.start();
        worker.join();

        List<long[]> events = sink.of(PROBE_CASSANDRA);
        assertEquals(1, events.size(), "Expected one event for one async request");
        assertEquals(EVENT_ASYNC, events.get(0)[1], "Expected async event type");
        assertTrue(events.get(0)[4] >= 25_000_000L,
                "Duration should cover the full wait, recorded " + events.get(0)[4] / 1_000_000
                        + " ms (microsecond values indicate dispatch-only timing)");
        assertEquals(1, ProbeRuntime.asyncIssued(PROBE_CASSANDRA));
        assertEquals(1, ProbeRuntime.asyncPaired(PROBE_CASSANDRA));
        assertEquals(0, ProbeRuntime.asyncPending());
    }

    @Test
    void completionStageKeyPairsViaCallbackWithoutPendingTable() throws Exception {
        CompletableFuture<String> future = new CompletableFuture<>();
        long token = ProbeRuntime.onAsyncBegin(PROBE_CASSANDRA);
        ProbeRuntime.onAsyncBind(future, PROBE_CASSANDRA, EVENT_ASYNC, "select 2", token);
        // CompletionStage attaches a whenComplete callback directly without touching the pending table
        assertEquals(0, ProbeRuntime.asyncPending());

        CountDownLatch done = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            future.complete("ok");
            done.countDown();
        });
        worker.start();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        worker.join();

        List<long[]> events = sink.of(PROBE_CASSANDRA);
        assertEquals(1, events.size());
        assertTrue(events.get(0)[4] >= 25_000_000L,
                "Duration should cover the full wait, recorded " + events.get(0)[4] / 1_000_000 + " ms");
        // Application receives the original future value unchanged
        assertEquals("ok", future.get());
    }

    @Test
    void asyncFailureRecordsEventWithThrewFlag() throws Exception {
        CompletableFuture<String> future = new CompletableFuture<>();
        long token = ProbeRuntime.onAsyncBegin(PROBE_CASSANDRA);
        ProbeRuntime.onAsyncBind(future, PROBE_CASSANDRA, EVENT_ASYNC, "select 3", token);
        future.completeExceptionally(new IllegalStateException("connection refused"));

        List<long[]> events = sink.of(PROBE_CASSANDRA);
        assertEquals(1, events.size(), "Failed async requests must still be recorded");
        assertTrue((events.get(0)[1] & ProbeRuntime.FLAG_THREW) != 0,
                "Exception flag bit must be set");
    }

    @Test
    void innerAsyncDispatchInsideSyncCallIsNotDoubleCounted() {
        // When a driver's synchronous execute() delegates internally to executeAsync() + get(),
        // recording both layers would double-count every synchronous query.
        long outer = ProbeRuntime.onEnter(PROBE_CASSANDRA, EVENT_SYNC, "select 4");
        Object key = new Object();
        long token = ProbeRuntime.onAsyncBegin(PROBE_CASSANDRA);
        ProbeRuntime.onAsyncBind(key, PROBE_CASSANDRA, EVENT_ASYNC, "select 4", token);
        ProbeRuntime.onAsyncEnd(PROBE_CASSANDRA, key);
        ProbeRuntime.onExit(PROBE_CASSANDRA, EVENT_SYNC, outer, false);

        assertEquals(1, sink.of(PROBE_CASSANDRA).size(), "Synchronous call must emit only one event");
        assertEquals(EVENT_SYNC, sink.of(PROBE_CASSANDRA).get(0)[1]);
        assertEquals(0, ProbeRuntime.asyncIssued(PROBE_CASSANDRA), "Inner async dispatch must be suppressed");
    }

    @Test
    void splitContextIsCapturedAtDispatchTimeAcrossThreads() throws Exception {
        // Split context is thread-local, so the completion callback thread has none; it must be
        // captured when the async call is dispatched.
        long http = ProbeRuntime.onEnter(PROBE_HTTP, 0, "GET /orders/123");
        int split = ProbeRuntime.captureSplit();
        assertTrue(split != 0, "Expected non-zero active split context");

        Object key = new Object();
        long token = ProbeRuntime.onAsyncBegin(PROBE_CASSANDRA);
        ProbeRuntime.onAsyncBind(key, PROBE_CASSANDRA, EVENT_ASYNC, "select 5", token);
        ProbeRuntime.onExit(PROBE_HTTP, 0, http, false);

        // Complete on a fresh thread that never entered any split context
        Thread worker = new Thread(() -> ProbeRuntime.onAsyncEnd(PROBE_CASSANDRA, key));
        worker.start();
        worker.join();

        List<long[]> events = sink.of(PROBE_CASSANDRA);
        assertEquals(1, events.size());
        assertEquals(split, (int) events.get(0)[3],
                "Async event must retain the split context active when it was dispatched");
    }

    @Test
    void unansweredAsyncRequestRemainsCountedAsPending() {
        Object key = new Object();
        long token = ProbeRuntime.onAsyncBegin(PROBE_CASSANDRA);
        ProbeRuntime.onAsyncBind(key, PROBE_CASSANDRA, EVENT_ASYNC, "select 6", token);

        assertEquals(0, sink.of(PROBE_CASSANDRA).size(), "No event should be emitted before completion");
        assertEquals(1, ProbeRuntime.asyncIssued(PROBE_CASSANDRA));
        assertEquals(0, ProbeRuntime.asyncPaired(PROBE_CASSANDRA));
        assertEquals(1, ProbeRuntime.asyncPending(),
                "Issued vs. paired/pending counts must distinguish unanswered calls");
    }

    @Test
    void unknownAsyncCompletionIsIgnored() {
        // Completion hooks invoked for untracked keys (e.g. probe attached mid-flight or suppressed
        // under an outer sync call) must be a clean no-op.
        ProbeRuntime.onAsyncEnd(PROBE_CASSANDRA, new Object());
        assertEquals(0, sink.of(PROBE_CASSANDRA).size());
    }

    @Test
    void nothingRecordedWhenRecordingDisabled() {
        ProbeRuntime.setRecording(false);
        Object key = new Object();
        long token = ProbeRuntime.onAsyncBegin(PROBE_CASSANDRA);
        assertEquals(0, token);
        ProbeRuntime.onAsyncBind(key, PROBE_CASSANDRA, EVENT_ASYNC, "select 7", token);
        ProbeRuntime.onAsyncEnd(PROBE_CASSANDRA, key);
        assertEquals(0, sink.of(PROBE_CASSANDRA).size());
        assertEquals(0, ProbeRuntime.asyncPending());
    }

    @Test
    void dynamicEventTypeAttachedAndRestoredWithPayload() {
        // Used when distinct logical operations (e.g. chat completion vs. embedding) share a single
        // parameterless execute() method.
        Object executor = new Object();
        ProbeRuntime.onAttachPayloadTyped(PROBE_CASSANDRA, 1, executor, "embed m");
        long token = ProbeRuntime.onEnterAttachedTyped(PROBE_CASSANDRA, -1, executor);
        assertTrue(token != 0);
        ProbeRuntime.onExit(PROBE_CASSANDRA, -1, token, false);

        List<long[]> events = sink.of(PROBE_CASSANDRA);
        assertEquals(1, events.size());
        assertEquals(1, events.get(0)[1], "Event type should match attached type 1 rather than placeholder -1");
    }

    @Test
    void receiverWithoutAttachedTypedPayloadIsIgnored() {
        // Unattached receivers on shared execute() methods (e.g. moderation or image generation)
        // must be skipped rather than recorded as empty-payload events.
        long token = ProbeRuntime.onEnterAttachedTyped(PROBE_CASSANDRA, -1, new Object());
        assertEquals(0, token);
        ProbeRuntime.onExit(PROBE_CASSANDRA, -1, token, false);
        assertEquals(0, sink.of(PROBE_CASSANDRA).size());
    }
}
