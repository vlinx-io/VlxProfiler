package io.vlinx.profiler.cli;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Minimal Protocol Buffers binary wire encoder backed by a growable byte array.
 *
 * <p>Each field is written as a tag (field number and wire type) followed by its encoded value,
 * following the <a href="https://protobuf.dev/programming-guides/encoding/">Protocol Buffers
 * Encoding</a> specification. Only the four constructs needed by OTLP profiles are implemented:
 * base-128 varints, 64-bit fixed integers, length-delimited byte arrays/strings, and packed
 * repeated numeric fields.
 *
 * <p><b>Why avoid {@code protobuf-java}</b>: the profiler has zero third-party runtime
 * dependencies in {@code vlx-cli} (and only ASM in the agent). Bundling a ~1.7 MB protobuf
 * runtime into {@code vlx.jar} for a single export view is unnecessary when the required wire
 * primitives fit in a couple hundred lines.
 *
 * <p>One proto3 rule is enforced strictly: <b>scalar fields equal to their default value
 * (numeric 0 or empty string) are omitted on the wire</b> and decode back as defaults. Where an
 * explicit zero-length message is required (such as element 0 of an OTLP dictionary table), pair
 * {@link #beginMessage} with {@link #endMessage} to emit a zero-byte message body.
 */
final class ProtoWriter {

    private static final int WIRE_VARINT = 0;
    private static final int WIRE_FIXED64 = 1;
    private static final int WIRE_BYTES = 2;

    private byte[] buf;
    private int len;

    ProtoWriter() {
        this(1024);
    }

    ProtoWriter(int capacity) {
        buf = new byte[Math.max(16, capacity)];
    }

    int size() {
        return len;
    }

    byte[] toByteArray() {
        return Arrays.copyOf(buf, len);
    }

    // ---------------- Scalar Fields ----------------

    /** Writes a varint field; omitted when {@code value == 0} per proto3 presence rules. */
    void varint(int field, long value) {
        if (value == 0) {
            return;
        }
        tag(field, WIRE_VARINT);
        putVarint(value);
    }

    /** Writes a 64-bit little-endian fixed field ({@code fixed64}); omitted when {@code value == 0}. */
    void fixed64(int field, long value) {
        if (value == 0) {
            return;
        }
        tag(field, WIRE_FIXED64);
        putFixed64(value);
    }

    /** Writes a UTF-8 string field; omitted when null or empty. */
    void string(int field, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        bytes(field, value.getBytes(StandardCharsets.UTF_8));
    }

    /** Writes a length-delimited byte array field; omitted when null or empty. */
    void bytes(int field, byte[] value) {
        if (value == null || value.length == 0) {
            return;
        }
        tag(field, WIRE_BYTES);
        putVarint(value.length);
        ensure(value.length);
        System.arraycopy(value, 0, buf, len, value.length);
        len += value.length;
    }

    /** Writes an explicit byte string of {@code count} zero bytes (used for {@code link_table[0]}). */
    void zeroBytes(int field, int count) {
        tag(field, WIRE_BYTES);
        putVarint(count);
        ensure(count);
        Arrays.fill(buf, len, len + count, (byte) 0);
        len += count;
    }

    // ---------------- Packed Repeated Fields ----------------

    /**
     * Writes a packed repeated 32-bit varint field. In proto3, repeated numeric fields use packed
     * encoding by default (one tag + byte length + concatenated values). Omitted when empty.
     */
    void packedVarint(int field, int[] values, int count) {
        if (count <= 0) {
            return;
        }
        int mark = beginMessage(field);
        for (int i = 0; i < count; i++) {
            putVarint(values[i]);
        }
        endMessage(mark);
    }

    /** Writes a packed repeated 64-bit varint field; omitted when empty. */
    void packedVarint(int field, long[] values, int count) {
        if (count <= 0) {
            return;
        }
        int mark = beginMessage(field);
        for (int i = 0; i < count; i++) {
            putVarint(values[i]);
        }
        endMessage(mark);
    }

    /** Writes a packed repeated {@code fixed64} field; omitted when empty. */
    void packedFixed64(int field, long[] values, int count) {
        if (count <= 0) {
            return;
        }
        int mark = beginMessage(field);
        for (int i = 0; i < count; i++) {
            putFixed64(values[i]);
        }
        endMessage(mark);
    }

    // ---------------- Nested Messages ----------------

    /**
     * Begins a nested message and returns a body start mark to pass to {@link #endMessage}.
     *
     * <p>Because nested message length prefixes are varint-encoded, the prefix width is unknown
     * until the body is finished. One byte is reserved up front; if the finished body exceeds
     * 127 bytes, {@link #endMessage} shifts the body forward to make room for the wider varint.
     * Most OTLP messages ({@code Function}, {@code Line}, etc.) fit well under 127 bytes.
     */
    int beginMessage(int field) {
        tag(field, WIRE_BYTES);
        ensure(1);
        len++;
        return len;
    }

    /** Finishes a nested message started by {@link #beginMessage}, backfilling its varint length. */
    void endMessage(int mark) {
        int size = len - mark;
        int width = varintSize(size);
        if (width > 1) {
            ensure(width - 1);
            System.arraycopy(buf, mark, buf, mark + width - 1, size);
            len += width - 1;
        }
        int p = mark - 1;
        long v = size;
        while ((v & ~0x7FL) != 0) {
            buf[p++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        buf[p] = (byte) v;
    }

    /** Writes an already-encoded {@link ProtoWriter} buffer as a nested message field. */
    void message(int field, ProtoWriter nested) {
        tag(field, WIRE_BYTES);
        putVarint(nested.len);
        ensure(nested.len);
        System.arraycopy(nested.buf, 0, buf, len, nested.len);
        len += nested.len;
    }

    // ---------------- Low-Level Primitives ----------------

    private void tag(int field, int wireType) {
        putVarint(((long) field << 3) | wireType);
    }

    private void putVarint(long value) {
        ensure(10);
        long v = value;
        while ((v & ~0x7FL) != 0) {
            buf[len++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        buf[len++] = (byte) v;
    }

    private void putFixed64(long value) {
        ensure(8);
        for (int i = 0; i < 8; i++) {
            buf[len++] = (byte) (value >>> (i * 8));
        }
    }

    private static int varintSize(long value) {
        int n = 1;
        long v = value;
        while ((v & ~0x7FL) != 0) {
            n++;
            v >>>= 7;
        }
        return n;
    }

    private void ensure(int extra) {
        if (len + extra <= buf.length) {
            return;
        }
        int want = Math.max(buf.length * 2, len + extra);
        buf = Arrays.copyOf(buf, want);
    }
}
