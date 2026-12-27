package io.vlinx.profiler.engine;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Fast fingerprint of a snapshot file used to validate on-disk analysis caches (such as
 * {@link DominatorTreeCache}).
 *
 * <h2>Components</h2>
 *
 * <ul>
 *   <li><b>File size:</b> rejects any modification that alters byte length.</li>
 *   <li><b>Last-modified timestamp:</b> catches re-exports or overwrites in place.</li>
 *   <li><b>Sampled content hash:</b> guards against same-size replacements with preserved timestamps.</li>
 * </ul>
 *
 * <h2>Windowed Content Hashing</h2>
 *
 * <p>Hashing a multi-gigabyte snapshot end-to-end would take seconds and defeat the purpose of
 * caching. Files up to 64 MB are hashed completely; larger files sample 256 evenly spaced 64 KB
 * windows (16 MB total, typically tens of milliseconds), aligning the final window to the end of
 * the file where the snapshot section directory resides.
 *
 * <p>Window count and size are fixed constants; changing them requires incrementing
 * {@link DominatorTreeCache#FORMAT_VERSION} so existing cache headers invalidate cleanly.
 */
public record SnapshotFingerprint(long sizeBytes, long lastModifiedMillis, long contentHash) {

    /** Files up to this threshold (64 MB) are hashed completely. */
    private static final long FULL_HASH_LIMIT = 64L << 20;
    /** Sampling window size (64 KB) for large files. */
    private static final int WINDOW_BYTES = 64 << 10;
    /** Number of sampled windows (256 * 64 KB = 16 MB total) for large files. */
    private static final int WINDOW_COUNT = 256;

    private static final long PRIME = 0x9E3779B97F4A7C15L;

    public static SnapshotFingerprint of(Path file) throws IOException {
        long size = Files.size(file);
        long mtime = Files.getLastModifiedTime(file).toMillis();
        return new SnapshotFingerprint(size, mtime, contentHash(file, size));
    }

    private static long contentHash(Path file, long size) throws IOException {
        long h = mix(size);
        ByteBuffer buf = ByteBuffer.allocate(WINDOW_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            if (size <= FULL_HASH_LIMIT) {
                long position = 0;
                while (position < size) {
                    h = hashWindow(ch, buf, position, h);
                    position += WINDOW_BYTES;
                }
                return h;
            }
            // Evenly spaced windows from start to end, with the last window flush against EOF
            // where the snapshot section index is written.
            long span = size - WINDOW_BYTES;
            for (int i = 0; i < WINDOW_COUNT; i++) {
                long position = span * i / (WINDOW_COUNT - 1);
                h = hashWindow(ch, buf, position, h);
            }
        }
        return h;
    }

    private static long hashWindow(FileChannel ch, ByteBuffer buf, long position, long seed)
            throws IOException {
        buf.clear();
        int read = 0;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, position + read);
            if (n < 0) {
                break;
            }
            read += n;
        }
        long h = mix(seed ^ position);
        buf.flip();
        while (buf.remaining() >= 8) {
            h = mix(h ^ buf.getLong());
        }
        while (buf.hasRemaining()) {
            h = mix(h ^ (buf.get() & 0xFFL));
        }
        return mix(h ^ read);
    }

    /** SplitMix64 mixing function for fast avalanche diffusion. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z = z ^ (z >>> 31);
        return z * PRIME;
    }

    /** Compact 16-hex-char identifier suitable for cache directory names and logs. */
    public String shortId() {
        return String.format("%016x", contentHash ^ sizeBytes);
    }
}
