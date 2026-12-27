package io.vlinx.profiler.snapshot;

/**
 * Decoded string pool. Strings across all snapshot sections are referenced by pool index and
 * resolved back to text here.
 *
 * <p>Index 0 is reserved for the empty string so absent values can be represented uniformly as 0
 * without extra presence flags. Out-of-bounds indices return an empty string rather than throwing,
 * avoiding failing an entire snapshot analysis over a display label from an older or truncated file.
 */
public final class StringPool {

    private final String[] values;

    public StringPool(String[] values) {
        this.values = values;
    }

    public String get(int index) {
        if (index < 0 || index >= values.length) {
            return "";
        }
        return values[index];
    }

    public int size() {
        return values.length;
    }

    public static StringPool empty() {
        return new StringPool(new String[]{""});
    }
}
