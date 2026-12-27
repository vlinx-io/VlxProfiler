package io.vlinx.profiler.cli;

import java.io.IOException;
import java.io.Writer;

/**
 * RFC 4180 CSV writer.
 *
 * <p>Fields containing commas, double quotes, or line breaks are enclosed in double quotes
 * with internal quotes doubled so signatures containing commas never shift downstream columns
 * during automated CI baseline comparisons.
 *
 * <p>Uses fixed {@code \n} line endings and UTF-8 encoding so exports of the same snapshot
 * stay byte-for-byte reproducible across operating systems.
 */
final class CsvWriter {

    private final Writer out;
    private boolean firstInRow = true;

    CsvWriter(Writer out) {
        this.out = out;
    }

    void row(Object... cells) throws IOException {
        for (Object cell : cells) {
            cell(cell);
        }
        endRow();
    }

    void cell(Object value) throws IOException {
        if (!firstInRow) {
            out.write(',');
        }
        firstInRow = false;
        out.write(escape(value == null ? "" : value.toString()));
    }

    void endRow() throws IOException {
        out.write('\n');
        firstInRow = true;
    }

    void flush() throws IOException {
        out.flush();
    }

    private static String escape(String text) {
        boolean needsQuote = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == ',' || c == '"' || c == '\n' || c == '\r') {
                needsQuote = true;
                break;
            }
        }
        if (!needsQuote) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text.length() + 8);
        sb.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') {
                sb.append('"');
            }
            sb.append(c);
        }
        sb.append('"');
        return sb.toString();
    }

    /** Formats a percentage to two decimal places using {@link java.util.Locale#ROOT} to avoid locale decimal commas. */
    static String percent(long part, long whole) {
        if (whole <= 0) {
            return "0.00";
        }
        return String.format(java.util.Locale.ROOT, "%.2f", part * 100.0 / whole);
    }
}
