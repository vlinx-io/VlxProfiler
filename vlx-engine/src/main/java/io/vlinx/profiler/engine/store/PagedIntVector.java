package io.vlinx.profiler.engine.store;

import java.nio.ByteBuffer;
import java.nio.file.Path;

/** Disk-backed paged {@code int} vector; page management lives in {@link PagedVector}. */
public final class PagedIntVector extends PagedVector implements IntVector {

    /** 16,384 ints per 64 KB page. */
    private static final int SHIFT = 14;
    private static final int MASK = (1 << SHIFT) - 1;

    private final long length;

    PagedIntVector(PageCache cache, AccessHint hint, Path dir, String name, long length) {
        super(cache, hint, dir, name, length * 4);
        this.length = length;
    }

    @Override
    public long length() {
        return length;
    }

    @Override
    public int get(long index) {
        ByteBuffer buf = page(index >>> SHIFT);
        return buf.getInt((int) (index & MASK) << 2);
    }

    @Override
    public void set(long index, int value) {
        ByteBuffer buf = page(index >>> SHIFT);
        buf.putInt((int) (index & MASK) << 2, value);
        touchDirty();
    }

    @Override
    public void increment(long index) {
        ByteBuffer buf = page(index >>> SHIFT);
        int offset = (int) (index & MASK) << 2;
        buf.putInt(offset, buf.getInt(offset) + 1);
        touchDirty();
    }

    @Override
    public void fill(int value) {
        fillPattern((value & 0xFFFFFFFFL) | ((long) value << 32));
    }
}
