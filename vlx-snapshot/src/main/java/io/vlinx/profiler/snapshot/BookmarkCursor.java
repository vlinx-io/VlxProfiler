package io.vlinx.profiler.snapshot;

/**
 * Cursor over timeline bookmarks.
 *
 * <p>A bookmark marks a point in time during recording with a descriptive label. Trigger
 * actions ({@code addBookmark}) and manual actions during a Live Session create bookmarks to
 * correlate inflection points on telemetry charts with application events (for example, marking
 * when a batch import started).
 *
 * <p>Bookmark timestamps are stored as absolute offsets rather than delta-encoded values
 * because bookmark counts are small and avoiding an extra delta convention keeps readers and
 * writers simpler.
 */
public final class BookmarkCursor {

    /** Bit 0: render as a dashed line (for example, distinguishing automatic vs. manual bookmarks). */
    public static final int FLAG_DASHED = 1;

    private final StringPool strings;
    private final long[] timeNanos;
    private final int[] nameIdx;
    private final int[] color;
    private final int[] flags;
    private int index = -1;

    public BookmarkCursor(StringPool strings, long[] timeNanos, int[] nameIdx,
                          int[] color, int[] flags) {
        this.strings = strings;
        this.timeNanos = timeNanos;
        this.nameIdx = nameIdx;
        this.color = color;
        this.flags = flags;
    }

    public static BookmarkCursor empty(StringPool strings) {
        return new BookmarkCursor(strings, new long[0], new int[0], new int[0], new int[0]);
    }

    public int count() {
        return timeNanos.length;
    }

    public boolean next() {
        return ++index < timeNanos.length;
    }

    public void reset() {
        index = -1;
    }

    public long timeNanos() {
        return timeNanos[index];
    }

    public String name() {
        return strings.get(nameIdx[index]);
    }

    /** RGB color as {@code 0xRRGGBB}. */
    public int color() {
        return color[index];
    }

    /** CSS hex color formatted as {@code #rrggbb}. */
    public String colorHex() {
        return String.format("#%06x", color[index] & 0xFFFFFF);
    }

    public int flags() {
        return flags[index];
    }

    public boolean isDashed() {
        return (flags[index] & FLAG_DASHED) != 0;
    }
}
