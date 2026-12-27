package io.vlinx.profiler.agent.trace;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests strict W3C Trace Context compliance for {@link Traceparent} parsing and formatting.
 *
 * <p>{@code traceparent} is the sole interoperability boundary with external tracing systems such
 * as OpenTelemetry; leniently accepting non-compliant headers causes trace correlation mismatches
 * across tools.
 */
class TraceparentTest {

    /** Canonical example header from the W3C Trace Context specification. */
    private static final String SAMPLE =
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @Test
    void parsesSpecificationSample() {
        long[] out = new long[4];
        assertTrue(Traceparent.parse(SAMPLE, out));
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736",
                Traceparent.traceId(out[0], out[1]));
        assertEquals("00f067aa0ba902b7", Traceparent.spanId(out[2]));
        assertEquals(1, out[3]);
    }

    @Test
    void roundTripsParsedHeaderThroughFormat() {
        long[] out = new long[4];
        assertTrue(Traceparent.parse(SAMPLE, out));
        assertEquals(SAMPLE, Traceparent.format(out[0], out[1], out[2], (int) out[3]));
    }

    @Test
    void rejectsUppercaseHexDigits() {
        // W3C specification mandates lowercase hex digits.
        long[] out = new long[4];
        assertFalse(Traceparent.parse(
                "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01", out));
        assertFalse(Traceparent.parse(
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00F067AA0BA902B7-01", out));
    }

    @Test
    void rejectsAllZeroTraceIdOrSpanId() {
        long[] out = new long[4];
        assertFalse(Traceparent.parse(
                "00-00000000000000000000000000000000-00f067aa0ba902b7-01", out));
        assertFalse(Traceparent.parse(
                "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01", out));
    }

    @Test
    void rejectsInvalidVersionFf() {
        long[] out = new long[4];
        assertFalse(Traceparent.parse(
                "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", out));
    }

    @Test
    void parsesLeadingFieldsAndIgnoresTrailingDataForFutureVersions() {
        // Forward-compatibility requirement: future versions only append fields after flags.
        long[] out = new long[4];
        assertTrue(Traceparent.parse(
                "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-anything", out));
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", Traceparent.traceId(out[0], out[1]));
    }

    @Test
    void rejectsTrailingCharactersForVersion00() {
        // Version 00 has a fixed length of 55 characters; extra trailing characters are invalid.
        long[] out = new long[4];
        assertFalse(Traceparent.parse(
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-extra", out));
    }

    @Test
    void rejectsMisplacedDelimiters() {
        long[] out = new long[4];
        assertFalse(Traceparent.parse(
                "00_4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", out));
        assertFalse(Traceparent.parse(
                "00-4bf92f3577b34da6a3ce929d0e0e4736_00f067aa0ba902b7-01", out));
    }

    @Test
    void rejectsNullEmptyAndTruncatedHeaders() {
        long[] out = new long[4];
        assertFalse(Traceparent.parse(null, out));
        assertFalse(Traceparent.parse("", out));
        assertFalse(Traceparent.parse("00-4bf92f3577b34da6-00f067aa0ba902b7-01", out));
    }

    @Test
    void allowsSurroundingWhitespace() {
        long[] out = new long[4];
        assertTrue(Traceparent.parse("  " + SAMPLE + "  ", out));
    }

    @Test
    void formatsNegativeLongValuesAsUnsignedHexWithLeadingZeros() {
        // High-bit-set 64-bit random IDs are negative signed longs in Java and must format
        // to fixed-width unsigned zero-padded hex strings.
        String text = Traceparent.format(1L, -1L, 255L, 1);
        assertEquals("00-0000000000000001ffffffffffffffff-00000000000000ff-01", text);
        long[] out = new long[4];
        assertTrue(Traceparent.parse(text, out));
        assertEquals(1L, out[0]);
        assertEquals(-1L, out[1]);
        assertEquals(255L, out[2]);
    }
}
