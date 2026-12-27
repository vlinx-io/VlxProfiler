package io.vlinx.profiler.agent.probe;

/**
 * Normalizes a Redis command descriptor into a template by replacing per-user or per-session
 * identifier segments in the key with {@code {}}.
 *
 * <pre>
 *   GET user:12345             -&gt;  GET user:{}
 *   GET user:67890             -&gt;  GET user:{}  (grouped together)
 *   MGET user:1 user:2 user:3  -&gt;  MGET user:{} +2
 * </pre>
 *
 * <p><b>Why normalization is mandatory.</b> Redis keys almost universally follow a
 * {@code namespace:id} pattern. Without normalization, every user or session ID creates a separate
 * template -- easily hundreds of thousands of groups in a short run -- making it impossible to
 * answer which key pattern or operation is slow.
 *
 * <p><b>Command names come first and are never replaced.</b> {@code GET} and {@code SETEX} on the
 * same key have completely different latency profiles and remediation paths, so they must remain in
 * separate groups.
 *
 * <p><b>Colon-delimited segment heuristics.</b> Keys are split on {@code ':'} and each segment is
 * tested with the same conservative rules as {@link UrlNormalizer}: pure numbers, UUIDs, and long
 * hex strings (16+ chars) become {@code {}}, while mixed alphanumeric names ({@code v2},
 * {@code shard3}) and short hex-looking English words ({@code cafe}, {@code added}) are preserved.
 * Under-merging only adds a few templates, whereas over-merging conflates unrelated key spaces.
 *
 * <p>Like {@link SqlNormalizer} and {@link UrlNormalizer}, writes directly into a caller-supplied
 * {@code char[]} buffer without allocating objects on the hot path.
 */
final class RedisKeyNormalizer {

    /**
     * Maximum normalized template length in characters.
     *
     * <p>Although Redis allows keys up to 512 MB, practical keys are short; truncating beyond 512
     * characters retains more than enough prefix context to identify the key namespace.
     */
    static final int MAX_LENGTH = 512;

    private static final String PLACEHOLDER = "{}";

    private RedisKeyNormalizer() {
    }

    /**
     * Normalizes {@code command} into {@code out}.
     *
     * <p>Expects input formatted by {@link RedisProbe} as {@code "<COMMAND> <firstKey>"} (with an
     * optional trailing {@code " +N"} suffix for multi-key commands, e.g. {@code "MGET user:1 +2"}).
     *
     * @return number of characters written into {@code out}
     */
    static int normalize(String command, char[] out) {
        if (command == null) {
            return 0;
        }
        int n = command.length();
        int limit = Math.min(out.length, MAX_LENGTH);
        int o = 0;
        int i = 0;

        // Copy the command name verbatim up to the first space.
        while (i < n && command.charAt(i) != ' ' && o < limit) {
            out[o++] = command.charAt(i++);
        }
        if (i >= n) {
            return o;   // Command without a key (e.g. PING, FLUSHDB)
        }
        out[o++] = command.charAt(i++);   // Copy the separating space

        // Key portion: inspect colon-separated segments one by one.
        // A trailing " +N" suffix is the batch key count appended by RedisProbe rather than part
        // of the key; copy it verbatim once a space is encountered.
        while (i < n && o < limit - PLACEHOLDER.length()) {
            char c = command.charAt(i);
            if (c == ' ') {
                // Reached " +N" suffix; copy the remainder verbatim
                while (i < n && o < limit) {
                    out[o++] = command.charAt(i++);
                }
                break;
            }
            if (c == ':') {
                out[o++] = ':';
                i++;
                continue;
            }
            int segStart = i;
            while (i < n && command.charAt(i) != ':' && command.charAt(i) != ' ') {
                i++;
            }
            int segLen = i - segStart;
            if (segLen == 0) {
                continue;
            }
            if (looksLikeIdentifier(command, segStart, i)) {
                if (o + PLACEHOLDER.length() > limit) {
                    break;
                }
                PLACEHOLDER.getChars(0, PLACEHOLDER.length(), out, o);
                o += PLACEHOLDER.length();
            } else {
                if (o + segLen > limit) {
                    break;
                }
                command.getChars(segStart, i, out, o);
                o += segLen;
            }
        }
        return o;
    }

    /**
     * Checks whether a key segment looks like a dynamic identifier rather than a static namespace.
     *
     * <p>Recognizes three shapes that virtually never serve as static namespace names:
     *
     * <ul>
     *   <li>Pure decimal digits (e.g. {@code 12345} in {@code user:12345})</li>
     *   <li>Standard 36-character UUIDs (e.g. {@code session:3f2504e0-4f89-11d3-9a0c-0305e82c3301})</li>
     *   <li>Long hexadecimal strings of at least 16 characters (tokens and hashes)</li>
     * </ul>
     *
     * <p>Deliberately excludes mixed alphanumeric segments ({@code v2}, {@code shard3}) and short
     * hex strings that collide with ordinary English words ({@code cafe}, {@code added}).
     */
    private static boolean looksLikeIdentifier(String key, int start, int end) {
        int len = end - start;
        if (len == 0) {
            return false;
        }
        boolean allDigits = true;
        for (int i = start; i < end; i++) {
            if (!isDigit(key.charAt(i))) {
                allDigits = false;
                break;
            }
        }
        if (allDigits) {
            return true;
        }
        if (isUuid(key, start, end)) {
            return true;
        }
        return len >= 16 && isAllHex(key, start, end);
    }

    /** Standard 8-4-4-4-12 hexadecimal UUID format. */
    private static boolean isUuid(String key, int start, int end) {
        if (end - start != 36) {
            return false;
        }
        for (int i = 0; i < 36; i++) {
            char c = key.charAt(start + i);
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

    private static boolean isAllHex(String key, int start, int end) {
        for (int i = start; i < end; i++) {
            if (!isHex(key.charAt(i))) {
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
