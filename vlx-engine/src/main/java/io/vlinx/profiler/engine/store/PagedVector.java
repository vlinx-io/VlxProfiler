package io.vlinx.profiler.engine.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/**
 * Common base for disk-backed vectors: a temporary file paired with a page-index-to-cache-slot table.
 *
 * <p>Subclasses only translate element indices by element width; page loading, eviction, and
 * write-back are handled entirely here and in {@link PageCache}.
 *
 * <h2>Three performance-critical details</h2>
 *
 * <ul>
 *   <li><b>Single-entry last-page cache.</b> Sequential scans touch the same page tens of thousands
 *       of times in a row. When the page index has not changed, the cached buffer is returned directly
 *       without a page-table lookup or LRU list update, keeping sequential scan throughput close to
 *       a raw primitive array.</li>
 *   <li><b>Direct-indexed array page table instead of a hash table.</b> Page indices are contiguous
 *       zero-based integers, so a plain {@code int[]} suffices -- even a multi-hundred-megabyte vector
 *       has only a few thousand pages.</li>
 *   <li><b>Skip disk reads for unwritten pages.</b> Newly allocated vectors are zero-initialized; on a
 *       page miss for an unmaterialized page, zeroing the buffer directly avoids reading an unwritten
 *       file region. {@code fill(0)} on a fresh vector is therefore a no-op.</li>
 * </ul>
 *
 * <p>The backing temporary file is opened with {@link StandardOpenOption#DELETE_ON_CLOSE}. On Unix-like
 * systems the JDK unlinks the directory entry immediately after opening, keeping the file alive solely
 * via the open file descriptor -- even a {@code kill -9} leaves no orphan files behind, and {@code ls}
 * will not list the file while it is in use. The spill directory is chosen by {@link WorkArrays}.
 */
abstract class PagedVector {

    private final PageCache cache;
    private AccessHint hint;
    private final Path file;
    private final FileChannel channel;

    /** Page index -> cache slot, or -1 if not currently resident in cache. */
    private final int[] pageSlot;
    /** Bitset of pages written to the backing file at least once; unwritten pages read as zero without disk I/O. */
    private final long[] materialized;

    /** Last accessed page for the fast path, or -1 if none. */
    private long cachedPageIndex = -1;
    private ByteBuffer cachedBuffer;
    private int cachedSlot = -1;

    private boolean closed;

    PagedVector(PageCache cache, AccessHint hint, Path dir, String name, long byteLength) {
        this.cache = cache;
        this.hint = hint;
        long pages = (byteLength + PageCache.PAGE_BYTES - 1) / PageCache.PAGE_BYTES;
        if (pages > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Vector too large: requires " + pages + " pages");
        }
        this.pageSlot = new int[(int) pages];
        Arrays.fill(pageSlot, -1);
        this.materialized = new long[(int) ((pages + 63) >>> 6)];
        try {
            this.file = Files.createTempFile(dir, "vlx-" + name + "-", ".arr");
            this.channel = FileChannel.open(file,
                    StandardOpenOption.READ, StandardOpenOption.WRITE,
                    StandardOpenOption.SPARSE, StandardOpenOption.DELETE_ON_CLOSE);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create temporary spill file for vector: " + name, e);
        }
    }

    public final void hint(AccessHint hint) {
        this.hint = hint;
    }

    /** Returns the buffer for the given page. Every read and write goes through this single-branch fast path. */
    final ByteBuffer page(long pageIndex) {
        if (pageIndex == cachedPageIndex) {
            return cachedBuffer;
        }
        return slowPage(pageIndex);
    }

    private ByteBuffer slowPage(long pageIndex) {
        // Reconcile with the cache budget before consulting the page table. The order matters:
        // shrinking the cache mutates pageSlot, so looking up the slot beforehand could yield a stale index.
        cache.syncLimitIfStale();
        int idx = (int) pageIndex;
        int slot = pageSlot[idx];
        ByteBuffer buf;
        if (slot >= 0) {
            buf = cache.hit(slot);
        } else {
            slot = cache.load(this, pageIndex, hint);
            pageSlot[idx] = slot;
            buf = cache.bufferOf(slot);
        }
        cachedPageIndex = pageIndex;
        cachedBuffer = buf;
        cachedSlot = slot;
        return buf;
    }

    /** Marks the most recently accessed page dirty so it will be written back before eviction. */
    final void touchDirty() {
        cache.dirty[cachedSlot] = true;
    }

    // ---------------- Page cache callbacks ----------------

    final void readPage(long pageIndex, ByteBuffer buf) {
        buf.clear();
        int idx = (int) pageIndex;
        if ((materialized[idx >>> 6] & (1L << (idx & 63))) == 0) {
            buf.put(ZERO_PAGE, 0, PageCache.PAGE_BYTES);
            buf.clear();
            return;
        }
        long position = pageIndex * PageCache.PAGE_BYTES;
        try {
            while (buf.hasRemaining()) {
                int read = channel.read(buf, position + buf.position());
                if (read < 0) {
                    break;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read disk-backed vector: " + file, e);
        }
        // Zero-pad any trailing bytes if the end of the file falls short of a full page.
        while (buf.hasRemaining()) {
            buf.put((byte) 0);
        }
        buf.clear();
    }

    final void writePage(long pageIndex, ByteBuffer buf) {
        buf.clear();
        long position = pageIndex * PageCache.PAGE_BYTES;
        try {
            while (buf.hasRemaining()) {
                channel.write(buf, position + buf.position());
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write disk-backed vector: " + file, e);
        }
        buf.clear();
        int idx = (int) pageIndex;
        materialized[idx >>> 6] |= 1L << (idx & 63);
    }

    /** Updates slot references when cache shrinking relocates a resident page to another slot without changing its content. */
    final void pageMoved(long pageIndex, int newSlot, ByteBuffer newBuffer) {
        pageSlot[(int) pageIndex] = newSlot;
        if (cachedPageIndex == pageIndex) {
            cachedSlot = newSlot;
            cachedBuffer = newBuffer;
        }
    }

    final void pageEvicted(long pageIndex) {
        pageSlot[(int) pageIndex] = -1;
        if (cachedPageIndex == pageIndex) {
            cachedPageIndex = -1;
            cachedBuffer = null;
            cachedSlot = -1;
        }
    }

    // ---------------- Bulk fill ----------------

    /**
     * Fills the entire vector with a repeating 8-byte bit pattern.
     *
     * <p>Bypasses the page cache and writes sequentially directly to the file: filling a 400 MB vector
     * touches thousands of pages, and routing through the cache would thrash it by evicting and writing
     * back page by page, turning sequential I/O into scattered writes.
     *
     * @param pattern 8-byte bit pattern repeated across every 64-bit word
     */
    final void fillPattern(long pattern) {
        cache.releaseVector(this, false);
        Arrays.fill(pageSlot, -1);
        cachedPageIndex = -1;
        cachedBuffer = null;
        cachedSlot = -1;
        if (pattern == 0) {
            // Unmaterialized pages already read as zero, whereas previously written pages must be overwritten on disk.
            boolean anyMaterialized = false;
            for (long word : materialized) {
                if (word != 0) {
                    anyMaterialized = true;
                    break;
                }
            }
            if (!anyMaterialized) {
                return;
            }
        }
        ByteBuffer template = ByteBuffer.allocateDirect(PageCache.PAGE_BYTES)
                .order(java.nio.ByteOrder.nativeOrder());
        for (int i = 0; i < PageCache.PAGE_BYTES; i += 8) {
            template.putLong(i, pattern);
        }
        try {
            for (int p = 0; p < pageSlot.length; p++) {
                template.clear();
                long position = (long) p * PageCache.PAGE_BYTES;
                while (template.hasRemaining()) {
                    channel.write(template, position + template.position());
                }
                materialized[p >>> 6] |= 1L << (p & 63);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to fill disk-backed vector: " + file, e);
        }
    }

    public final void close() {
        if (closed) {
            return;
        }
        closed = true;
        cache.releaseVector(this, false);
        cachedPageIndex = -1;
        cachedBuffer = null;
        cachedSlot = -1;
        try {
            channel.close();   // DELETE_ON_CLOSE removes the backing file when closed
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to close disk-backed vector: " + file, e);
        }
    }

    /** Returns the number of bytes occupied by this vector on disk. */
    public final long diskBytes() {
        try {
            return channel.size();
        } catch (IOException e) {
            return 0;
        }
    }

    private static final byte[] ZERO_PAGE = new byte[PageCache.PAGE_BYTES];
}
