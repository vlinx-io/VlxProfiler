package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link SqlNormalizer}.
 *
 * <p>Core invariant: <b>repeated executions of the same SQL statement with different literal values
 * must map to the same template, whereas structurally distinct SQL statements must map to distinct
 * templates.</b>
 */
class SqlNormalizerTest {

    private static String norm(String sql) {
        char[] buf = new char[SqlNormalizer.MAX_LENGTH];
        int len = SqlNormalizer.normalize(sql, buf);
        return new String(buf, 0, len);
    }

    @Test
    void numericLiteralsReplacedWithPlaceholders() {
        assertEquals("select name from users where id = ?",
                norm("select name from users where id = 42"));
        assertEquals("select name from users where id = ?",
                norm("select name from users where id = 987654"));
        assertEquals("where price > ? and rate < ?", norm("where price > 3.14 and rate < .5"));
        assertEquals("where x = ?", norm("where x = 1.5e-10"));
        assertEquals("where mask = ?", norm("where mask = 0xDEADBEEF"));
    }

    @Test
    void digitsInsideIdentifiersArePreserved() {
        // Replacing digits in col1/t1 would merge distinct columns and tables into one template
        assertEquals("select col1, col2 from t1", norm("select col1, col2 from t1"));
        assertEquals("select t1.a from tab1 t1", norm("select t1.a from tab1 t1"));
        assertEquals("select a_1 from x$2", norm("select a_1 from x$2"));
    }

    @Test
    void stringLiteralsReplacedWithPlaceholders() {
        assertEquals("where name = ?", norm("where name = 'abc'"));
        assertEquals("where name = ?", norm("where name = 'another value'"));
        // ANSI SQL doubled single-quote escape
        assertEquals("where name = ? and x = ?", norm("where name = 'it''s' and x = 1"));
        // MySQL backslash escape
        assertEquals("where name = ? and x = ?", norm("where name = 'it\\'s' and x = 1"));
        // Comment-like text inside quotes must be treated strictly as part of the string literal
        assertEquals("where a = ?", norm("where a = '-- not a comment'"));
    }

    @Test
    void quotedIdentifiersArePreservedVerbatim() {
        // ORM-generated quoted column and table names must not be collapsed into '?'
        assertEquals("select \"userName\" from \"Order\" where id = ?",
                norm("select \"userName\" from \"Order\" where id = 7"));
        assertEquals("select `user name` from `t` where id = ?",
                norm("select `user name` from `t` where id = 7"));
        assertEquals("select [col] from [dbo].[t] where id = ?",
                norm("select [col] from [dbo].[t] where id = 7"));
    }

    @Test
    void commentsAreStrippedWithoutMergingTokens() {
        assertEquals("select a from t", norm("select a from t -- explain here"));
        assertEquals("select a from t where b = ?",
                norm("select a\nfrom t -- inline comment\nwhere b = 1"));
        assertEquals("select a from t", norm("select /* block comment */ a from t"));
        assertEquals("select a from t", norm("select /*+ INDEX(t idx_a) */ a from t"));
        // Stripping an adjacent block comment must leave separating whitespace
        assertTrue(norm("select a/*x*/from t").contains("a from t"));
    }

    @Test
    void whitespaceCollapsedAndTrailingSemicolonsTrimmed() {
        assertEquals("select a from t", norm("  select   a\n\tfrom\n\n t  "));
        assertEquals("select a from t", norm("select a from t;"));
        assertEquals("select a from t", norm("select a from t ;  "));
    }

    @Test
    void unarySignsFoldedIntoPlaceholder() {
        // Positive and negative literal IDs on the same query must share a single template
        assertEquals(norm("update orders set amount = amount + 1 where id = 125"),
                norm("update orders set amount = amount + 1 where id = -125"));
        assertEquals("where id = ?", norm("where id = -125"));
        assertEquals("values(?, ?)", norm("values(-1, 2)"));
        assertEquals("where a > ?", norm("where a > -3"));
    }

    @Test
    void binaryPlusAndMinusOperatorsArePreserved() {
        // Binary arithmetic operators are part of query semantics and must not be stripped
        assertEquals("set amount = amount + ?", norm("set amount = amount + 1"));
        assertEquals("select a - ? from t", norm("select a - 1 from t"));
        assertNotEquals(norm("set amount = amount + 1"), norm("set amount = amount"));
    }

    @Test
    void inListsCollapsedIntoSinglePlaceholder() {
        assertEquals("delete from t where id in (?)",
                norm("delete from t where id in (1, 2, 3, 4, 5)"));
        // Variable-length IN lists must map to the same template
        assertEquals(norm("where id in (1,2,3)"), norm("where id in (1,2,3,4,5,6,7,8)"));
        assertEquals("where id in (?)", norm("where id in ('a','b')"));
        assertEquals("where id IN (?)", norm("where id IN (10, 20)"));
        assertEquals("where id in (?)", norm("where id in (1)"));
    }

    @Test
    void onlyParenthesesPrecededByInKeywordAreCollapsed() {
        // INSERT VALUES lists with different column counts are distinct statements
        assertEquals("insert into t values (?, ?, ?)", norm("insert into t values (1, 2, 3)"));
        assertNotEquals(norm("insert into t values (1,2,3)"), norm("insert into t values (1,2)"));
        // Function names ending in "in" (such as min) must not trigger IN-list folding
        assertEquals("select min(?, ?) from t", norm("select min(1, 2) from t"));
        // Subqueries inside IN (...) must not be folded
        assertEquals("where id in (select id from t where a = ?)",
                norm("where id in (select id from t where a = 1)"));
    }

    @Test
    void orderByAndGroupByOrdinalsArePreserved() {
        assertEquals("select a, b from t order by 3 desc", norm("select a, b from t order by 3 desc"));
        assertNotEquals(norm("select a from t order by 1"), norm("select a from t order by 3"));
        assertEquals("select a from t group by 1, 2", norm("select a from t group by 1, 2"));
        assertEquals("order by 1 asc, 2 desc, 3", norm("order by 1 asc, 2 desc, 3"));
        assertEquals("where id = ? order by 2", norm("where id = 5 order by 2"));
        // LIMIT argument is a value rather than a column ordinal
        assertEquals("select a from t order by 1 limit ?", norm("select a from t order by 1 limit 50"));
    }

    @Test
    void typedLiteralPrefixesConsumedWithStringLiteral() {
        assertEquals("select ?, ?, ? from dual", norm("select N'a', E'b', X'FF' from dual"));
        // Standalone identifiers ending with n must remain untouched
        assertEquals("select n from t where x = ?", norm("select n from t where x = 'a'"));
        assertEquals("select col_n, ? from t", norm("select col_n, 'a' from t"));
    }

    @Test
    void preparedStatementPlaceholdersArePreserved() {
        assertEquals("select a from t where b = ? and c = ?",
                norm("select a from t where b = ? and c = ?"));
        assertEquals("where id in (?)", norm("where id in (?, ?, ?)"));
    }

    @Test
    void overlongStatementsAreTruncatedWithMarker() {
        StringBuilder sb = new StringBuilder("select a from t where id in (");
        for (int i = 0; i < 20000; i++) {
            sb.append(i).append(',');
        }
        sb.append("1)");
        String result = norm(sb.toString());
        assertTrue(result.length() <= SqlNormalizer.MAX_LENGTH, "Must not exceed MAX_LENGTH");
        assertTrue(result.endsWith("(truncated)"), "Truncated output must carry an explicit marker");
        assertTrue(result.startsWith("select a from t"), "Leading SQL prefix must be retained");
    }

    @Test
    void normalizationReusesCallerBufferDeterministically() {
        char[] buf = new char[SqlNormalizer.MAX_LENGTH];
        int first = SqlNormalizer.normalize("select a from t where id = 1", buf);
        String expected = new String(buf, 0, first);
        for (int i = 0; i < 1000; i++) {
            int len = SqlNormalizer.normalize("select a from t where id = " + i, buf);
            assertEquals(expected, new String(buf, 0, len));
        }
    }

    @Test
    void malformedSqlProducesIdempotentOutput() {
        String[] weird = {
                "select * from t where a = 'unterminated",
                "select /* unclosed block comment from t",
                "select \"unclosed identifier from t",
                ")))(((",
                "",
                "   ",
        };
        for (String sql : weird) {
            String once = norm(sql);
            assertEquals(once, norm(sql), "Repeated normalization must be deterministic: " + sql);
            assertEquals(once, norm(sql + ""), "Equal inputs must produce identical templates: " + sql);
        }
    }

    @Test
    void emptyAndNullInputsReturnZeroOrEmpty() {
        assertEquals("", norm(""));
        assertEquals("", norm("   \n\t "));
        char[] buf = new char[64];
        assertEquals(0, SqlNormalizer.normalize(null, buf));
    }

    @Test
    void demoWorkloadQueriesCollapseIntoFourTemplates() {
        java.util.Set<String> templates = new java.util.HashSet<>();
        for (int i = 0; i < 500; i++) {
            templates.add(norm("insert into users values(" + i + ", 'name" + i + "', 'city"
                    + (i % 7) + "')"));
            templates.add(norm("insert into orders values(" + i + ", " + (i % 500) + ", "
                    + (i * 13 % 997) + ")"));
            templates.add(norm("select name from users where id = 42"));
            templates.add(norm("update orders set amount = amount + 1 where id = " + (i % 500)));
        }
        assertEquals(4, templates.size(), "Four distinct SQL shapes should yield four templates: " + templates);
    }
}
