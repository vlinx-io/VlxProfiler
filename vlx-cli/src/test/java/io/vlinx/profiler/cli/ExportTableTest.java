package io.vlinx.profiler.cli;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for parsing CSV back into {@link ExportTable} and rendering XML/HTML from it.
 *
 * <p>Escaping is the most error-prone step along this pipeline: CSV quotes cells containing
 * delimiters while XML requires entity-escaping angle brackets and quotes. Any slip corrupts
 * downstream column alignment or produces malformed XML.
 */
class ExportTableTest {

    @Test
    void cellsWithCommasAndQuotesRoundTrip() {
        ExportTable table = ExportTable.parse(
                "rank,class_name\n1,\"com.example.Odd,Name\"\n2,\"has \"\"quotes\"\" inside\"\n");
        assertEquals(List.of("rank", "class_name"), table.header());
        assertEquals(2, table.rows().size());
        assertEquals("com.example.Odd,Name", table.rows().get(0).get(1));
        assertEquals("has \"quotes\" inside", table.rows().get(1).get(1));
    }

    @Test
    void newlineInsideQuotedCellDoesNotSplitRow() {
        ExportTable table = ExportTable.parse("a,b\n1,\"first line\nsecond line\"\n");
        assertEquals(1, table.rows().size());
        assertEquals("first line\nsecond line", table.rows().get(0).get(1));
    }

    @Test
    void emptyCellsRemainEmpty() {
        ExportTable table = ExportTable.parse("a,b,c\n1,,3\n");
        assertEquals(List.of("1", "", "3"), table.rows().get(0));
    }

    @Test
    void columnTypeDependsOnlyOnColumnName() {
        // Inferring from values would flip a percentage column between integer and decimal across
        // snapshots depending on whether fractional digits appeared, breaking typed CI parsers.
        assertEquals("integer", ExportTable.typeOf("self_time_ns"));
        assertEquals("integer", ExportTable.typeOf("shallow_size_bytes"));
        assertEquals("integer", ExportTable.typeOf("sample_count"));
        assertEquals("integer", ExportTable.typeOf("object_id"));
        assertEquals("integer", ExportTable.typeOf("rank"));
        assertEquals("integer", ExportTable.typeOf("parent_row"));
        assertEquals("decimal", ExportTable.typeOf("self_percent"));
        assertEquals("text", ExportTable.typeOf("method"));
        assertEquals("text", ExportTable.typeOf("gc_root"));
    }

    @Test
    void xmlEscapesAllFiveSpecialCharacters() {
        // Constructors (<init>) and generic signatures contain angle brackets; missing even one
        // XML entity makes the entire output invalid XML.
        StringBuilder out = new StringBuilder();
        XmlExporter.render("hotspots",
                ExportTable.parse("rank,method\n1,\"com.example.A.<init>(<T> & 'x' \"\"q\"\")\"\n"),
                out);
        String xml = out.toString();
        assertTrue(xml.contains("<method>com.example.A.&lt;init&gt;(&lt;T&gt; &amp; "
                + "&apos;x&apos; &quot;q&quot;)</method>"), "Actual output:\n" + xml);
    }

    @Test
    void xmlRowCountReflectsActualRows() {
        StringBuilder out = new StringBuilder();
        XmlExporter.render("hotspots", ExportTable.parse("a\n1\n2\n3\n"), out);
        assertTrue(out.toString().contains("<rows count=\"3\">"));
    }

    @Test
    void stripXmlDeclarationBeforeEmbeddingSvgInHtml() {
        assertEquals("<svg width=\"10\"></svg>", HtmlExporter.stripXmlDeclaration(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<svg width=\"10\"></svg>"));
        assertEquals("<svg/>", HtmlExporter.stripXmlDeclaration("<svg/>"));
    }
}
