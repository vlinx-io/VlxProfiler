package io.vlinx.profiler.agent.probe;

/**
 * Normalizes file paths into path templates by replacing obviously generated or random segments
 * with <code>{}</code>.
 *
 * <pre>
 *   /var/log/app/2026-08-31/access.log      -&gt;  /var/log/app/{}/access.log
 *   /tmp/upload8461930572841.tmp            -&gt;  /tmp/upload{}.tmp
 *   /data/session/3f2504e0-...-0305e82c3301 -&gt;  /data/session/{}
 * </pre>
 *
 * <p><b>Why normalization is required.</b> Over a ten-minute session an application can open tens
 * of thousands of temporary files embedding timestamps or random numbers. Without normalization,
 * every temporary file becomes its own distinct entry in the snapshot string table, obscuring
 * which category of file I/O is actually slow.
 *
 * <p><b>Conservative heuristics</b>, following the same principle as {@link UrlNormalizer}:
 * false positives cost much more than false negatives. Collapsing a meaningful directory name
 * merges unrelated files into one group (incorrect data), whereas missing a random token merely
 * leaves extra templates (noisy but accurate). Only patterns that are almost never human-chosen
 * names are replaced.
 *
 * <p>Writes directly into the caller-supplied {@code char[]} with zero intermediate heap
 * allocations on the hot path.
 */
final class PathNormalizer {

    /** Maximum template length in characters. File paths are much shorter than SQL statements. */
    static final int MAX_LENGTH = 512;

    private static final String PLACEHOLDER = "{}";

    /** Minimum consecutive digits within a segment name to treat as generated (timestamps, epoch millis, random IDs). */
    private static final int DIGIT_RUN = 8;

    /** Minimum consecutive hexadecimal characters within a segment name to treat as generated (hashes, tokens). */
    private static final int HEX_RUN = 16;

    private PathNormalizer() {
    }

    /**
     * Normalizes {@code path} into {@code out}.
     *
     * <p>The input is a raw file path without an operation prefix. Read vs. write operations are
     * distinguished by event type rather than payload prefix, so spaces inside directory names
     * (such as {@code /tmp/8461930572841/My Documents/x.log}) are handled like any other character
     * within a path segment.
     *
     * @return number of characters written into {@code out}
     */
    static int normalize(String path, char[] out) {
        if (path == null) {
            return 0;
        }
        int n = path.length();
        int limit = Math.min(out.length, MAX_LENGTH);
        int o = 0;
        int i = 0;

        // Walk segment by segment. Copy separators verbatim; Windows backslashes are also treated
        // as separators so templates have identical structure across platforms.
        while (i < n && o < limit - PLACEHOLDER.length()) {
            char c = path.charAt(i);
            if (c == '/' || c == '\\') {
                out[o++] = c;
                i++;
                continue;
            }
            int segStart = i;
            while (i < n && path.charAt(i) != '/' && path.charAt(i) != '\\') {
                i++;
            }
            // Here i > segStart is guaranteed because separators were handled above,
            // so the inner loop advanced at least one character.
            int written = writeSegment(path, segStart, i, out, o, limit);
            if (written == o) {
                // Zero characters written for a non-empty segment means the output buffer is full.
                break;
            }
            o = written;
        }
        return o;
    }

    /**
     * Writes a single path segment: replaces the entire segment if it looks generated, or replaces
     * only generated substrings inside the segment name.
     *
     * <p>Stops cleanly when the buffer lacks room and <b>returns the exact output offset reached</b>
     * rather than a sentinel value, ensuring stale characters from a reused thread-local buffer are
     * never included in the returned length.
     *
     * @return output index after writing
     */
    private static int writeSegment(String path, int start, int end, char[] out, int o,
                                    int limit) {
        if (looksRandom(path, start, end)) {
            if (o + PLACEHOLDER.length() > limit) {
                return o;
            }
            PLACEHOLDER.getChars(0, PLACEHOLDER.length(), out, o);
            return o + PLACEHOLDER.length();
        }
        // Whole segment is not purely generated; scan for embedded random runs such as
        // upload8461930572841.tmp where the prefix/extension are meaningful.
        int i = start;
        while (i < end) {
            int runEnd = digitRunEnd(path, i, end);
            if (runEnd < 0) {
                runEnd = hexRunEnd(path, i, end);
            }
            if (runEnd > 0) {
                if (o + PLACEHOLDER.length() > limit) {
                    return o;
                }
                PLACEHOLDER.getChars(0, PLACEHOLDER.length(), out, o);
                o += PLACEHOLDER.length();
                i = runEnd;
                continue;
            }
            if (o >= limit) {
                return o;
            }
            out[o++] = path.charAt(i++);
        }
        return o;
    }

    /**
     * Checks whether a run of at least {@link #DIGIT_RUN} digits starts at {@code i}; returns the
     * exclusive end index if so, or -1 otherwise.
     */
    private static int digitRunEnd(String path, int i, int end) {
        int j = i;
        while (j < end && isDigit(path.charAt(j))) {
            j++;
        }
        return j - i >= DIGIT_RUN ? j : -1;
    }

    private static int hexRunEnd(String path, int i, int end) {
        int j = i;
        while (j < end && isHex(path.charAt(j))) {
            j++;
        }
        // Require at least HEX_RUN hex chars AND at least one digit so ordinary English words
        // composed of letters a-f (such as "acceptedfacade") are not mistaken for hex hashes.
        if (j - i < HEX_RUN) {
            return -1;
        }
        for (int k = i; k < j; k++) {
            if (isDigit(path.charAt(k))) {
                return j;
            }
        }
        return -1;
    }

    /**
     * Checks whether an entire path segment looks machine-generated.
     *
     * <p>Recognizes four shapes: pure digits, digit-and-separator timestamps/dates with enough
     * digits, UUIDs, and long hexadecimal strings containing at least one digit. Mixed alphanumeric
     * names such as {@code v2} or {@code 2024q1} are intentionally preserved.
     */
    private static boolean looksRandom(String path, int start, int end) {
        int len = end - start;
        if (len == 0) {
            return false;
        }
        // Segments consisting solely of digits and separators with enough digits cover daily log
        // directories (2026-08-31) and timestamp directories (20260831_1337). Any letter disqualifies
        // the segment so version directories like v1.2.3 are preserved.
        int digits = 0;
        boolean onlyDigitsAndSeparators = true;
        for (int i = start; i < end; i++) {
            char c = path.charAt(i);
            if (isDigit(c)) {
                digits++;
            } else if (c != '-' && c != '_' && c != '.') {
                onlyDigitsAndSeparators = false;
                break;
            }
        }
        if (onlyDigitsAndSeparators && (digits == len || digits >= 6)) {
            return true;
        }
        if (isUuid(path, start, end)) {
            return true;
        }
        if (len < HEX_RUN) {
            return false;
        }
        boolean sawDigit = false;
        for (int i = start; i < end; i++) {
            char c = path.charAt(i);
            if (!isHex(c)) {
                return false;
            }
            sawDigit |= isDigit(c);
        }
        return sawDigit;
    }

    /** Standard 8-4-4-4-12 hexadecimal UUID. */
    private static boolean isUuid(String path, int start, int end) {
        if (end - start != 36) {
            return false;
        }
        for (int i = 0; i < 36; i++) {
            char c = path.charAt(start + i);
            boolean dashPosition = i == 8 || i == 13 || i == 18 || i == 23;
            if (dashPosition) {
                if (c != '-') {
                    return false;
                }
            } else if (!isHex(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isHex(char c) {
        return isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }
}
