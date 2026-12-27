package io.vlinx.profiler.agent.trace;

/**
 * Parser and formatter for the W3C Trace Context {@code traceparent} header.
 *
 * <p>When a request crosses multiple processes, each process records its own snapshot. Propagating
 * {@code traceparent} carries the shared 128-bit trace ID and caller 64-bit span ID across process
 * boundaries so separate snapshots can be correlated onto the same request trace.
 *
 * <p>Follows the W3C Trace Context specification format:
 *
 * <pre>
 *   traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01
 *                ^^ ^                              ^ ^              ^ ^^
 *                ver trace-id (16 bytes / 32 hex)     parent-id (8 B)  flags
 * </pre>
 *
 * <p>Using standard W3C Trace Context instead of a proprietary wire header ensures that requests
 * simultaneously observed by OpenTelemetry share the exact same trace ID across tools.
 *
 * <p>Strict specification rules enforced here:
 *
 * <ul>
 *   <li>Hexadecimal digits <b>must be lowercase</b>; uppercase characters are rejected.</li>
 *   <li>Neither {@code trace-id} nor {@code parent-id} may be all zeros.</li>
 *   <li>Version {@code ff} is invalid.</li>
 *   <li>Versions newer than {@code 00} must provide forward compatibility by parsing the first
 *       four fields and ignoring trailing dash-delimited fields.</li>
 * </ul>
 */
public final class Traceparent {

    /** Canonical lowercase W3C trace header name. */
    public static final String HEADER = "traceparent";

    /** Companion vendor state header name, forwarded unchanged. */
    public static final String STATE_HEADER = "tracestate";

    /** Sampled trace flag bit indicating upstream sampling decision. */
    public static final int FLAG_SAMPLED = 0x01;

    /** Fixed character length of version {@code 00}: {@code 2 + 1 + 32 + 1 + 16 + 1 + 2}. */
    private static final int LENGTH_V00 = 55;

    private Traceparent() {
    }

    /**
     * Parses a W3C {@code traceparent} header string.
     *
     * @param header header value, may be {@code null}
     * @param out    destination array of length at least 4 receiving
     *               {@code [traceHi, traceLo, spanId, flags]}
     * @return {@code true} if valid; {@code false} otherwise ({@code out} contents unspecified)
     */
    public static boolean parse(String header, long[] out) {
        if (header == null || out == null || out.length < 4) {
            return false;
        }
        String s = header.trim();
        if (s.length() < LENGTH_V00) {
            return false;
        }
        // Version ff is explicitly disallowed by the W3C specification.
        int version = hexByte(s, 0);
        if (version < 0 || version == 0xFF) {
            return false;
        }
        if (s.charAt(2) != '-' || s.charAt(35) != '-' || s.charAt(52) != '-') {
            return false;
        }
        // Versions > 00 may append dash-prefixed fields after index 55; version 00 has fixed length.
        if (s.length() > LENGTH_V00) {
            if (version == 0x00 || s.charAt(LENGTH_V00) != '-') {
                return false;
            }
        }
        // Validate lowercase hex characters upfront before decoding numeric values.
        if (!isLowerHex(s, 0, 2) || !isLowerHex(s, 3, 32) || !isLowerHex(s, 36, 16)
                || !isLowerHex(s, 53, 2)) {
            return false;
        }
        long hi = hexLong(s, 3);
        long lo = hexLong(s, 19);
        long span = hexLong(s, 36);
        int flags = hexByte(s, 53);
        // All-zero trace-id or parent-id is invalid per specification.
        if ((hi == 0 && lo == 0) || span == 0) {
            return false;
        }
        out[0] = hi;
        out[1] = lo;
        out[2] = span;
        out[3] = flags;
        return true;
    }

    /**
     * Formats a version {@code 00} W3C {@code traceparent} header string.
     */
    public static String format(long traceHi, long traceLo, long spanId, int flags) {
        StringBuilder sb = new StringBuilder(LENGTH_V00);
        sb.append("00-");
        hex16(sb, traceHi);
        hex16(sb, traceLo);
        sb.append('-');
        hex16(sb, spanId);
        sb.append('-');
        sb.append(HEX[(flags >> 4) & 0x0F]);
        sb.append(HEX[flags & 0x0F]);
        return sb.toString();
    }

    /** Appends a 64-bit value as 16 zero-padded lowercase hexadecimal digits. */
    public static void hex16(StringBuilder sb, long value) {
        for (int shift = 60; shift >= 0; shift -= 4) {
            sb.append(HEX[(int) ((value >>> shift) & 0x0F)]);
        }
    }

    /**
     * Returns {@code true} if two {@code traceparent} headers share the same 32-char trace ID.
     *
     * <p>Compares only characters {@code [3, 35)} (the trace ID) without comparing span IDs or
     * allocating temporary objects, so messages emitted from different upstream spans of the same
     * trace deduplicate cleanly during batch consumption.
     */
    public static boolean sameTrace(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.length() < LENGTH_V00 || b.length() < LENGTH_V00) {
            return false;
        }
        return a.regionMatches(3, b, 3, 32);
    }

    /** Formats a 128-bit trace ID as 32 lowercase hexadecimal characters for UI and CLI display. */
    public static String traceId(long hi, long lo) {
        StringBuilder sb = new StringBuilder(32);
        hex16(sb, hi);
        hex16(sb, lo);
        return sb.toString();
    }

    /** Formats a 64-bit span ID as 16 lowercase hexadecimal characters. */
    public static String spanId(long id) {
        StringBuilder sb = new StringBuilder(16);
        hex16(sb, id);
        return sb.toString();
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static boolean isLowerHex(String s, int from, int len) {
        for (int i = from; i < from + len; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static int hexByte(String s, int at) {
        int hi = digit(s.charAt(at));
        int lo = digit(s.charAt(at + 1));
        return (hi < 0 || lo < 0) ? -1 : (hi << 4) | lo;
    }

    private static long hexLong(String s, int at) {
        long v = 0;
        for (int i = at; i < at + 16; i++) {
            int d = digit(s.charAt(i));
            if (d < 0) {
                return 0;
            }
            v = (v << 4) | d;
        }
        return v;
    }

    private static int digit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }
}
