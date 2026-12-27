package io.vlinx.profiler.snapshot.phd;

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
 * Buffered sequential reader for big-endian PHD files supporting repositioning between passes.
 *
 * <p>Conversion runs in two passes (pass 1 assigns dense object IDs, pass 2 resolves forward
 * reference targets), requiring {@link #seek(long)} back to the header. Unlike {@code HprofInput},
 * no {@code skip(long)} method is provided because PHD records carry no byte-length prefix and must
 * always be decoded field by field.
 */
final class PhdInput implements Closeable {

    private static final int CAPACITY = 1 << 20;

    private final FileChannel channel;
    private final long fileSize;
    private final ByteBuffer buf;
    /** File offset corresponding to index 0 of {@link #buf}. */
    private long bufFileStart;

    /** Machine word width in bytes declared by {@link PhdTags#FLAG_64BIT} in the PHD header. */
    private int wordSize = 8;

    PhdInput(Path path) throws IOException {
        this.channel = FileChannel.open(path, StandardOpenOption.READ);
        this.fileSize = channel.size();
        this.buf = ByteBuffer.allocate(CAPACITY).order(ByteOrder.BIG_ENDIAN);
        this.buf.limit(0);
        this.bufFileStart = 0;
    }

    void setWordSize(int wordSize) {
        this.wordSize = wordSize;
    }

    long fileSize() {
        return fileSize;
    }

    /** File offset of the next byte to be read, included in diagnostic format error messages. */
    long position() {
        return bufFileStart + buf.position();
    }

    void seek(long offset) {
        bufFileStart = offset;
        buf.position(0);
        buf.limit(0);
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
            throw new SnapshotFormatException("Unexpected end of PHD file at offset " + unreadStart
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

    int i4() throws IOException {
        ensure(4);
        return buf.getInt();
    }

    long i8() throws IOException {
        ensure(8);
        return buf.getLong();
    }

    /**
     * Reads a signed integer of width {@code widthCode} (0 = byte, 1 = short, 2 = int, 3 = long).
     *
     * <p>Both address gaps and reference deltas are signed because heap segments in PHD dumps are
     * not strictly monotonic by address.
     */
    long signed(int widthCode) throws IOException {
        switch (widthCode) {
            case 0:
                ensure(1);
                return buf.get();
            case 1:
                ensure(2);
                return buf.getShort();
            case 2:
                return i4();
            default:
                return i8();
        }
    }

    /** Reads a machine word (4 or 8 bytes as declared in the PHD header) used for class addresses. */
    long word() throws IOException {
        return wordSize == 8 ? i8() : (i4() & 0xFFFFFFFFL);
    }

    /** Reads a 2-byte unsigned length followed by that many UTF-8 bytes. */
    String utf() throws IOException {
        int length = u2();
        byte[] bytes = new byte[length];
        int done = 0;
        while (done < length) {
            ensure(1);
            int take = Math.min(length - done, buf.remaining());
            buf.get(bytes, done, take);
            done += take;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
