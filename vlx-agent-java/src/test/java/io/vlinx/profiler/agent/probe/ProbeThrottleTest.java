package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies per-probe event throttling so a runaway probe cannot bloat the snapshot or starve other
 * probes, while explicitly counting every dropped event.
 */
class ProbeThrottleTest {

    private static final int PROBE_A = 0;
    private static final int PROBE_B = 1;

    private AtomicInteger recorded;

    @BeforeEach
    void setUp() {
        recorded = new AtomicInteger();
        ProbePayloadCache.reset();
        ProbePayloadCache.setInterner(new ProbePayloadCache.Interner() {
            @Override
            public int intern(String template) {
                return 1;
            }

            @Override
            public void noteSample(int templateId, String rawExample) {
            }
        });
        ProbeRuntime.reset();
        ProbeRuntime.setSink((probeId, flags, payloadIdx, splitIdx, durationNanos) ->
                recorded.incrementAndGet());
        ProbeRuntime.setPayloadKinds(new int[]{ProbePayloadCache.KIND_RAW,
                ProbePayloadCache.KIND_RAW});
        ProbeRuntime.setRecording(true);
    }

    @AfterEach
    void tearDown() {
        ProbeRuntime.setRecording(false);
        ProbeRuntime.setMaxEventsPerSecond(200_000);
        ProbeRuntime.setSink(null);
        ProbePayloadCache.setInterner(null);
        ProbeRuntime.reset();
    }

    private static void fire(int probeId, int times) {
        for (int i = 0; i < times; i++) {
            long token = ProbeRuntime.onEnter(probeId, 0, "x");
            ProbeRuntime.onExit(probeId, 0, token, false);
        }
    }

    @Test
    void eventsExceedingPerSecondLimitAreDroppedAndCounted() {
        ProbeRuntime.setMaxEventsPerSecond(100);
        fire(PROBE_A, 1000);

        assertEquals(100, recorded.get(), "At most 100 events should be recorded within a 1-second window");
        assertEquals(900, ProbeRuntime.throttledCount(PROBE_A),
                "Dropped events must be counted explicitly so throttled spikes are never mistaken for idle periods");
    }

    @Test
    void runawayProbeDoesNotThrottleOtherProbes() {
        ProbeRuntime.setMaxEventsPerSecond(50);
        fire(PROBE_A, 500);
        int afterA = recorded.get();
        fire(PROBE_B, 20);

        assertEquals(50, afterA, "Probe A should be capped at 50");
        assertEquals(afterA + 20, recorded.get(), "Probe B is well below its budget and must not be affected");
        assertEquals(0, ProbeRuntime.throttledCount(PROBE_B));
    }

    @Test
    void zeroLimitDisablesThrottling() {
        ProbeRuntime.setMaxEventsPerSecond(0);
        fire(PROBE_A, 5000);
        assertEquals(5000, recorded.get());
        assertEquals(0, ProbeRuntime.throttledTotal());
    }

    @Test
    void throttledCallStillBalancesNestingDepthOnExit() {
        // Throttled calls return token 0 just like reentrant calls; if onExit failed to decrement
        // depth when token == 0, every subsequent call on that thread would be permanently dropped
        // as reentrant even after the rate-limit window expired.
        ProbeRuntime.setMaxEventsPerSecond(10);
        fire(PROBE_A, 100);
        assertEquals(10, recorded.get());

        ProbeRuntime.setMaxEventsPerSecond(0);
        recorded.set(0);
        fire(PROBE_A, 5);
        assertEquals(5, recorded.get(), "Recording must resume immediately once throttling is lifted");
    }

    @Test
    void quotaResetsAfterOneSecondWindowRollsOver() throws Exception {
        ProbeRuntime.setMaxEventsPerSecond(10);
        fire(PROBE_A, 100);
        assertEquals(10, recorded.get());

        Thread.sleep(1100);
        recorded.set(0);
        fire(PROBE_A, 5);
        assertTrue(recorded.get() >= 5, "New 1-second window should replenish quota, recorded: " + recorded.get());
    }
}
