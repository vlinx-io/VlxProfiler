package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.TelemetrySeries;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Multi-snapshot Telemetries comparator.
 *
 * <p>Because snapshots span different recording windows and durations, overlaying raw time-series
 * curves on a shared timestamp axis is meaningless. Instead, each snapshot's channel series is
 * summarized into scalar measures ({@code min}, {@code max}, {@code avg}, {@code first},
 * {@code last}) plotted across snapshots in order, supporting comparisons across two or more
 * snapshots simultaneously.
 */
public final class TelemetryComparator {

    private TelemetryComparator() {
    }

    /**
     * Summary statistics for a single telemetry channel within one snapshot.
     *
     * @param present    whether the snapshot recorded this channel (distinguishing unrecorded from {@code 0})
     * @param pointCount number of data points in the series
     */
    public record Stat(boolean present, int pointCount,
                       long min, long max, long avg, long first, long last) {

        /** Placeholder for a channel not recorded in a snapshot. */
        public static Stat absent() {
            return new Stat(false, 0, 0, 0, 0, 0, 0);
        }

        /** Selects the value for {@code measure}. */
        public long by(Measure measure) {
            return switch (measure) {
                case MIN -> min;
                case MAX -> max;
                case AVG -> avg;
                case FIRST -> first;
                case LAST -> last;
            };
        }
    }

    /** Scalar summary measure reducing a telemetry time series to a single value. */
    public enum Measure {
        MIN, MAX, AVG, FIRST, LAST;

        public static Measure parse(String text, Measure defaultValue) {
            if (text == null || text.isEmpty()) {
                return defaultValue;
            }
            return switch (text) {
                case "min" -> MIN;
                case "max" -> MAX;
                case "avg" -> AVG;
                case "first" -> FIRST;
                case "last" -> LAST;
                default -> throw new IllegalArgumentException(
                        "Measure must be min, max, avg, first, or last, got: " + text);
            };
        }

        public String lowerName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * Per-channel summary across an ordered list of snapshots, using {@link Stat#absent()} where a
     * snapshot lacks the channel.
     */
    public record ChannelComparison(int channelId, List<Stat> stats) {

        /** Returns {@code true} if at least one snapshot recorded this channel. */
        public boolean anyPresent() {
            for (Stat s : stats) {
                if (s.present()) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Compares telemetry channels across multiple snapshots.
     *
     * @param series   ordered telemetry series per snapshot
     * @param channels channel IDs to include, or {@code null}/empty to include all observed channels
     * @return channel comparisons ordered by ascending channel ID, omitting channels absent everywhere
     */
    public static List<ChannelComparison> compare(List<TelemetrySeries> series, int[] channels) {
        Set<Integer> wanted = new LinkedHashSet<>();
        if (channels != null && channels.length > 0) {
            for (int c : channels) {
                wanted.add(c);
            }
        } else {
            for (TelemetrySeries s : series) {
                for (int c : s.channels()) {
                    wanted.add(c);
                }
            }
        }

        List<Integer> sorted = new ArrayList<>(wanted);
        sorted.sort(Integer::compare);

        List<ChannelComparison> out = new ArrayList<>(sorted.size());
        for (int channel : sorted) {
            List<Stat> stats = new ArrayList<>(series.size());
            for (TelemetrySeries s : series) {
                stats.add(statOf(s, channel));
            }
            ChannelComparison comparison = new ChannelComparison(channel, List.copyOf(stats));
            if (comparison.anyPresent()) {
                out.add(comparison);
            }
        }
        return out;
    }

    private static Stat statOf(TelemetrySeries series, int channel) {
        if (!series.hasChannel(channel)) {
            return Stat.absent();
        }
        long[] values = series.valuesOf(channel);
        if (values.length == 0) {
            // Channel was registered with zero samples; still mark present with pointCount == 0.
            return new Stat(true, 0, 0, 0, 0, 0, 0);
        }
        long min = values[0];
        long max = values[0];
        long sum = 0;
        for (long v : values) {
            if (v < min) {
                min = v;
            }
            if (v > max) {
                max = v;
            }
            sum += v;
        }
        long avg = sum / values.length;
        return new Stat(true, values.length, min, max, avg, values[0], values[values.length - 1]);
    }
}
