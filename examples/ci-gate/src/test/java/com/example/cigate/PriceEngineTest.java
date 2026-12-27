package com.example.cigate;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A regular unit test.
 *
 * <p>It makes no performance assertions of its own; it simply exercises the target while
 * the build plugin collects profiling data and evaluates the regression gate alongside it.
 * That is the goal of both plugins: <b>keep existing tests unchanged without modifying a
 * single line of test code to run performance regression checks.</b>
 */
class PriceEngineTest {

    @Test
    void revalueProducesNonZeroResult() {
        // Invocation count is defined in PriceEngine so verification harnesses read one constant
        for (int i = 0; i < PriceEngine.CALLS_PER_TEST; i++) {
            assertTrue(PriceEngine.revalue() != 0, "revalue result must not be 0");
        }
        assertTrue(PriceEngine.sink() != 0);
    }
}
