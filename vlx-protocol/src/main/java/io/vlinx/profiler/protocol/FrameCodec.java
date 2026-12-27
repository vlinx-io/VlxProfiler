package io.vlinx.profiler.protocol;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Frame encoder and decoder for {@link WireProtocol}.
 *
 * <p>Every frame starts with a fixed 5-byte header: 1-byte frame type + 4-byte big-endian
 * payload length (excluding the header itself). Big-endian ordering keeps raw packet captures
 * directly readable in network dumps.
 *
 * <p><b>Frame payloads are never compressed on the live wire.</b> Live frames typically range
 * from a few hundred bytes to a few tens of kilobytes; saving bandwidth is not worth burning
 * compression CPU cycles inside the profiled process. Compression is applied only when writing
 * snapshot files to disk, where payloads reach hundreds of megabytes.
 *
 * <p>The reader enforces a defensive upper bound ({@link WireProtocol#MAX_FRAME_PAYLOAD}) so a
 * corrupted or malicious length field cannot trigger a multi-gigabyte allocation.
 */
public final class FrameCodec {

    private FrameCodec() {
    }

    /**
     * A single wire frame consisting of a frame type and raw payload bytes.
     *
     * <p>Implemented as a plain class rather than a record because this module targets Java 11
     * for compatibility with older profiled JVMs (see {@code agent.release} in the root POM).
     */
    public static final class Frame {

        private final int type;
        private final byte[] payload;

        public Frame(int type, byte[] payload) {
            this.type = type;
            this.payload = payload;
        }

        public int type() {
            return type;
        }

        public byte[] payload() {
            return payload;
        }

        public String typeName() {
            return WireProtocol.frameName(type);
        }

        /** Creates a read cursor over this frame's payload. */
        public Cursor cursor() {
            return new Cursor(payload);
        }

        @Override
        public String toString() {
            return typeName() + "(" + payload.length + " bytes)";
        }
    }

    // ---------------- Frame I/O ----------------

    public static void write(OutputStream out, int type, byte[] payload) throws IOException {
        if (payload.length > WireProtocol.MAX_FRAME_PAYLOAD) {
            throw new IOException("Frame payload size " + payload.length + " exceeds maximum "
                    + WireProtocol.MAX_FRAME_PAYLOAD + "; split into multiple frames");
        }
        byte[] header = new byte[WireProtocol.FRAME_HEADER_SIZE];
        header[0] = (byte) type;
        header[1] = (byte) (payload.length >>> 24);
        header[2] = (byte) (payload.length >>> 16);
        header[3] = (byte) (payload.length >>> 8);
        header[4] = (byte) payload.length;
        out.write(header);
        out.write(payload);
        out.flush();
    }

    public static void write(OutputStream out, int type, Builder payload) throws IOException {
        write(out, type, payload.toByteArray());
    }

    /**
     * Reads the next frame from {@code in}. Returns {@code null} on clean EOF at a frame
     * boundary, and throws {@link EOFException} if the stream closes mid-frame.
     *
     * <p>Distinguishing clean EOF from a truncated frame is intentional: a normal agent shutdown
     * closes the socket cleanly between frames, whereas a partial frame indicates a peer crash
     * or dropped connection.
     */
    public static Frame read(InputStream in) throws IOException {
        byte[] header = new byte[WireProtocol.FRAME_HEADER_SIZE];
        int first = in.read();
        if (first < 0) {
            return null;
        }
        header[0] = (byte) first;
        readFully(in, header, 1, header.length - 1);

        int type = header[0] & 0xFF;
        long length = ((long) (header[1] & 0xFF) << 24)
                | ((header[2] & 0xFF) << 16)
                | ((header[3] & 0xFF) << 8)
                | (header[4] & 0xFF);
        if (length > WireProtocol.MAX_FRAME_PAYLOAD) {
            throw new IOException("Frame length " + length + " exceeds maximum "
                    + WireProtocol.MAX_FRAME_PAYLOAD + "; stream may be misaligned");
        }
        byte[] payload = new byte[(int) length];
        readFully(in, payload, 0, payload.length);
        return new Frame(type, payload);
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int n = in.read(buf, off + read, len - read);
            if (n < 0) {
                throw new EOFException("Unexpected EOF mid-frame: expected " + len
                        + " bytes, read " + read);
            }
            read += n;
        }
    }

    // ---------------- Payload writer ----------------

    /**
     * Builds a frame payload buffer.
     *
     * <p>Uses the same varint encoding as snapshot sections so the native agent can share
     * serialization primitives across live streaming and snapshot writing.
     */
    public static final class Builder {

        private final ByteArrayOutputStream buf;

        public Builder() {
            this(256);
        }

        public Builder(int initialCapacity) {
            this.buf = new ByteArrayOutputStream(initialCapacity);
        }

        public Builder varint(long value) {
            try {
                VarInt.writeUnsigned(buf, value);
            } catch (IOException e) {
                throw new AssertionError("In-memory buffer write cannot fail", e);
            }
            return this;
        }

        /** Writes a signed value using zigzag varint encoding so negative deltas do not expand to 10 bytes. */
        public Builder svarint(long value) {
            try {
                VarInt.writeSigned(buf, value);
            } catch (IOException e) {
                throw new AssertionError("In-memory buffer write cannot fail", e);
            }
            return this;
        }

        public Builder bool(boolean value) {
            return varint(value ? 1 : 0);
        }

        /** Writes a UTF-8 string prefixed by its varint byte length; {@code null} is encoded as empty. */
        public Builder text(String value) {
            byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
            varint(bytes.length);
            buf.writeBytes(bytes);
            return this;
        }

        /** Writes a raw byte slice prefixed by its varint byte length (e.g. pre-encoded heap chunks). */
        public Builder bytes(byte[] value) {
            varint(value.length);
            buf.writeBytes(value);
            return this;
        }

        public byte[] toByteArray() {
            return buf.toByteArray();
        }

        public int size() {
            return buf.size();
        }
    }

    // ---------------- Payload reader ----------------

    /**
     * Bounds-checked read cursor over a frame payload.
     *
     * <p>Every read validates remaining bytes before decoding so missing fields or inflated
     * length prefixes fail immediately instead of silently misaligning subsequent values.
     */
    public static final class Cursor {

        private final byte[] data;
        private final int[] pos = new int[1];

        public Cursor(byte[] data) {
            this.data = data;
        }

        public long varint() {
            require(1);
            try {
                return VarInt.readUnsigned(data, pos);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Malformed varint in frame payload: " + e.getMessage(), e);
            }
        }

        public long svarint() {
            return VarInt.zigzagDecode(varint());
        }

        public int varintAsInt() {
            long v = varint();
            if (v > Integer.MAX_VALUE || v < Integer.MIN_VALUE) {
                throw new IllegalArgumentException("Varint value overflows int: " + v);
            }
            return (int) v;
        }

        public boolean bool() {
            return varint() != 0;
        }

        public String text() {
            int length = varintAsInt();
            if (length < 0) {
                throw new IllegalArgumentException("Negative string length: " + length);
            }
            require(length);
            String s = new String(data, pos[0], length, StandardCharsets.UTF_8);
            pos[0] += length;
            return s;
        }

        public byte[] bytes() {
            int length = varintAsInt();
            if (length < 0) {
                throw new IllegalArgumentException("Negative byte slice length: " + length);
            }
            require(length);
            byte[] out = new byte[length];
            System.arraycopy(data, pos[0], out, 0, length);
            pos[0] += length;
            return out;
        }

        /** Returns whether unread bytes remain in the payload buffer. */
        public boolean hasMore() {
            return pos[0] < data.length;
        }

        public int remaining() {
            return data.length - pos[0];
        }

        private void require(int n) {
            if (pos[0] + n > data.length) {
                throw new IllegalArgumentException(
                        "Frame payload underflow: need " + n + " bytes, remaining " + remaining());
            }
        }
    }
}
