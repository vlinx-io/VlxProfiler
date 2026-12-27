package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies runtime hooks for streaming calls across stream open, incremental item callbacks, and
 * stream completion.
 *
 * <p>Covers five invariants:
 *
 * <ul>
 *   <li><b>Total duration spans from dispatch to stream completion</b> even when chunks arrive on
 *       another thread.</li>
 *   <li><b>Payload flows from the initiation scope to the dispatch bind point</b> via thread-local
 *       scope slots.</li>
 *   <li><b>Streams without an initiation scope or explicit event type are ignored</b> so shared
 *       HTTP client methods do not record unrelated streams.</li>
 *   <li><b>Item counts and time-to-first-item are tracked accurately.</b></li>
 *   <li><b>Error completion records a single event with {@link ProbeRuntime#FLAG_THREW}</b> even if
 *       followed by a subsequent close callback.</li>
 * </ul>
 */
class ProbeRuntimeStreamTest {

    private static final int PROBE_HTTP = 0;
    private static final int PROBE_AI = 1;

    private static final int EVENT_STREAM = 2;

    /** Captures events emitted to the runtime sink. */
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

    /** Stub probe that formats payloads as {@code "stream " + source}. */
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
            return source == null ? null : "stream " + source;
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

    /** Delivers chunks and stream completion sequentially on a separate callback thread. */
    private static void deliver(Object key, int items, long gapMillis, boolean fail)
            throws InterruptedException {
        Thread worker = new Thread(() -> {
            try {
                for (int i = 0; i < items; i++) {
                    Thread.sleep(gapMillis);
                    ProbeRuntime.onStreamItem(PROBE_AI, key);
                }
                Thread.sleep(gapMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ProbeRuntime.onStreamEnd(PROBE_AI, key, fail);
        });
        worker.start();
        worker.join();
    }

    @Test
    void payloadFlowsFromInitiationScopeToBindAndDurationCoversFullStream() throws Exception {
        Object listener = new Object();
        // Initiation scope carries the model name
        long scope = ProbeRuntime.onStreamScope(PROBE_AI, EVENT_STREAM, "gpt-4o-mini");
        assertTrue(scope != 0, "Outermost initiation scope must return non-zero token");
        // Bind point only has the listener; eventType -1 defers to the enclosing scope
        long token = ProbeRuntime.onAsyncBegin(PROBE_AI);
        ProbeRuntime.onStreamBind(listener, PROBE_AI, -1, null, token);
        ProbeRuntime.onStreamScopeExit(PROBE_AI, scope);
        assertEquals(0, sink.events.size(), "Stream dispatch itself must not emit an event");
        assertEquals(1, ProbeRuntime.streamOpened(PROBE_AI));
        assertEquals(1, ProbeRuntime.streamPending());

        deliver(listener, 3, 10, false);

        List<long[]> events = sink.of(PROBE_AI);
        assertEquals(1, events.size(), "One stream emits one event; individual chunks are not separate events");
        long[] event = events.get(0);
        assertEquals(EVENT_STREAM, event[1], "Event type should come from the initiation scope");
        assertEquals(sink.idOf("stream gpt-4o-mini"), (int) event[2],
                "Payload should come from the initiation scope rather than null at the bind point");
        assertTrue(event[4] >= 35_000_000L,
                "Duration should cover until stream completion, recorded " + event[4] / 1_000_000 + " ms");
        assertEquals(1, ProbeRuntime.streamClosed(PROBE_AI));
        assertEquals(0, ProbeRuntime.streamFailed(PROBE_AI));
        assertEquals(3, ProbeRuntime.streamItems(PROBE_AI));
        long firstItem = ProbeRuntime.streamFirstItemNanos(PROBE_AI);
        assertTrue(firstItem >= 8_000_000L && firstItem < event[4],
                "Time-to-first-item should fall between the first chunk delay and total stream duration, recorded "
                        + firstItem / 1_000_000 + " ms");
        assertEquals(0, ProbeRuntime.streamPending());
    }

    @Test
    void streamBindWithoutInitiationScopeOrExplicitEventTypeIsIgnored() {
        Object listener = new Object();
        long token = ProbeRuntime.onAsyncBegin(PROBE_AI);
        // No active initiation scope and negative eventType: stream belongs to an unrelated library
        ProbeRuntime.onStreamBind(listener, PROBE_AI, -1, null, token);
        ProbeRuntime.onStreamItem(PROBE_AI, listener);
        ProbeRuntime.onStreamEnd(PROBE_AI, listener, false);

        assertEquals(0, sink.events.size());
        assertEquals(0, ProbeRuntime.streamOpened(PROBE_AI));
        assertEquals(0, ProbeRuntime.streamItems(PROBE_AI));
    }

    @Test
    void streamBindWithExplicitEventTypeWorksWithoutInitiationScope() throws Exception {
        Object listener = new Object();
        long token = ProbeRuntime.onAsyncBegin(PROBE_AI);
        ProbeRuntime.onStreamBind(listener, PROBE_AI, EVENT_STREAM, "claude", token);
        deliver(listener, 1, 5, false);

        List<long[]> events = sink.of(PROBE_AI);
        assertEquals(1, events.size());
        assertEquals(sink.idOf("stream claude"), (int) events.get(0)[2]);
    }

    @Test
    void initiationScopeClearsSlotsOnExit() {
        long scope = ProbeRuntime.onStreamScope(PROBE_AI, EVENT_STREAM, "gpt-4o-mini");
        ProbeRuntime.onStreamScopeExit(PROBE_AI, scope);

        Object listener = new Object();
        long token = ProbeRuntime.onAsyncBegin(PROBE_AI);
        ProbeRuntime.onStreamBind(listener, PROBE_AI, -1, null, token);
        assertEquals(0, ProbeRuntime.streamOpened(PROBE_AI),
                "Subsequent stream binds after scope exit must not inherit stale payload");
    }

    @Test
    void reentrantInitiationScopePreservesOutermostPayload() {
        long outer = ProbeRuntime.onStreamScope(PROBE_AI, EVENT_STREAM, "outer");
        long inner = ProbeRuntime.onStreamScope(PROBE_AI, EVENT_STREAM, "inner");
        ProbeRuntime.onStreamScopeExit(PROBE_AI, inner);

        // Inner scope exited while outer scope remains active; outer payload must still apply
        Object listener = new Object();
        ProbeRuntime.onStreamBind(listener, PROBE_AI, -1, null, ProbeRuntime.onAsyncBegin(PROBE_AI));
        ProbeRuntime.onStreamEnd(PROBE_AI, listener, false);
        assertEquals(1, sink.events.size());
        assertEquals(sink.idOf("stream outer"), (int) sink.events.get(0)[2],
                "Inner reentrant scope must not overwrite outermost scope payload");

        ProbeRuntime.onStreamScopeExit(PROBE_AI, outer);
        Object another = new Object();
        ProbeRuntime.onStreamBind(another, PROBE_AI, -1, null, ProbeRuntime.onAsyncBegin(PROBE_AI));
        assertEquals(1, ProbeRuntime.streamOpened(PROBE_AI), "Scope slots clear only when outermost scope exits");
    }

    @Test
    void failedStreamRecordsSingleEventWithThrewFlag() throws Exception {
        Object listener = new Object();
        long scope = ProbeRuntime.onStreamScope(PROBE_AI, EVENT_STREAM, "gpt-4o-mini");
        ProbeRuntime.onStreamBind(listener, PROBE_AI, -1, null, ProbeRuntime.onAsyncBegin(PROBE_AI));
        ProbeRuntime.onStreamScopeExit(PROBE_AI, scope);

        deliver(listener, 0, 5, true);
        // Some HTTP clients invoke onClose after onError; must not emit a duplicate event
        ProbeRuntime.onStreamEnd(PROBE_AI, listener, false);

        List<long[]> events = sink.of(PROBE_AI);
        assertEquals(1, events.size(), "Failed stream must still emit one event");
        assertTrue((events.get(0)[1] & ProbeRuntime.FLAG_THREW) != 0, "Error flag bit must be set");
        assertEquals(EVENT_STREAM, events.get(0)[1] & 0xFF);
        assertEquals(1, ProbeRuntime.streamFailed(PROBE_AI));
        assertEquals(0, ProbeRuntime.streamClosed(PROBE_AI));
        assertEquals(0, ProbeRuntime.streamFirstItemNanos(PROBE_AI),
                "Streams receiving zero items must not add to time-to-first-item");
    }

    @Test
    void itemsArrivingAfterStreamEndAreIgnored() {
        Object listener = new Object();
        ProbeRuntime.onStreamBind(listener, PROBE_AI, EVENT_STREAM, "m",
                ProbeRuntime.onAsyncBegin(PROBE_AI));
        ProbeRuntime.onStreamEnd(PROBE_AI, listener, false);
        ProbeRuntime.onStreamItem(PROBE_AI, listener);
        assertEquals(0, ProbeRuntime.streamItems(PROBE_AI));
    }

    @Test
    void duplicateBindOnSameKeyCountsOnce() {
        Object listener = new Object();
        ProbeRuntime.onStreamBind(listener, PROBE_AI, EVENT_STREAM, "m",
                ProbeRuntime.onAsyncBegin(PROBE_AI));
        ProbeRuntime.onStreamBind(listener, PROBE_AI, EVENT_STREAM, "m",
                ProbeRuntime.onAsyncBegin(PROBE_AI));
        assertEquals(1, ProbeRuntime.streamOpened(PROBE_AI),
                "Duplicate bind on the same listener across client layers must count only once");
        ProbeRuntime.onStreamEnd(PROBE_AI, listener, false);
        assertEquals(1, sink.events.size());
    }

    @Test
    void enclosingSplitContextCapturedAtStreamDispatchTime() throws Exception {
        // Enter an HTTP split context before dispatching an LLM stream
        long http = ProbeRuntime.onEnter(PROBE_HTTP, 0, "/api/chat");
        Object listener = new Object();
        long scope = ProbeRuntime.onStreamScope(PROBE_AI, EVENT_STREAM, "gpt-4o-mini");
        ProbeRuntime.onStreamBind(listener, PROBE_AI, -1, null, ProbeRuntime.onAsyncBegin(PROBE_AI));
        ProbeRuntime.onStreamScopeExit(PROBE_AI, scope);
        ProbeRuntime.onExit(PROBE_HTTP, 0, http, false);

        // Stream finishes on an unrelated callback thread with no active split context
        deliver(listener, 1, 5, false);

        List<long[]> ai = sink.of(PROBE_AI);
        assertEquals(1, ai.size());
        assertTrue(ai.get(0)[3] != 0, "Stream event must retain the split context active at dispatch");
        assertEquals(0, sink.of(PROBE_HTTP).get(0)[3]);
    }

    @Test
    void nothingRecordedWhenRecordingDisabled() {
        ProbeRuntime.setRecording(false);
        Object listener = new Object();
        assertEquals(0, ProbeRuntime.onStreamScope(PROBE_AI, EVENT_STREAM, "m"));
        ProbeRuntime.onStreamBind(listener, PROBE_AI, EVENT_STREAM, "m", 1L);
        ProbeRuntime.onStreamItem(PROBE_AI, listener);
        ProbeRuntime.onStreamEnd(PROBE_AI, listener, false);
        assertEquals(0, sink.events.size());
        assertEquals(0, ProbeRuntime.streamOpened(PROBE_AI));
    }
}
