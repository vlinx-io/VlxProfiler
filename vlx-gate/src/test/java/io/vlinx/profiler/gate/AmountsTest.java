package io.vlinx.profiler.gate;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Parsing and formatting of threshold amounts. Invalid values must fail immediately rather than falling back to defaults. */
class AmountsTest {

    @Test
    void parsesSupportedDurationFormats() {
        assertEquals(1_000_000L, Amounts.parseNanos("1ms"));
        assertEquals(500_000L, Amounts.parseNanos("500us"));
        assertEquals(2_000_000_000L, Amounts.parseNanos("2s"));
        assertEquals(1_500_000L, Amounts.parseNanos("1.5ms"));
        assertEquals(750L, Amounts.parseNanos("750ns"));
        assertEquals(4242L, Amounts.parseNanos("4242"), "Plain numbers are treated as nanoseconds");
        assertEquals(1_000_000L, Amounts.parseNanos("  1MS  "), "Case and surrounding whitespace should be ignored");
    }

    @Test
    void rejectsInvalidDurationImmediately() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> Amounts.parseNanos("soon"));
        assertTrue(e.getMessage().contains("Unrecognized duration"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Amounts.parseNanos(""));
        assertThrows(IllegalArgumentException.class, () -> Amounts.parseNanos(null));
    }

    @Test
    void parsesSupportedByteAndCountFormats() {
        assertEquals(512L * 1024 * 1024, Amounts.parseBytesOrNumber("512MB"));
        assertEquals((long) (1.5 * 1024 * 1024 * 1024), Amounts.parseBytesOrNumber("1.5GB"));
        assertEquals(4096L, Amounts.parseBytesOrNumber("4KB"));
        assertEquals(64L, Amounts.parseBytesOrNumber("64B"));
        assertEquals(9L, Amounts.parseBytesOrNumber("9"), "Plain numbers are returned as-is for count channels such as thread count");
    }

    @Test
    void formatsHumanReadableValues() {
        assertEquals("750 ns", Amounts.humanNanos(750));
        assertEquals("1.5 us", Amounts.humanNanos(1500));
        assertEquals("12.0 ms", Amounts.humanNanos(12_000_000L));
        assertEquals("2.50 s", Amounts.humanNanos(2_500_000_000L));
        assertEquals("512.0 MB", Amounts.humanBytes(512L * 1024 * 1024));
        assertEquals("+12.5%", Amounts.signedPercent(12.5));
        assertEquals("-3.0%", Amounts.signedPercent(-3.0));
    }
}
