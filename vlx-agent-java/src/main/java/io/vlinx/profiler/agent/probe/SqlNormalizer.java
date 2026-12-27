package io.vlinx.profiler.agent.probe;

/**
 * Normalizes a raw SQL string into a parameterized template: replaces literals with {@code ?},
 * strips comments, collapses whitespace, and folds {@code IN (...)} literal lists into {@code (?)}.
 *
 * <pre>
 *   select name from users where id = 42        -&gt;  select name from users where id = ?
 *   select name from users where id = 43        -&gt;  select name from users where id = ?
 *   delete from t where id in (1, 2, 3, 4, 5)   -&gt;  delete from t where id in (?)
 * </pre>
 *
 * <p><b>Why normalize on the agent side.</b> Without normalization, ad-hoc SQL statements carrying
 * literal IDs create thousands of singleton groups and bloat the native string pool. Normalizing in
 * the agent reduces hundreds of thousands of raw queries to a few dozen templates before crossing
 * JNI or hitting the snapshot file.
 *
 * <p><b>Zero hot-path allocation.</b> Normalized characters are written into a caller-provided
 * per-thread {@code char[]} buffer; a {@link String} is allocated only when a template is seen for
 * the first time.
 *
 * <p><b>Best-effort lexical scanner rather than full SQL grammar parser.</b> The goal is
 * deterministic grouping of equivalent queries without merging distinct query structures. Key
 * trade-offs are documented inline below.
 */
final class SqlNormalizer {

    /** Maximum template length in characters before appending {@link #TRUNCATED}. */
    static final int MAX_LENGTH = 4096;

    private static final String TRUNCATED = " …(truncated)";

    private SqlNormalizer() {
    }

    /**
     * Normalizes {@code sql} into {@code out}.
     *
     * @return number of characters written into {@code out}
     */
    static int normalize(String sql, char[] out) {
        if (sql == null) {
            return 0;
        }
        int n = sql.length();
        int limit = Math.min(out.length, MAX_LENGTH);
        int o = 0;
        int i = 0;
        boolean truncated = false;

        while (i < n) {
            if (o >= limit - TRUNCATED.length()) {
                truncated = true;
                break;
            }
            char c = sql.charAt(i);

            if (isSpace(c)) {
                i++;
                o = appendSpace(out, o);
                continue;
            }

            // Line comment: -- to end of line. Emit a single space so adjacent tokens do not merge.
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < n && sql.charAt(i) != '\n') {
                    i++;
                }
                o = appendSpace(out, o);
                continue;
            }

            // Block comment: /* ... */ (including optimizer hints /*+ ... */, which are static per query).
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(n, i + 2);
                o = appendSpace(out, o);
                continue;
            }

            // Single-quoted string literal: replace entire literal with '?'
            if (c == '\'') {
                // Consume typed string literal prefixes (N'...', E'...', X'...', B'...') as part
                // of the literal so stray prefix letters are not left behind.
                if (o > 0 && isLiteralPrefix(out[o - 1])
                        && (o < 2 || !isIdentifierPart(out[o - 2]))) {
                    o--;
                }
                i = skipSingleQuoted(sql, i);
                o = appendPlaceholder(out, o);
                continue;
            }

            // Double quotes, backticks, and brackets quote IDENTIFIERS in ANSI SQL, PostgreSQL,
            // Oracle, SQL Server, and H2 (commonly emitted by ORMs for column names like "userName"),
            // so preserve them verbatim rather than replacing with '?'.
            if (c == '"' || c == '`' || c == '[') {
                int end = skipQuotedIdentifier(sql, i);
                int copied = end - i;
                if (o + copied >= limit - TRUNCATED.length()) {
                    truncated = true;
                    break;
                }
                sql.getChars(i, end, out, o);
                o += copied;
                i = end;
                continue;
            }

            // Numeric literal: must start at a non-identifier boundary so col1 is not mangled.
            boolean numberStart = isDigit(c) && (i == 0 || !isIdentifierPart(sql.charAt(i - 1)));
            // Leading-dot fractional literal such as .5
            boolean fractionStart = c == '.' && i + 1 < n && isDigit(sql.charAt(i + 1))
                    && (i == 0 || !isIdentifierPart(sql.charAt(i - 1)));
            if (numberStart || fractionStart) {
                int end = skipNumber(sql, i);
                if (inOrdinalPosition(out, o)) {
                    // Preserve column ordinals in ORDER BY 3 / GROUP BY 1, 2 so distinct sort/group
                    // clauses are not merged into one template.
                    int copied = end - i;
                    if (o + copied >= limit - TRUNCATED.length()) {
                        truncated = true;
                        break;
                    }
                    sql.getChars(i, end, out, o);
                    o += copied;
                } else {
                    o = appendPlaceholder(out, o);
                }
                i = end;
                continue;
            }

            out[o++] = c;
            i++;
        }

        // Trim trailing whitespace and semicolons so queries with or without ';' match.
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

    /**
     * Advances past a single-quoted string literal, returning the index after the closing quote.
     *
     * <p>Recognizes both ANSI SQL doubled quotes ({@code ''}) and MySQL backslash escapes
     * ({@code \'}).
     */
    private static int skipSingleQuoted(String sql, int start) {
        int n = sql.length();
        int i = start + 1;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\\' && i + 1 < n) {
                i += 2;
                continue;
            }
            if (c == '\'') {
                if (i + 1 < n && sql.charAt(i + 1) == '\'') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return n;
    }

    /** Advances past a quoted identifier ({@code "..."}, {@code `...`}, or {@code [...]}). */
    private static int skipQuotedIdentifier(String sql, int start) {
        char open = sql.charAt(start);
        char close = open == '[' ? ']' : open;
        int n = sql.length();
        int i = start + 1;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == close) {
                // Doubled quote inside "..." or `...` escapes the delimiter
                if (close != ']' && i + 1 < n && sql.charAt(i + 1) == close) {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return n;
    }

    /** Advances past an integer, decimal, scientific-notation, or {@code 0x} hex number literal. */
    private static int skipNumber(String sql, int start) {
        int n = sql.length();
        int i = start;
        if (sql.charAt(i) == '0' && i + 1 < n
                && (sql.charAt(i + 1) == 'x' || sql.charAt(i + 1) == 'X')) {
            i += 2;
            while (i < n && isHexDigit(sql.charAt(i))) {
                i++;
            }
            return i;
        }
        while (i < n && isDigit(sql.charAt(i))) {
            i++;
        }
        if (i < n && sql.charAt(i) == '.') {
            i++;
            while (i < n && isDigit(sql.charAt(i))) {
                i++;
            }
        }
        // Look ahead tentatively for an exponent so an alias like "select 1 e" is not consumed.
        if (i < n && (sql.charAt(i) == 'e' || sql.charAt(i) == 'E')) {
            int probe = i + 1;
            if (probe < n && (sql.charAt(probe) == '+' || sql.charAt(probe) == '-')) {
                probe++;
            }
            if (probe < n && isDigit(sql.charAt(probe))) {
                while (probe < n && isDigit(sql.charAt(probe))) {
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
            return o;   // Suppress leading space and collapse consecutive whitespace
        }
        out[o] = ' ';
        return o + 1;
    }

    /**
     * Appends {@code '?'}, folding any preceding unary {@code '+'} or {@code '-'} sign into the
     * placeholder so {@code id = -125} and {@code id = 125} produce the same {@code id = ?}
     * template while binary arithmetic such as {@code amount + 1} retains {@code amount + ?}.
     */
    private static int appendPlaceholder(char[] out, int o) {
        int sign = lastSignificant(out, o);
        if (sign >= 0 && (out[sign] == '-' || out[sign] == '+')) {
            int before = lastSignificant(out, sign);
            if (before < 0 || isUnaryContext(out[before])) {
                o = sign;   // Strip the unary sign and any trailing space after it
            }
        }
        out[o] = '?';
        return o + 1;
    }

    /** Returns the index of the last non-space character before {@code end}, or {@code -1}. */
    private static int lastSignificant(char[] out, int end) {
        int i = end - 1;
        while (i >= 0 && out[i] == ' ') {
            i--;
        }
        return i;
    }

    /** Returns whether {@code '+'} or {@code '-'} immediately following {@code c} is unary. */
    private static boolean isUnaryContext(char c) {
        switch (c) {
            case '(': case ',': case '=': case '<': case '>': case '!':
            case '+': case '-': case '*': case '/': case '%': case '^': case '~':
                return true;
            default:
                return false;
        }
    }

    /** Single-character SQL string/binary literal type prefix ({@code N'…'}, {@code E'…'}, etc.). */
    private static boolean isLiteralPrefix(char c) {
        switch (c) {
            case 'n': case 'N': case 'e': case 'E':
            case 'x': case 'X': case 'b': case 'B':
                return true;
            default:
                return false;
        }
    }

    /**
     * Checks whether the numeric token at the current output cursor is a column ordinal inside an
     * {@code ORDER BY} or {@code GROUP BY} clause (scanning backward across prior ordinals, commas,
     * and sort modifiers {@code ASC}/{@code DESC}/{@code NULLS}/{@code FIRST}/{@code LAST} for a
     * leading {@code BY} keyword).
     */
    private static boolean inOrdinalPosition(char[] buf, int o) {
        int i = lastSignificant(buf, o);
        while (i >= 0) {
            char c = buf[i];
            if (isDigit(c)) {
                while (i >= 0 && isDigit(buf[i])) {
                    i--;
                }
            } else if (c == ',') {
                i--;
            } else if (isAsciiLetter(c)) {
                int end = i + 1;
                while (i >= 0 && isAsciiLetter(buf[i])) {
                    i--;
                }
                int start = i + 1;
                if (matchesIgnoreCase(buf, start, end, "by")) {
                    return true;
                }
                if (!matchesIgnoreCase(buf, start, end, "asc")
                        && !matchesIgnoreCase(buf, start, end, "desc")
                        && !matchesIgnoreCase(buf, start, end, "nulls")
                        && !matchesIgnoreCase(buf, start, end, "first")
                        && !matchesIgnoreCase(buf, start, end, "last")) {
                    return false;
                }
            } else {
                return false;
            }
            i = lastSignificant(buf, i + 1);
        }
        return false;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean matchesIgnoreCase(char[] buf, int start, int end, String word) {
        if (end - start != word.length()) {
            return false;
        }
        for (int k = 0; k < word.length(); k++) {
            if (Character.toLowerCase(buf[start + k]) != word.charAt(k)) {
                return false;
            }
        }
        return true;
    }

    // ---------------- IN-list folding ----------------

    /**
     * Folds {@code IN (?, ?, ...)} into {@code IN (?)} in place while leaving non-{@code IN}
     * parenthesized lists such as {@code VALUES (?, ?, ?)} or subqueries {@code IN (SELECT ...)}
     * untouched.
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

    /** Checks whether the output written up to {@code w} ends with a standalone {@code IN} keyword. */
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
        // Reject words that merely end in "in" such as "join" or "min"
        return i - 2 < 0 || !isIdentifierPart(buf[i - 2]);
    }

    /**
     * Checks whether {@code buf[open..len)} starts with a parenthesized list of two or more
     * comma-separated {@code '?'} placeholders, returning the index past {@code ')'} or {@code -1}.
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
            return -1;   // Contains non-placeholder tokens (e.g. a subquery); do not fold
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

    private static boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '#';
    }
}
