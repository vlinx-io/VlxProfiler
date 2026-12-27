package io.vlinx.profiler.snapshot.hprof;

import io.vlinx.profiler.snapshot.SnapshotFormatException;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Buffered sequential reader for big-endian HPROF files supporting random seek repositioning.
 *
 * <p>HPROF uses big-endian byte order (opposite to the little-endian VLX snapshot format), so
 * fields must be decoded individually. Using {@link FileChannel} rather than
 * {@code BufferedInputStream} allows seeking back to offset 0 between pass 1 and pass 2.
 */
final class HprofInput implements Closeable {

    private static final int CAPACITY = 1 << 20;

    private final FileChannel channel;
    private final long fileSize;
    private final ByteBuffer buf;
    /** File offset corresponding to index 0 of {@link #buf}. */
    private long bufFileStart;

    private int idSize = 8;

    HprofInput(Path path) throws IOException {
        this.channel = FileChannel.open(path, StandardOpenOption.READ);
        this.fileSize = channel.size();
        this.buf = ByteBuffer.allocate(CAPACITY).order(ByteOrder.BIG_ENDIAN);
        this.buf.limit(0);
        this.bufFileStart = 0;
    }

    void setIdSize(int idSize) {
        if (idSize != 4 && idSize != 8) {
            throw new SnapshotFormatException("Unsupported HPROF identifier size (expected 4 or 8): " + idSize);
        }
        this.idSize = idSize;
    }

    int idSize() {
        return idSize;
    }

    long fileSize() {
        return fileSize;
    }

    /** File offset of the next byte to be read. */
    long position() {
        return bufFileStart + buf.position();
    }

    /** Repositions the reader to {@code offset} in the file. */
    void seek(long offset) {
        bufFileStart = offset;
        buf.position(0);
        buf.limit(0);
    }

    boolean hasRemaining() {
        return position() < fileSize;
    }

    private void ensure(int n) throws IOException {
        if (buf.remaining() >= n) {
            return;
        }
        long unreadStart = position();
        bufFileStart = unreadStart;
        buf.compact();
        buf.position(0);
        long readPos = unreadStart;
        while (buf.hasRemaining()) {
            int r = channel.read(buf, readPos);
            if (r < 0) {
                break;
            }
            readPos += r;
        }
        buf.flip();
        if (buf.remaining() < n) {
            throw new SnapshotFormatException("Unexpected end of HPROF file at offset " + unreadStart
                    + " (missing " + (n - buf.remaining()) + " bytes)");
        }
    }

    int u1() throws IOException {
        ensure(1);
        return buf.get() & 0xFF;
    }

    int u2() throws IOException {
        ensure(2);
        return buf.getShort() & 0xFFFF;
    }

    /** Reads a signed 4-byte int; use {@link #u4Long()} for unsigned 32-bit record lengths. */
    int i4() throws IOException {
        ensure(4);
        return buf.getInt();
    }

    /** Reads an unsigned 4-byte integer widened to {@code long}. */
    long u4Long() throws IOException {
        return i4() & 0xFFFFFFFFL;
    }

    long i8() throws IOException {
        ensure(8);
        return buf.getLong();
    }

    /** Reads an object identifier of width {@link #idSize} declared in the HPROF header. */
    long id() throws IOException {
        if (idSize == 8) {
            ensure(8);
            return buf.getLong();
        }
        ensure(4);
        return buf.getInt() & 0xFFFFFFFFL;
    }

    /**
     * Advances forward by {@code n} bytes.
     *
     * <p>Skips within the current buffer whenever possible and seeks directly on large jumps so
     * skipping thousands of small HPROF sub-records does not discard and re-read 1 MiB buffers.
     */
    void skip(long n) throws IOException {
        if (n < 0) {
            throw new SnapshotFormatException("Negative HPROF skip length: " + n);
        }
        while (n > 0) {
            int remaining = buf.remaining();
            if (remaining >= n) {
                buf.position(buf.position() + (int) n);
                return;
            }
            buf.position(buf.limit());
            n -= remaining;
            if (n >= CAPACITY) {
                seek(position() + n);
                return;
            }
            ensure(1);
        }
    }

    void readFully(byte[] dst, int offset, int length) throws IOException {
        int done = 0;
        while (done < length) {
            int chunk = Math.min(length - done, CAPACITY);
            ensure(Math.min(chunk, 1));
            int take = Math.min(chunk, buf.remaining());
            buf.get(dst, offset + done, take);
            done += take;
        }
    }

    byte[] readBytes(int length) throws IOException {
        byte[] out = new byte[length];
        readFully(out, 0, length);
        return out;
    }

    /** Reads a NUL-terminated ASCII header format string. */
    String readNulTerminated() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (;;) {
            int c = u1();
            if (c == 0) {
                return sb.toString();
            }
            sb.append((char) c);
        }
    }

    static String utf8(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
