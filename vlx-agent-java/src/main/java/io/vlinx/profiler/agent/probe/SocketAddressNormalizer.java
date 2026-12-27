package io.vlinx.profiler.agent.probe;

/**
 * Normalizes remote socket peer addresses by replacing multi-digit instance numbers in the first
 * hostname label with {@code {}} while preserving the port verbatim.
 *
 * <pre>
 *   db-01.internal:5432   -&gt;  db-{}.internal:5432
 *   db-17.internal:5432   -&gt;  db-{}.internal:5432  (grouped together)
 *   10.0.3.24:5432        -&gt;  10.0.3.24:5432       (IP literals preserved)
 * </pre>
 *
 * <p><b>Why the port is always preserved.</b> The port identifies which service is being accessed:
 * port 5432 and port 6379 on the same host distinguish PostgreSQL from Redis.
 *
 * <p><b>Why numbered host prefixes are collapsed.</b> Connection pools often fan out across dozens
 * of replicas named {@code db-01}, {@code db-02}, etc.; collapsing the replica number aggregates
 * latency for the logical service.
 *
 * <p><b>Why IP literals are never merged.</b> Two raw IP addresses such as {@code 10.0.3.24} and
 * {@code 10.0.3.25} might belong to the same cluster or to completely unrelated services; avoiding
 * false merges takes precedence over aggregation.
 *
 * <p><b>Zero reverse DNS lookups.</b> Uses whatever string representation already exists without
 * performing network DNS queries on the hot path, and writes directly into a caller-provided
 * {@code char[]} without allocating objects.
 */
final class SocketAddressNormalizer {

    static final int MAX_LENGTH = 256;

    private static final String PLACEHOLDER = "{}";

    private SocketAddressNormalizer() {
    }

    /**
     * Normalizes {@code address} ({@code host:port}) into {@code out}.
     *
     * @return number of characters written into {@code out}
     */
    static int normalize(String address, char[] out) {
        if (address == null) {
            return 0;
        }
        int n = address.length();
        int limit = Math.min(out.length, MAX_LENGTH);
        int o = 0;

        // Split host and port at the last colon (provided everything after it is decimal digits,
        // so colons inside IPv6 literals are not mistaken for a port separator).
        int hostEnd = n;
        int portStart = -1;
        int lastColon = address.lastIndexOf(':');
        if (lastColon > 0 && lastColon + 1 < n && allDigits(address, lastColon + 1, n)) {
            hostEnd = lastColon;
            portStart = lastColon;
        }

        // Reserve buffer space for ":port" up front so an unusually long hostname can never
        // truncate the port and merge distinct services on the same host.
        int hostLimit = portStart >= 0 ? Math.max(0, limit - (n - portStart)) : limit;

        if (isIpLiteral(address, 0, hostEnd)) {
            o = copy(address, 0, hostEnd, out, o, hostLimit);
        } else {
            o = writeHostName(address, 0, hostEnd, out, o, hostLimit);
        }
        if (portStart >= 0) {
            o = copy(address, portStart, n, out, o, limit);
        }
        return o;
    }

    /**
     * Writes the hostname portion, replacing a trailing multi-digit replica number in the first
     * label only.
     *
     * <p>Only inspects the first label (before the first {@code '.'}) so region numbers in domain
     * names such as {@code s3.us-west-2.amazonaws.com} remain untouched. Requires at least two
     * trailing digits preceded by at least two non-digit characters so product names like
     * {@code s3} or single-digit names like {@code web1} are not misclassified.
     */
    private static int writeHostName(String address, int start, int end, char[] out, int o,
                                     int limit) {
        int firstDot = end;
        for (int i = start; i < end; i++) {
            if (address.charAt(i) == '.') {
                firstDot = i;
                break;
            }
        }
        int digitsStart = firstDot;
        while (digitsStart > start && isDigit(address.charAt(digitsStart - 1))) {
            digitsStart--;
        }
        int digitCount = firstDot - digitsStart;
        boolean hasNumberSuffix = digitCount >= 2 && digitsStart - start >= 2;
        if (!hasNumberSuffix) {
            return copy(address, start, end, out, o, limit);
        }
        o = copy(address, start, digitsStart, out, o, limit);
        if (o + PLACEHOLDER.length() > limit) {
            return o;
        }
        PLACEHOLDER.getChars(0, PLACEHOLDER.length(), out, o);
        o += PLACEHOLDER.length();
        return copy(address, firstDot, end, out, o, limit);
    }

    /** Checks whether {@code address[start..end)} is an IPv4 or IPv6 literal. */
    private static boolean isIpLiteral(String address, int start, int end) {
        if (end <= start) {
            return false;
        }
        boolean sawSeparator = false;
        for (int i = start; i < end; i++) {
            char c = address.charAt(i);
            if (c == '.' || c == ':') {
                sawSeparator = true;
                continue;
            }
            if (c == '[' || c == ']' || c == '%') {
                // IPv6 bracket notation and zone/interface suffix
                sawSeparator = true;
                continue;
            }
            if (!isHex(c)) {
                return false;
            }
        }
        return sawSeparator;
    }

    /**
     * Copies {@code source[start..end)} into {@code out[o..limit)}, truncating at {@code limit},
     * and returns the exact updated write cursor (never a sentinel, avoiding stale characters in
     * reused thread-local buffers).
     */
    private static int copy(String source, int start, int end, char[] out, int o, int limit) {
        int len = Math.min(end - start, limit - o);
        if (len <= 0) {
            return o;
        }
        source.getChars(start, start + len, out, o);
        return o + len;
    }

    private static boolean allDigits(String s, int start, int end) {
        if (end <= start) {
            return false;
        }
        for (int i = start; i < end; i++) {
            if (!isDigit(s.charAt(i))) {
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
