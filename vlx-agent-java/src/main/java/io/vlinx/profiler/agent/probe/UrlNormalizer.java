package io.vlinx.profiler.agent.probe;

/**
 * Normalizes a request URL into an endpoint template by replacing parameter-like path segments
 * with {@code {}} and stripping the query string and fragment.
 *
 * <pre>
 *   GET /user/123/order/456    -> GET /user/{}/order/{}
 *   GET /user/124/order/999    -> GET /user/{}/order/{} (grouped together)
 *   GET /orders?page=2&amp;size=20 -> GET /orders
 * </pre>
 *
 * <p><b>Why normalization is required.</b> Without normalization, every user ID becomes a
 * separate endpoint bucket. Ten minutes of traffic can produce tens of thousands of distinct
 * keys, turning latency ranking into noise instead of answering which endpoint is slow.
 *
 * <p><b>Conservative heuristics.</b> Unlike SQL, where literals are defined by grammar, URLs
 * have no syntactic boundary between static route segments and path parameters: {@code 123} in
 * {@code /user/123} is an ID, whereas {@code v2} in {@code /api/v2/orders} is part of the route.
 * Because false positives merge two distinct endpoints into one bucket while false negatives
 * merely leave extra templates, only segments that are almost never static route names are
 * replaced: pure digits, UUIDs, and long hexadecimal strings. Ambiguous segments are kept as-is.
 */
final class UrlNormalizer {

    /** Maximum normalized template length. URLs are much shorter than SQL statements. */
    static final int MAX_LENGTH = 512;

    private static final String PLACEHOLDER = "{}";

    private UrlNormalizer() {
    }

    /**
     * Normalizes {@code url} into {@code out}.
     *
     * <p>An optional HTTP method prefix such as {@code "GET /user/123"} is preserved verbatim
     * so that {@code GET /orders} and {@code POST /orders} remain separate endpoints.
     *
     * @return number of characters written to {@code out}
     */
    static int normalize(String url, char[] out) {
        if (url == null) {
            return 0;
        }
        int n = url.length();
        // Strip query string (?page=2 and ?page=3 hit the same endpoint) and fragment (#).
        int end = n;
        for (int i = 0; i < n; i++) {
            char c = url.charAt(i);
            if (c == '?' || c == '#') {
                end = i;
                break;
            }
        }

        int o = 0;
        int i = 0;
        int limit = Math.min(out.length, MAX_LENGTH);
        while (i < end && o < limit - PLACEHOLDER.length()) {
            char c = url.charAt(i);
            // Copy characters outside path segments (HTTP method, spaces) verbatim.
            if (c != '/') {
                out[o++] = c;
                i++;
                continue;
            }
            out[o++] = '/';
            i++;
            int segStart = i;
            while (i < end && url.charAt(i) != '/') {
                i++;
            }
            int segLen = i - segStart;
            if (segLen == 0) {
                continue;
            }
            if (looksLikeParameter(url, segStart, i)) {
                if (o + PLACEHOLDER.length() > limit) {
                    break;
                }
                PLACEHOLDER.getChars(0, PLACEHOLDER.length(), out, o);
                o += PLACEHOLDER.length();
            } else {
                if (o + segLen > limit) {
                    break;
                }
                url.getChars(segStart, i, out, o);
                o += segLen;
            }
        }
        // Strip trailing slash so /orders and /orders/ normalize to the same endpoint.
        if (o > 1 && out[o - 1] == '/') {
            o--;
        }
        return o;
    }

    /**
     * Returns {@code true} if the path segment {@code url[start..end)} looks like a parameter.
     *
     * <p>Recognizes three shapes that are almost never static route names:
     *
     * <ul>
     *   <li>Pure decimal digits -- e.g. {@code /user/123}. Year-like segments such as
     *       {@code /reports/2024/summary} are also replaced because {@code 2024} and {@code 2025}
     *       execute the same handler code and belong in the same endpoint bucket.</li>
     *   <li>Standard UUIDs -- e.g. {@code /session/3f2504e0-4f89-11d3-9a0c-0305e82c3301}.</li>
     *   <li>Long hexadecimal strings (16 or more hex digits) -- hashes and tokens.</li>
     * </ul>
     *
     * <p>Mixed alphanumeric segments ({@code v2}, {@code 2024q1}) and short hex-only words
     * ({@code /face}, {@code /added}) are intentionally left untouched to avoid merging
     * distinct routes.
     */
    private static boolean looksLikeParameter(String url, int start, int end) {
        int len = end - start;
        if (len == 0) {
            return false;
        }
        boolean allDigits = true;
        for (int i = start; i < end; i++) {
            if (!isDigit(url.charAt(i))) {
                allDigits = false;
                break;
            }
        }
        if (allDigits) {
            return true;
        }
        if (isUuid(url, start, end)) {
            return true;
        }
        return len >= 16 && isAllHex(url, start, end);
    }

    /** Matches 8-4-4-4-12 hexadecimal UUID format. */
    private static boolean isUuid(String url, int start, int end) {
        if (end - start != 36) {
            return false;
        }
        for (int i = 0; i < 36; i++) {
            char c = url.charAt(start + i);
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

    private static boolean isAllHex(String url, int start, int end) {
        for (int i = start; i < end; i++) {
            if (!isHex(url.charAt(i))) {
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
