package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Tests for {@link CqlNormalizer}.
 *
 * <p>Contract: distinct executions of the same CQL statement must normalize to the same template,
 * whereas structurally different statements must produce distinct templates.
 *
 * <p>Covers the three CQL constructs where reusing {@link SqlNormalizer} breaks down: unquoted UUID
 * literals, square-bracketed list literals, and {@code //} line comments.
 */
class CqlNormalizerTest {

    private static String norm(String cql) {
        char[] buf = new char[CqlNormalizer.MAX_LENGTH];
        int len = CqlNormalizer.normalize(cql, buf);
        return new String(buf, 0, len);
    }

    private static String sqlNorm(String cql) {
        char[] buf = new char[SqlNormalizer.MAX_LENGTH];
        int len = SqlNormalizer.normalize(cql, buf);
        return new String(buf, 0, len);
    }

    @Test
    void replacesUnquotedUuidWithPlaceholder() {
        assertEquals("select * from orders where id = ?",
                norm("select * from orders where id = 550e8400-e29b-41d4-a716-446655440000"));
        // Different UUIDs must collapse into the same template to prevent cardinality explosion on UUID primary keys
        assertEquals(norm("select * from t where id = 550e8400-e29b-41d4-a716-446655440000"),
                norm("select * from t where id = 6ba7b810-9dad-11d1-80b4-00c04fd430c8"));
    }

    @Test
    void sqlNormalizerFragmentsUuidsWhereasCqlNormalizerDoesNot() {
        // Documents why SqlNormalizer cannot be reused directly: it splits unquoted UUIDs into numbers and identifiers
        String a = sqlNorm("select * from t where id = 550e8400-e29b-41d4-a716-446655440000");
        String b = sqlNorm("select * from t where id = 6ba7b810-9dad-11d1-80b4-00c04fd430c8");
        assertNotEquals(a, b);
    }

    @Test
    void keepsHexOnlyIdentifiersAsColumnNames() {
        // Words composed solely of hex characters (deadbeef, face) are column identifiers, not literals
        assertEquals("select deadbeef, face from t where k = ?",
                norm("select deadbeef, face from t where k = 1"));
    }

    @Test
    void foldsCollectionLiteralsIntoSinglePlaceholder() {
        assertEquals("update t set tags = {?} where k = ?",
                norm("update t set tags = {'a', 'b'} where k = 1"));
        // Different element counts must map to the same template
        assertEquals(norm("update t set tags = {'a', 'b'} where k = 1"),
                norm("update t set tags = {'a', 'b', 'c', 'd'} where k = 2"));
        assertEquals("update t set items = [?] where k = ?",
                norm("update t set items = [1, 2, 3] where k = 7"));
        // Nested brackets (map whose values are lists)
        assertEquals("update t set m = {?}",
                norm("update t set m = {'a': [1, 2], 'b': [3]}"));
    }

    @Test
    void treatsSquareBracketsAsListLiteralsNotQuotedIdentifiers() {
        // SqlNormalizer treats [...] as SQL Server quoted identifiers and copies them verbatim
        assertNotEquals(sqlNorm("insert into t (k, v) values (1, [1, 2])"),
                sqlNorm("insert into t (k, v) values (2, [1, 2, 3])"));
        assertEquals(norm("insert into t (k, v) values (1, [1, 2])"),
                norm("insert into t (k, v) values (2, [1, 2, 3])"));
    }

    @Test
    void stripsBothLineCommentFormsAndBlockComments() {
        assertEquals("select a from t", norm("select a from t -- query by city"));
        assertEquals("select a from t", norm("select a from t // query by city"));
        assertEquals("select a from t", norm("select /* hint */ a from t"));
        // Adjacent tokens separated only by a comment must not merge
        assertEquals("select a from t", norm("select a\n// middle comment\nfrom t"));
    }

    @Test
    void replacesBlobLiteralsWithPlaceholder() {
        assertEquals("insert into t (k, v) values (?, ?)",
                norm("insert into t (k, v) values (1, 0x0a1b2c)"));
        assertEquals(norm("update t set v = 0x0a1b where k = 1"),
                norm("update t set v = 0xffffffffffff where k = 2"));
    }

    @Test
    void preservesPositionalAndNamedBindMarkers() {
        // ? and :name are part of statement structure rather than literal values
        assertEquals("insert into t (k, v) values (?, ?)",
                norm("insert into t (k, v) values (?, ?)"));
        assertEquals("update t set v = :amount where k = :id",
                norm("update t set v = :amount where k = :id"));
    }

    @Test
    void copiesDoubleQuotedIdentifiersVerbatim() {
        assertEquals("select \"userName\" from t where k = ?",
                norm("select \"userName\" from t where k = 1"));
    }

    @Test
    void preservesDigitsInsideIdentifiers() {
        assertEquals("select col1, col2 from t1", norm("select col1, col2 from t1"));
    }

    @Test
    void collapsesInListIntoSinglePlaceholder() {
        assertEquals("select * from t where k in (?)",
                norm("select * from t where k in (1, 2, 3)"));
        assertEquals(norm("select * from t where k in (1, 2, 3)"),
                norm("select * from t where k in (7, 8, 9, 10, 11)"));
        // VALUES lists must preserve column arity
        assertEquals("insert into t (a, b, c) values (?, ?, ?)",
                norm("insert into t (a, b, c) values (1, 2, 3)"));
    }

    @Test
    void collapsesWhitespaceAndStripsTrailingSemicolon() {
        assertEquals("select a from t where k = ?",
                norm("  select   a\n  from t\n  where k = 1;  "));
    }

    @Test
    void absorbsUnaryMinusIntoPlaceholder() {
        assertEquals(norm("update t set amount = -5 where k = 1"),
                norm("update t set amount = 5 where k = 1"));
    }

    @Test
    void handlesEmptyAndNullInputsSafely() {
        assertEquals("", norm(""));
        assertEquals(0, CqlNormalizer.normalize(null, new char[16]));
    }

    @Test
    void truncationOfLongStatementIsDeterministic() {
        StringBuilder sb = new StringBuilder("select ");
        for (int i = 0; i < 4000; i++) {
            sb.append("col").append(i).append(", ");
        }
        sb.append("x from t");
        String once = norm(sb.toString());
        String twice = norm(sb.toString());
        assertEquals(once, twice);
    }
}
