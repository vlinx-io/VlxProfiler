package io.vlinx.profiler.engine.store;

import java.nio.ByteBuffer;
import java.nio.file.Path;

/** Disk-backed paged {@code long} vector; page management lives in {@link PagedVector}. */
public final class PagedLongVector extends PagedVector implements LongVector {

    /** 8,192 longs per 64 KB page. */
    private static final int SHIFT = 13;
    private static final int MASK = (1 << SHIFT) - 1;

    private final long length;

    PagedLongVector(PageCache cache, AccessHint hint, Path dir, String name, long length) {
        super(cache, hint, dir, name, length * 8);
        this.length = length;
    }

    @Override
    public long length() {
        return length;
    }

    @Override
    public long get(long index) {
        ByteBuffer buf = page(index >>> SHIFT);
        return buf.getLong((int) (index & MASK) << 3);
    }

    @Override
    public void set(long index, long value) {
        ByteBuffer buf = page(index >>> SHIFT);
        buf.putLong((int) (index & MASK) << 3, value);
        touchDirty();
    }

    @Override
    public void add(long index, long delta) {
        ByteBuffer buf = page(index >>> SHIFT);
        int offset = (int) (index & MASK) << 3;
        buf.putLong(offset, buf.getLong(offset) + delta);
        touchDirty();
    }

    @Override
    public void fill(long value) {
        fillPattern(value);
    }
}
