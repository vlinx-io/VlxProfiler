package io.vlinx.profiler.snapshot;

import java.util.Arrays;

/**
 * Telemetry time-series data stored per channel (heap usage, thread counts, CPU load, etc.).
 *
 * <p>Each channel holds two parallel arrays of equal length: timestamps and values. On disk they
 * are delta-encoded; in memory they are already decoded to absolute values.
 */
public final class TelemetrySeries {

    private final int[] channels;
    private final long[][] times;
    private final long[][] values;

    public TelemetrySeries(int[] channels, long[][] times, long[][] values) {
        this.channels = channels;
        this.times = times;
        this.values = values;
    }

    public static TelemetrySeries empty() {
        return new TelemetrySeries(new int[0], new long[0][], new long[0][]);
    }

    /** Channel IDs present in this snapshot; see {@code VlxFormat.TELEMETRY_*}. */
    public int[] channels() {
        return Arrays.copyOf(channels, channels.length);
    }

    public boolean hasChannel(int channelId) {
        return indexOf(channelId) >= 0;
    }

    /** Timestamps in nanoseconds for {@code channelId}, or an empty array if absent. */
    public long[] timesOf(int channelId) {
        int i = indexOf(channelId);
        return i < 0 ? new long[0] : times[i];
    }

    public long[] valuesOf(int channelId) {
        int i = indexOf(channelId);
        return i < 0 ? new long[0] : values[i];
    }

    public int pointCount(int channelId) {
        int i = indexOf(channelId);
        return i < 0 ? 0 : times[i].length;
    }

    /**
     * Returns the value at {@code timeNanos} using step-hold lookup (the latest sample at or
     * before {@code timeNanos}) without linear interpolation.
     *
     * <p>Omitting interpolation is deliberate: telemetry points are discrete samples, and
     * interpolated midpoints create false precision. Returns {@code defaultValue} if the channel
     * does not exist or has no sample at or before {@code timeNanos}.
     */
    public long valueAt(int channelId, long timeNanos, long defaultValue) {
        int i = indexOf(channelId);
        if (i < 0 || times[i].length == 0) {
            return defaultValue;
        }
        long[] ts = times[i];
        int pos = Arrays.binarySearch(ts, timeNanos);
        if (pos >= 0) {
            return values[i][pos];
        }
        int insert = -pos - 1;
        if (insert == 0) {
            return defaultValue;
        }
        return values[i][insert - 1];
    }

    /** Maximum value recorded on {@code channelId}, used for chart Y-axis scaling. */
    public long maxOf(int channelId) {
        long[] vs = valuesOf(channelId);
        long max = Long.MIN_VALUE;
        for (long v : vs) {
            if (v > max) {
                max = v;
            }
        }
        return vs.length == 0 ? 0 : max;
    }

    private int indexOf(int channelId) {
        for (int i = 0; i < channels.length; i++) {
            if (channels[i] == channelId) {
                return i;
            }
        }
        return -1;
    }
}
