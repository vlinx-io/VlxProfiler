package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.ViewFilter.Mode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests the four matching modes of {@link ViewFilter}. */
class ViewFilterTest {

    private static final String NAME = "com.example.OrderService.settle()";

    @Test
    void emptyOrBlankFilterIsInactive() {
        assertFalse(ViewFilter.none().isActive());
        assertTrue(ViewFilter.none().matches(NAME));
        assertFalse(ViewFilter.of(Mode.CONTAINS, "   ").isActive(),
                "Whitespace-only text should be treated as empty");
    }

    @Test
    void containsMatchesSubstring() {
        assertTrue(ViewFilter.of(Mode.CONTAINS, "Order").matches(NAME));
        assertTrue(ViewFilter.of(Mode.CONTAINS, "example").matches(NAME));
        assertFalse(ViewFilter.of(Mode.CONTAINS, "Payment").matches(NAME));
    }

    @Test
    void startsWithMatchesPrefixOnly() {
        assertTrue(ViewFilter.of(Mode.STARTS_WITH, "com.example").matches(NAME));
        assertFalse(ViewFilter.of(Mode.STARTS_WITH, "example").matches(NAME),
                "STARTS_WITH must match a prefix, not an interior substring");
    }

    @Test
    void endsWithMatchesSuffixIncludingParentheses() {
        assertTrue(ViewFilter.of(Mode.ENDS_WITH, "settle()").matches(NAME));
        assertFalse(ViewFilter.of(Mode.ENDS_WITH, "settle").matches(NAME),
                "Display name includes parentheses, so suffix match must include them");
    }

    @Test
    void equalsMatchesFullString() {
        assertTrue(ViewFilter.of(Mode.EQUALS, NAME).matches(NAME));
        assertFalse(ViewFilter.of(Mode.EQUALS, "com.example.OrderService").matches(NAME));
    }

    @Test
    void matchingIsAlwaysCaseInsensitive() {
        assertTrue(ViewFilter.of(Mode.CONTAINS, "ORDERSERVICE").matches(NAME));
        assertTrue(ViewFilter.of(Mode.STARTS_WITH, "COM.Example").matches(NAME));
        assertTrue(ViewFilter.of(Mode.EQUALS, NAME.toUpperCase()).matches(NAME));
    }

    @Test
    void parsesModeFromContractStrings() {
        assertEquals(Mode.CONTAINS, ViewFilter.parseMode(null));
        assertEquals(Mode.CONTAINS, ViewFilter.parseMode("contains"));
        assertEquals(Mode.STARTS_WITH, ViewFilter.parseMode("starts"));
        assertEquals(Mode.ENDS_WITH, ViewFilter.parseMode("ends"));
        assertEquals(Mode.EQUALS, ViewFilter.parseMode("equals"));
        assertThrows(IllegalArgumentException.class, () -> ViewFilter.parseMode("regex"));
    }
}
