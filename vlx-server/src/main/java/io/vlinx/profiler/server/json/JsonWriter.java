package io.vlinx.profiler.server.json;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * JSON serializer writing UTF-8 bytes directly into a growable byte buffer.
 *
 * <p>Why not {@link StringBuilder} followed by {@code getBytes()}: a Call Tree easily contains
 * hundreds of thousands of nodes with seven or eight fields each. Building a {@code String} first
 * allocates tens of megabytes of UTF-16 {@code char[]} (twice the ASCII byte size) and then copies
 * again during UTF-8 encoding, pushing peak memory above 3x the output size. Writing UTF-8 bytes
 * directly emits ASCII in one byte per character and formats integers in place with zero temporary
 * {@code String} allocations.
 *
 * <p>Commas are inserted automatically: each nesting level tracks how many elements have been
 * emitted and prepends a comma from the second element onward, so callers simply invoke
 * {@code beginObject} / {@code name} / {@code value}.
 */
public final class JsonWriter {

    private static final int MAX_DEPTH = 64;

    private byte[] buf;
    private int len;

    /** Element count at each nesting depth, used to decide whether to prepend a comma. */
    private final int[] counts = new int[MAX_DEPTH];
    private int depth;
    /** Set right after writing a property name so the immediately following value omits a leading comma. */
    private boolean expectValue;

    public JsonWriter() {
        this(8192);
    }

    public JsonWriter(int initialCapacity) {
        this.buf = new byte[Math.max(64, initialCapacity)];
    }

    // ---------------- Structure ----------------

    public JsonWriter beginObject() {
        beforeValue();
        put((byte) '{');
        push();
        return this;
    }

    public JsonWriter endObject() {
        pop();
        put((byte) '}');
        return this;
    }

    public JsonWriter beginArray() {
        beforeValue();
        put((byte) '[');
        push();
        return this;
    }

    public JsonWriter endArray() {
        pop();
        put((byte) ']');
        return this;
    }

    /** Writes an object property name; must be followed immediately by a value call. */
    public JsonWriter name(String key) {
        if (counts[depth] > 0) {
            put((byte) ',');
        }
        counts[depth]++;
        writeString(key);
        put((byte) ':');
        expectValue = true;
        return this;
    }

    // ---------------- Values ----------------

    public JsonWriter value(String v) {
        beforeValue();
        if (v == null) {
            putAscii("null");
        } else {
            writeString(v);
        }
        return this;
    }

    public JsonWriter value(long v) {
        beforeValue();
        writeLong(v);
        return this;
    }

    public JsonWriter value(int v) {
        return value((long) v);
    }

    public JsonWriter value(boolean v) {
        beforeValue();
        putAscii(v ? "true" : "false");
        return this;
    }

    public JsonWriter value(double v) {
        beforeValue();
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            putAscii("null");
        } else {
            putAscii(Double.toString(v));
        }
        return this;
    }

    public JsonWriter nullValue() {
        beforeValue();
        putAscii("null");
        return this;
    }

    // ---------------- Convenience helpers ----------------

    public JsonWriter field(String key, String v) {
        return name(key).value(v);
    }

    public JsonWriter field(String key, long v) {
        return name(key).value(v);
    }

    public JsonWriter field(String key, boolean v) {
        return name(key).value(v);
    }

    public JsonWriter field(String key, double v) {
        return name(key).value(v);
    }

    /** Writes a {@code String -> String} map as a nested object, preserving the map's iteration order. */
    public JsonWriter field(String key, Map<String, String> map) {
        name(key).beginObject();
        for (Map.Entry<String, String> e : map.entrySet()) {
            field(e.getKey(), e.getValue());
        }
        return endObject();
    }

    /** Writes a two-element numeric array {@code [a, b]}, used for telemetry samples and timeline segments. */
    public JsonWriter pair(long a, long b) {
        beforeValue();
        put((byte) '[');
        writeLong(a);
        put((byte) ',');
        writeLong(b);
        put((byte) ']');
        return this;
    }

    // ---------------- Output ----------------

    public byte[] toByteArray() {
        byte[] out = new byte[len];
        System.arraycopy(buf, 0, out, 0, len);
        return out;
    }

    public int size() {
        return len;
    }

    @Override
    public String toString() {
        return new String(buf, 0, len, StandardCharsets.UTF_8);
    }

    // ---------------- Internals ----------------

    private void beforeValue() {
        if (expectValue) {
            expectValue = false;
            return;
        }
        if (counts[depth] > 0) {
            put((byte) ',');
        }
        counts[depth]++;
    }

    private void push() {
        if (depth + 1 >= MAX_DEPTH) {
            throw new IllegalStateException("JSON nesting exceeds " + MAX_DEPTH + " levels");
        }
        depth++;
        counts[depth] = 0;
        expectValue = false;
    }

    private void pop() {
        if (depth == 0) {
            throw new IllegalStateException("Mismatched JSON structure: unexpected closing delimiter");
        }
        depth--;
        expectValue = false;
    }

    private void writeString(String s) {
        ensure(s.length() * 3 + 2);
        put((byte) '"');
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                switch (c) {
                    case '"' -> putAscii("\\\"");
                    case '\\' -> putAscii("\\\\");
                    case '\n' -> putAscii("\\n");
                    case '\r' -> putAscii("\\r");
                    case '\t' -> putAscii("\\t");
                    case '\b' -> putAscii("\\b");
                    case '\f' -> putAscii("\\f");
                    default -> {
                        if (c < 0x20) {
                            putAscii("\\u00");
                            put(hex((c >> 4) & 0xF));
                            put(hex(c & 0xF));
                        } else {
                            put((byte) c);
                        }
                    }
                }
            } else if (c < 0x800) {
                ensure(2);
                put((byte) (0xC0 | (c >> 6)));
                put((byte) (0x80 | (c & 0x3F)));
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(s.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, s.charAt(i + 1));
                i++;
                ensure(4);
                put((byte) (0xF0 | (cp >> 18)));
                put((byte) (0x80 | ((cp >> 12) & 0x3F)));
                put((byte) (0x80 | ((cp >> 6) & 0x3F)));
                put((byte) (0x80 | (cp & 0x3F)));
            } else if (Character.isSurrogate(c)) {
                // Unpaired surrogates are invalid Unicode scalar values; emit U+FFFD so output stays valid UTF-8.
                ensure(3);
                put((byte) 0xEF);
                put((byte) 0xBF);
                put((byte) 0xBD);
            } else {
                ensure(3);
                put((byte) (0xE0 | (c >> 12)));
                put((byte) (0x80 | ((c >> 6) & 0x3F)));
                put((byte) (0x80 | (c & 0x3F)));
            }
        }
        put((byte) '"');
    }

    private static byte hex(int v) {
        return (byte) (v < 10 ? '0' + v : 'a' + v - 10);
    }

    /** Formats a signed 64-bit integer in base 10 without allocating a temporary {@link String}. */
    private void writeLong(long v) {
        ensure(21);
        if (v == Long.MIN_VALUE) {
            putAscii("-9223372036854775808");
            return;
        }
        if (v < 0) {
            put((byte) '-');
            v = -v;
        }
        if (v < 10) {
            put((byte) ('0' + (int) v));
            return;
        }
        // Extract digits in reverse order, then copy forward into the output buffer.
        byte[] tmp = new byte[20];
        int p = 20;
        while (v > 0) {
            tmp[--p] = (byte) ('0' + (int) (v % 10));
            v /= 10;
        }
        System.arraycopy(tmp, p, buf, len, 20 - p);
        len += 20 - p;
    }

    private void putAscii(String s) {
        ensure(s.length());
        for (int i = 0; i < s.length(); i++) {
            buf[len++] = (byte) s.charAt(i);
        }
    }

    private void put(byte b) {
        ensure(1);
        buf[len++] = b;
    }

    private void ensure(int extra) {
        if (len + extra <= buf.length) {
            return;
        }
        int cap = buf.length;
        while (cap < len + extra) {
            cap = cap + (cap >> 1) + 64;
        }
        byte[] bigger = new byte[cap];
        System.arraycopy(buf, 0, bigger, 0, len);
        buf = bigger;
    }
}
