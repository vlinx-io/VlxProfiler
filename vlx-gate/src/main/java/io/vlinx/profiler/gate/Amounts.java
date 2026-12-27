package io.vlinx.profiler.gate;

import java.util.Locale;

/**
 * Parsing and formatting of threshold amounts.
 *
 * <p>Gate rules accept human-readable limits such as {@code 500ms} or {@code 512MB}, while gate
 * reports format raw nanoseconds and bytes back into human-readable strings.
 *
 * <p>The CLI's {@code CompareCommand.parseAmount} and {@code VlxCli.humanNanos} handle the same
 * conversions, but they are package-private inside {@code vlx-cli}, which builds an uber-JAR that
 * would pull the entire CLI dependency tree into user builds. This class provides a lightweight
 * equivalent for nanoseconds and bytes using the exact same syntax: {@code 1ms}, {@code 500us},
 * {@code 2s}, with plain numbers treated as nanoseconds.
 */
public final class Amounts {

    private static final long MS = 1_000_000L;

    private Amounts() {
    }

    /**
     * Parses duration strings such as {@code 1ms}, {@code 500us}, or {@code 2s} into nanoseconds;
     * plain integers are treated as nanoseconds.
     *
     * @throws IllegalArgumentException if the text cannot be parsed; never falls back to a guessed
     *                                  default when a gate threshold is misconfigured
     */
    public static long parseNanos(String text) {
        String t = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) {
            throw new IllegalArgumentException("Duration limit must not be empty");
        }
        try {
            if (t.endsWith("ms")) {
                return (long) (Double.parseDouble(t.substring(0, t.length() - 2)) * MS);
            }
            if (t.endsWith("us")) {
                return (long) (Double.parseDouble(t.substring(0, t.length() - 2)) * 1000);
            }
            if (t.endsWith("ns")) {
                return (long) Double.parseDouble(t.substring(0, t.length() - 2));
            }
            if (t.endsWith("s")) {
                return (long) (Double.parseDouble(t.substring(0, t.length() - 1)) * 1000 * MS);
            }
            return Long.parseLong(t);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Unrecognized duration: " + text + " (expected e.g. 1ms, 500us, 2s, or raw nanoseconds)");
        }
    }

    /**
     * Parses byte amounts such as {@code 512MB} or {@code 1.5GB} into bytes, or returns plain
     * numbers unchanged.
     *
     * <p>Used for telemetry limits where a single rule syntax covers both byte channels (such as
     * heap usage) and count channels (such as thread count).
     */
    public static long parseBytesOrNumber(String text) {
        String t = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) {
            throw new IllegalArgumentException("Limit must not be empty");
        }
        String[] units = {"kb", "mb", "gb", "tb"};
        for (int i = 0; i < units.length; i++) {
            if (t.endsWith(units[i])) {
                double value = parseDouble(t.substring(0, t.length() - 2), text);
                return (long) (value * Math.pow(1024, i + 1));
            }
        }
        if (t.endsWith("b")) {
            return (long) parseDouble(t.substring(0, t.length() - 1), text);
        }
        return (long) parseDouble(t, text);
    }

    private static double parseDouble(String text, String original) {
        try {
            return Double.parseDouble(text.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Unrecognized limit: " + original + " (expected e.g. 512MB, 1.5GB, or a plain number)");
        }
    }

    /** Formats nanoseconds into a human-readable duration string. */
    public static String humanNanos(long nanos) {
        long abs = Math.abs(nanos);
        if (abs < 1000) {
            return nanos + " ns";
        }
        if (abs < MS) {
            return String.format(Locale.ROOT, "%.1f us", nanos / 1000.0);
        }
        if (abs < 1000 * MS) {
            return String.format(Locale.ROOT, "%.1f ms", nanos / (double) MS);
        }
        return String.format(Locale.ROOT, "%.2f s", nanos / (double) (1000 * MS));
    }

    /** Formats a byte count into a human-readable string (used for heap telemetry channels). */
    public static String humanBytes(long bytes) {
        double v = bytes;
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int i = 0;
        while (Math.abs(v) >= 1024 && i < units.length - 1) {
            v /= 1024;
            i++;
        }
        return i == 0 ? bytes + " B" : String.format(Locale.ROOT, "%.1f %s", v, units[i]);
    }

    /** Formats a percentage with an explicit sign for gate reports. */
    public static String signedPercent(double percent) {
        return String.format(Locale.ROOT, "%+.1f%%", percent);
    }
}
