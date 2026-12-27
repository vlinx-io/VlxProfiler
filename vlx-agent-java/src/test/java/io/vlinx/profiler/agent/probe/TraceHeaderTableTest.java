package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Tests for {@link TraceHeaderTable}: <b>keys are compared by reference identity rather than
 * {@code equals}</b>, and entries are removed on first retrieval.
 *
 * <p>Using {@code equals} causes subtle trace corruption: if two distinct RPC call wrappers
 * compare equal via {@code equals} (common in framework wrapper types), the second call steals
 * the header stored for the first, silently cross-wiring two independent traces.
 */
class TraceHeaderTableTest {

    /** A key type whose {@code equals} always returns true for any instance of the same class. */
    private static final class AlwaysEqual {
        @Override
        public boolean equals(Object other) {
            return other instanceof AlwaysEqual;
        }

        @Override
        public int hashCode() {
            return 42;
        }
    }

    @Test
    void comparesKeysByIdentityNotEquals() {
        TraceHeaderTable table = new TraceHeaderTable();
        AlwaysEqual first = new AlwaysEqual();
        AlwaysEqual second = new AlwaysEqual();
        table.put(first, "first-header");
        table.put(second, "second-header");

        assertEquals("first-header", table.take(first),
                "Distinct call instances that compare equal via equals() must not share headers");
        assertEquals("second-header", table.take(second));
    }

    @Test
    void removesEntryOnFirstTake() {
        TraceHeaderTable table = new TraceHeaderTable();
        Object key = new Object();
        table.put(key, "header-value");

        assertEquals("header-value", table.take(key));
        assertNull(table.take(key), "Consumed entries must be removed so the table does not grow unboundedly");
        assertEquals(0, table.size());
    }

    @Test
    void returnsNullForUnknownOrNullKey() {
        TraceHeaderTable table = new TraceHeaderTable();
        assertNull(table.take(new Object()));
        assertNull(table.take(null));
    }

    @Test
    void ignoresNullHeader() {
        TraceHeaderTable table = new TraceHeaderTable();
        Object key = new Object();
        table.put(key, null);
        assertEquals(0, table.size(), "Calls without an inbound header must not occupy a table slot");
    }
}
