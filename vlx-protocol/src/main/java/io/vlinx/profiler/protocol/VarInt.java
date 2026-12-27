package io.vlinx.profiler.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Variable-length integer codec matching Protocol Buffers varint encoding.
 *
 * <p>Snapshot sections consist predominantly of event records packed with small integers --
 * method indices, stack indices, and timestamp deltas. Variable-length encoding stores small
 * values in 1 byte instead of a fixed 8 bytes, cutting overall snapshot size by more than half.
 *
 * <p>Signed values apply zigzag encoding before varint serialization so small negative numbers
 * do not expand to 10 bytes due to two's-complement sign extension.
 */
public final class VarInt {

    private VarInt() {
    }

    public static void writeUnsigned(OutputStream out, long value) throws IOException {
        while ((value & ~0x7FL) != 0) {
            out.write((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        out.write((int) value);
    }

    public static long readUnsigned(InputStream in) throws IOException {
        long result = 0;
        int shift = 0;
        while (shift < 64) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("Unexpected EOF while reading varint");
            }
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
            shift += 7;
        }
        throw new IOException("Malformed varint: exceeds 10 bytes");
    }

    public static void writeSigned(OutputStream out, long value) throws IOException {
        writeUnsigned(out, zigzagEncode(value));
    }

    public static long readSigned(InputStream in) throws IOException {
        return zigzagDecode(readUnsigned(in));
    }

    /** Maps signed integers to unsigned integers so small magnitudes stay compact: 0 -> 0, -1 -> 1, 1 -> 2, -2 -> 3 ... */
    public static long zigzagEncode(long value) {
        return (value << 1) ^ (value >> 63);
    }

    public static long zigzagDecode(long value) {
        return (value >>> 1) ^ -(value & 1);
    }

    /** Returns the encoded byte length of an unsigned value for buffer size estimation. */
    public static int unsignedSize(long value) {
        int size = 1;
        while ((value & ~0x7FL) != 0) {
            size++;
            value >>>= 7;
        }
        return size;
    }

    // ---- In-memory byte-array overloads ----

    public static int writeUnsigned(byte[] buf, int pos, long value) {
        while ((value & ~0x7FL) != 0) {
            buf[pos++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        buf[pos++] = (byte) value;
        return pos;
    }

    /**
     * Reads an unsigned varint from {@code buf} starting at {@code posRef[0]} and updates
     * {@code posRef[0]} to the next unread offset.
     *
     * <p>Passing a single-element position array avoids wrapper object allocation on hot paths.
     */
    public static long readUnsigned(byte[] buf, int[] posRef) {
        int pos = posRef[0];
        long result = 0;
        int shift = 0;
        while (true) {
            int b = buf[pos++] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
            if (shift >= 64) {
                throw new IllegalStateException("Malformed varint: exceeds 10 bytes");
            }
        }
        posRef[0] = pos;
        return result;
    }
}
