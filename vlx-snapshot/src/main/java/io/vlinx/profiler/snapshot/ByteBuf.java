package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VarInt;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Growable unsynchronized byte buffer used to assemble a snapshot section prior to flushing.
 *
 * <p>{@link java.io.ByteArrayOutputStream} synchronizes every method, whereas snapshot writing
 * is a single-threaded hot path where tens of millions of varints are encoded sequentially.
 * This buffer performs plain array resizing and byte appends without lock overhead.
 */
public final class ByteBuf {

    private byte[] data;
    private int length;

    public ByteBuf() {
        this(1024);
    }

    public ByteBuf(int initialCapacity) {
        this.data = new byte[Math.max(16, initialCapacity)];
    }

    private void ensure(int extra) {
        int need = length + extra;
        if (need <= data.length) {
            return;
        }
        int cap = data.length;
        while (cap < need) {
            // Grow by 1.5x instead of 2x to reduce peak memory waste on multi-hundred-MB sections.
            cap = cap + (cap >> 1) + 16;
            if (cap < 0) {
                cap = Integer.MAX_VALUE - 8;
            }
        }
        data = Arrays.copyOf(data, cap);
    }

    public void u8(int value) {
        ensure(1);
        data[length++] = (byte) value;
    }

    /** Writes a 4-byte little-endian integer. */
    public void u32(int value) {
        ensure(4);
        data[length++] = (byte) value;
        data[length++] = (byte) (value >>> 8);
        data[length++] = (byte) (value >>> 16);
        data[length++] = (byte) (value >>> 24);
    }

    /** Writes an 8-byte little-endian integer. */
    public void u64(long value) {
        ensure(8);
        for (int i = 0; i < 8; i++) {
            data[length++] = (byte) (value >>> (i * 8));
        }
    }

    public void varint(long value) {
        ensure(10);
        length = VarInt.writeUnsigned(data, length, value);
    }

    public void svarint(long value) {
        varint(VarInt.zigzagEncode(value));
    }

    /** Writes a varint-prefixed UTF-8 string (used inline only in the header, META, and string pool). */
    public void utf8(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        varint(bytes.length);
        bytes(bytes, 0, bytes.length);
    }

    public void bytes(byte[] src, int offset, int count) {
        ensure(count);
        System.arraycopy(src, offset, data, length, count);
        length += count;
    }

    /** Returns the backing array without copying; only the first {@link #length()} bytes are valid. */
    public byte[] array() {
        return data;
    }

    public int length() {
        return length;
    }

    public void reset() {
        length = 0;
    }

    public byte[] toByteArray() {
        return Arrays.copyOf(data, length);
    }
}
