package io.vlinx.profiler.engine.diagnosis;

/**
 * A single raw fact supporting a diagnostic {@link Conclusion}.
 *
 * <p>Evidence exists so users can verify conclusions independently. A bare claim like "you have an
 * N+1 query issue" cannot be audited, whereas "this SQL executed 50 times taking 120.0 ms inside a
 * single {@code GET /orders/{}} request" can be checked directly against code and probe logs.
 *
 * <p>Evidence entries always record raw facts read from the snapshot (SQL template, endpoint,
 * count, duration) rather than subjective judgments, which belong in {@link Conclusion#title()} and
 * {@link Conclusion#detail()}.
 *
 * @param label concise fact label
 * @param value formatted human-readable value
 */
public record Evidence(String label, String value) {

    public static Evidence of(String label, String value) {
        return new Evidence(label, value);
    }

    public static Evidence of(String label, long value) {
        return new Evidence(label, String.format(java.util.Locale.ROOT, "%,d", value));
    }

    /** Formats a duration in nanoseconds using an appropriate human-readable unit. */
    public static Evidence duration(String label, long nanos) {
        return new Evidence(label, formatNanos(nanos));
    }

    /** Formats a ratio in {@code [0, 1]} (or higher) as a percentage string. */
    public static Evidence percent(String label, double ratio) {
        return new Evidence(label, formatPercent(ratio));
    }

    /** Canonical human-readable formatter for nanosecond durations across diagnostics. */
    public static String formatNanos(long nanos) {
        if (nanos < 1_000) {
            return nanos + " ns";
        }
        if (nanos < 1_000_000) {
            return String.format(java.util.Locale.ROOT, "%.1f us", nanos / 1e3);
        }
        if (nanos < 1_000_000_000L) {
            return String.format(java.util.Locale.ROOT, "%.1f ms", nanos / 1e6);
        }
        return String.format(java.util.Locale.ROOT, "%.2f s", nanos / 1e9);
    }

    /** Canonical percentage formatter for ratios. */
    public static String formatPercent(double ratio) {
        return String.format(java.util.Locale.ROOT, "%.1f%%", ratio * 100);
    }

    /** Canonical human-readable byte formatter across diagnostics. */
    public static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
        }
        return String.format(java.util.Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
