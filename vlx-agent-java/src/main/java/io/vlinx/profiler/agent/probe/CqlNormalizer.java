package io.vlinx.profiler.agent.probe;

/**
 * Normalizes a CQL statement into a grouping template: replaces literals with {@code ?}, strips
 * comments, collapses whitespace, and folds collection literals into a single placeholder.
 *
 * <pre>
 *   select * from orders where id = 550e8400-e29b-41d4-a716-446655440000
 *                                            -> select * from orders where id = ?
 *   update t set tags = {'a', 'b'} where k = 1  -> update t set tags = {?} where k = ?
 *   insert into t (k, v) values (?, 0x0a1b)     -> insert into t (k, v) values (?, ?)
 * </pre>
 *
 * <p><b>Why {@link SqlNormalizer} is not reused directly:</b>
 *
 * <ul>
 *   <li><b>Unquoted UUID literals</b>: CQL primary keys are frequently unquoted UUIDs. A SQL scanner
 *       splits {@code 550e8400-e29b-...} into alternating numbers and identifiers
 *       ({@code ?e29b-?d4-a716-...}), leaving a distinct template per UUID.</li>
 *   <li><b>Square brackets</b>: {@link SqlNormalizer} treats {@code [...]} as SQL Server quoted
 *       identifiers and copies them verbatim, whereas in CQL {@code [1, 2, 3]} is a list literal.</li>
 *   <li><b>{@code //} line comments</b>: valid in CQL, unrecognized by standard SQL scanners.</li>
 * </ul>
 *
 * <p>Conversely, SQL's positional {@code ORDER BY 3} exception is unnecessary here because CQL
 * {@code ORDER BY} only accepts clustering column names.
 *
 * <p>Like {@link SqlNormalizer}, output is written directly into a caller-supplied {@code char[]}
 * with zero heap allocation on the hot path.
 */
final class CqlNormalizer {

    /** Maximum normalized template length; shares the per-thread buffer size with {@link SqlNormalizer}. */
    static final int MAX_LENGTH = SqlNormalizer.MAX_LENGTH;

    private static final String TRUNCATED = " ...(truncated)";

    private CqlNormalizer() {
    }

    /**
     * Normalize {@code cql} into {@code out}.
     *
     * @return number of characters written to {@code out}
     */
    static int normalize(String cql, char[] out) {
        if (cql == null) {
            return 0;
        }
        int n = cql.length();
        int limit = Math.min(out.length, MAX_LENGTH);
        int o = 0;
        int i = 0;
        boolean truncated = false;

        while (i < n) {
            if (o >= limit - TRUNCATED.length()) {
                truncated = true;
                break;
            }
            char c = cql.charAt(i);

            if (isSpace(c)) {
                i++;
                o = appendSpace(out, o);
                continue;
            }

            // Line comments (-- or // to end of line); emit a space so adjacent tokens do not merge.
            if ((c == '-' && i + 1 < n && cql.charAt(i + 1) == '-')
                    || (c == '/' && i + 1 < n && cql.charAt(i + 1) == '/')) {
                i += 2;
                while (i < n && cql.charAt(i) != '\n') {
                    i++;
                }
                o = appendSpace(out, o);
                continue;
            }

            // Block comments (/* ... */)
            if (c == '/' && i + 1 < n && cql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(cql.charAt(i) == '*' && cql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(n, i + 2);
                o = appendSpace(out, o);
                continue;
            }

            // Single-quoted string literal -> '?'. CQL escapes quotes exclusively via '', never backslash.
            if (c == '\'') {
                i = skipSingleQuoted(cql, i);
                o = appendPlaceholder(out, o);
                continue;
            }

            // Double-quoted case-sensitive identifier -> copy verbatim.
            if (c == '"') {
                int end = skipQuotedIdentifier(cql, i);
                int copied = end - i;
                if (o + copied >= limit - TRUNCATED.length()) {
                    truncated = true;
                    break;
                }
                cql.getChars(i, end, out, o);
                o += copied;
                i = end;
                continue;
            }

            // Collection literals: {...} (set or map) and [...] (list) fold to {?} / [?]
            // so varying element counts do not produce separate templates.
            if (c == '{' || c == '[') {
                int end = skipBracketed(cql, i);
                if (end > 0) {
                    if (o + 3 > limit - TRUNCATED.length()) {
                        truncated = true;
                        break;
                    }
                    out[o++] = c;
                    out[o++] = '?';
                    out[o++] = c == '{' ? '}' : ']';
                    i = end;
                    continue;
                }
                // Unmatched bracket in malformed input: copy literally without consuming the rest
                out[o++] = c;
                i++;
                continue;
            }

            // Named bind marker (:name) is part of statement structure rather than a literal value;
            // consume it as a unit so the following token is not misclassified as a standalone literal.
            if (c == ':' && i + 1 < n && isIdentifierStart(cql.charAt(i + 1))) {
                out[o++] = ':';
                i++;
                while (i < n && isIdentifierPart(cql.charAt(i))
                        && o < limit - TRUNCATED.length()) {
                    out[o++] = cql.charAt(i++);
                }
                continue;
            }

            // Only recognize UUIDs and numeric literals at word boundaries (keep digits inside t1, col2).
            boolean wordStart = i == 0 || !isIdentifierPart(cql.charAt(i - 1));

            // Unquoted 8-4-4-4-12 hex UUID / timeuuid literal; must be checked before numbers
            // so leading decimal digits (e.g. 550 in 550e8400-...) are not partially consumed as a number.
            if (wordStart && isUuidAt(cql, i)) {
                i += 36;
                o = appendPlaceholder(out, o);
                continue;
            }

            boolean numberStart = wordStart && isDigit(c);
            // Leading-dot decimal fraction such as .5
            boolean fractionStart = wordStart && c == '.' && i + 1 < n
                    && isDigit(cql.charAt(i + 1));
            if (numberStart || fractionStart) {
                i = skipNumber(cql, i);
                o = appendPlaceholder(out, o);
                continue;
            }

            out[o++] = c;
            i++;
        }

        // Strip trailing whitespace and semicolons so optional terminators share one template.
        while (o > 0 && (isSpace(out[o - 1]) || out[o - 1] == ';')) {
            o--;
        }
        if (truncated) {
            TRUNCATED.getChars(0, TRUNCATED.length(), out, o);
            o += TRUNCATED.length();
        }
        return collapseInLists(out, o);
    }

    // ---------------- Token scanners ----------------

    /** Skip a single-quoted string literal (with {@code ''} escapes) and return the index past the closing quote. */
    private static int skipSingleQuoted(String cql, int start) {
        int n = cql.length();
        int i = start + 1;
        while (i < n) {
            if (cql.charAt(i) == '\'') {
                if (i + 1 < n && cql.charAt(i + 1) == '\'') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return n;
    }

    /** Skip a double-quoted identifier (with {@code ""} escapes) and return the index past the closing quote. */
    private static int skipQuotedIdentifier(String cql, int start) {
        int n = cql.length();
        int i = start + 1;
        while (i < n) {
            if (cql.charAt(i) == '"') {
                if (i + 1 < n && cql.charAt(i + 1) == '"') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return n;
    }

    /**
     * Advance from an opening bracket at {@code open} past its matching closing bracket.
     *
     * <p>Handles nested brackets (such as list values inside a map) while ignoring brackets inside quotes.
     *
     * @return index after the matching closing bracket, or {@code -1} if unmatched
     */
    private static int skipBracketed(String cql, int open) {
        char openChar = cql.charAt(open);
        char closeChar = openChar == '{' ? '}' : ']';
        int n = cql.length();
        int depth = 0;
        int i = open;
        while (i < n) {
            char c = cql.charAt(i);
            if (c == '\'') {
                i = skipSingleQuoted(cql, i);
                continue;
            }
            if (c == '"') {
                i = skipQuotedIdentifier(cql, i);
                continue;
            }
            if (c == openChar) {
                depth++;
            } else if (c == closeChar) {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
            i++;
        }
        return -1;
    }

    /** Check whether {@code start} begins an unquoted 8-4-4-4-12 UUID literal. */
    private static boolean isUuidAt(String cql, int start) {
        int n = cql.length();
        if (start + 36 > n) {
            return false;
        }
        for (int k = 0; k < 36; k++) {
            char c = cql.charAt(start + k);
            boolean dashPosition = k == 8 || k == 13 || k == 18 || k == 23;
            if (dashPosition) {
                if (c != '-') {
                    return false;
                }
            } else if (!isHexDigit(c)) {
                return false;
            }
        }
        // Reject if immediately followed by an identifier character (part of a longer token)
        return start + 36 >= n || !isIdentifierPart(cql.charAt(start + 36));
    }

    /** Skip a decimal, fractional, scientific-notation, or {@code 0x} hex blob literal. */
    private static int skipNumber(String cql, int start) {
        int n = cql.length();
        int i = start;
        if (cql.charAt(i) == '0' && i + 1 < n
                && (cql.charAt(i + 1) == 'x' || cql.charAt(i + 1) == 'X')) {
            // Arbitrary-length hex blob literal such as 0x0a1b2c
            i += 2;
            while (i < n && isHexDigit(cql.charAt(i))) {
                i++;
            }
            return i;
        }
        while (i < n && isDigit(cql.charAt(i))) {
            i++;
        }
        if (i < n && cql.charAt(i) == '.') {
            i++;
            while (i < n && isDigit(cql.charAt(i))) {
                i++;
            }
        }
        // Tentatively consume an exponent only if digits actually follow
        if (i < n && (cql.charAt(i) == 'e' || cql.charAt(i) == 'E')) {
            int probe = i + 1;
            if (probe < n && (cql.charAt(probe) == '+' || cql.charAt(probe) == '-')) {
                probe++;
            }
            if (probe < n && isDigit(cql.charAt(probe))) {
                while (probe < n && isDigit(cql.charAt(probe))) {
                    probe++;
                }
                i = probe;
            }
        }
        return i;
    }

    // ---------------- Output helpers ----------------

    private static int appendSpace(char[] out, int o) {
        if (o == 0 || out[o - 1] == ' ') {
            return o;   // Suppress leading whitespace and collapse consecutive spaces
        }
        out[o] = ' ';
        return o + 1;
    }

    /**
     * Emit a {@code ?} placeholder while absorbing any preceding unary {@code +} or {@code -} sign.
     *
     * <p>{@code amount = -5} and {@code amount = 5} are executions of the same template; a sign is
     * treated as unary when preceded by start-of-input or an operator/delimiter rather than an
     * identifier or closing parenthesis.
     */
    private static int appendPlaceholder(char[] out, int o) {
        int sign = lastSignificant(out, o);
        if (sign >= 0 && (out[sign] == '-' || out[sign] == '+')) {
            int before = lastSignificant(out, sign);
            if (before < 0 || isUnaryContext(out[before])) {
                o = sign;   // Rewind over the unary sign and any trailing space
            }
        }
        out[o] = '?';
        return o + 1;
    }

    /** Find the last non-space index before {@code end}, or {@code -1} if none exists. */
    private static int lastSignificant(char[] out, int end) {
        int i = end - 1;
        while (i >= 0 && out[i] == ' ') {
            i--;
        }
        return i;
    }

    /** Return whether a {@code +} or {@code -} following {@code c} is a unary sign. */
    private static boolean isUnaryContext(char c) {
        switch (c) {
            case '(': case ',': case '=': case '<': case '>': case '!':
            case '+': case '-': case '*': case '/': case '%': case '{': case '[':
                return true;
            default:
                return false;
        }
    }

    // ---------------- IN lists ----------------

    /**
     * Collapse {@code in (?, ?, ?)} into {@code in (?)}.
     *
     * <p>Only parenthesized lists immediately preceded by {@code IN} are collapsed; {@code VALUES (?, ?, ?)}
     * preserves its arity because inserting 3 columns vs. 5 columns is a distinct statement shape.
     */
    private static int collapseInLists(char[] buf, int len) {
        int w = 0;
        int r = 0;
        while (r < len) {
            char c = buf[r];
            if (c == '(' && precededByIn(buf, w)) {
                int end = endOfPlaceholderList(buf, r, len);
                if (end > 0) {
                    buf[w++] = '(';
                    buf[w++] = '?';
                    buf[w++] = ')';
                    r = end;
                    continue;
                }
            }
            buf[w++] = c;
            r++;
        }
        return w;
    }

    /** Check whether the output written up to {@code w} ends with a standalone {@code IN} keyword. */
    private static boolean precededByIn(char[] buf, int w) {
        int i = lastSignificant(buf, w);
        if (i < 1) {
            return false;
        }
        char n2 = buf[i];
        char n1 = buf[i - 1];
        if (!((n2 == 'n' || n2 == 'N') && (n1 == 'i' || n1 == 'I'))) {
            return false;
        }
        // Ensure it is not the suffix of an identifier such as join or min
        return i - 2 < 0 || !isIdentifierPart(buf[i - 2]);
    }

    /**
     * Check whether {@code open} starts a comma-separated list of two or more {@code ?} placeholders.
     *
     * @return index after the closing parenthesis, or {@code -1} if not a collapsible placeholder list
     */
    private static int endOfPlaceholderList(char[] buf, int open, int len) {
        int i = open + 1;
        int placeholders = 0;
        boolean expectValue = true;
        while (i < len) {
            char c = buf[i];
            if (c == ' ') {
                i++;
                continue;
            }
            if (c == ')') {
                return (placeholders >= 2 && !expectValue) ? i + 1 : -1;
            }
            if (expectValue && c == '?') {
                placeholders++;
                expectValue = false;
                i++;
                continue;
            }
            if (!expectValue && c == ',') {
                expectValue = true;
                i++;
                continue;
            }
            return -1;   // Contains non-placeholder tokens (such as a subquery); do not collapse
        }
        return -1;
    }

    // ---------------- Character classification ----------------

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0B;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isHexDigit(char c) {
        return isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static boolean isIdentifierStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    private static boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }
}
