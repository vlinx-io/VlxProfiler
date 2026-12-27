package io.vlinx.profiler.snapshot;

import java.nio.charset.StandardCharsets;

/**
 * Sequential decoder over an in-memory byte slice, shared by all section parsers.
 *
 * <p>Kept deliberately minimal beyond bounds checks: decoding tens of millions of events
 * requires five or six varint reads per event, where extra abstraction layers add measurable
 * overhead. Out-of-bounds reads throw {@link SnapshotFormatException} so callers report a
 * corrupted snapshot rather than a raw {@link ArrayIndexOutOfBoundsException}.
 */
public final class ByteReader {

    private final byte[] data;
    private int pos;
    private final int limit;

    public ByteReader(byte[] data) {
        this(data, 0, data.length);
    }

    public ByteReader(byte[] data, int offset, int length) {
        this.data = data;
        this.pos = offset;
        this.limit = offset + length;
    }

    public int position() {
        return pos;
    }

    public void position(int newPos) {
        this.pos = newPos;
    }

    public boolean hasRemaining() {
        return pos < limit;
    }

    public int remaining() {
        return limit - pos;
    }

    private void require(int n) {
        if (pos + n > limit) {
            throw new SnapshotFormatException(
                    "Unexpected end of data: need " + n + " bytes, remaining " + (limit - pos));
        }
    }

    public int u8() {
        require(1);
        return data[pos++] & 0xFF;
    }

    public int u32() {
        require(4);
        int v = (data[pos] & 0xFF)
                | ((data[pos + 1] & 0xFF) << 8)
                | ((data[pos + 2] & 0xFF) << 16)
                | ((data[pos + 3] & 0xFF) << 24);
        pos += 4;
        return v;
    }

    public long u64() {
        require(8);
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v |= (long) (data[pos + i] & 0xFF) << (i * 8);
        }
        pos += 8;
        return v;
    }

    public long varint() {
        long result = 0;
        int shift = 0;
        while (true) {
            require(1);
            int b = data[pos++] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
            shift += 7;
            if (shift >= 64) {
                throw new SnapshotFormatException("Varint exceeds 10 bytes; snapshot file is corrupted");
            }
        }
    }

    /** Reads a varint narrowed to a non-negative 32-bit int, failing fast on overflow. */
    public int varintAsInt() {
        long v = varint();
        if (v < 0 || v > Integer.MAX_VALUE) {
            throw new SnapshotFormatException("Integer overflow in varint: " + v);
        }
        return (int) v;
    }

    public long svarint() {
        long v = varint();
        return (v >>> 1) ^ -(v & 1);
    }

    public String utf8() {
        int len = varintAsInt();
        require(len);
        String s = new String(data, pos, len, StandardCharsets.UTF_8);
        pos += len;
        return s;
    }

    /** Skips {@code n} bytes, allowing readers to tolerate trailing fields written by newer versions. */
    public void skip(int n) {
        require(n);
        pos += n;
    }
}
