package io.vlinx.profiler.cli;

import java.util.List;

/**
 * Renders an {@link ExportTable} as deterministic XML for CI performance regression checks.
 *
 * <h2>Document Shape</h2>
 *
 * <pre>{@code
 * <?xml version="1.0" encoding="UTF-8"?>
 * <vlx-export schema="1" view="hotspots">
 *   <columns>
 *     <column name="rank" type="integer"/>
 *     ...
 *   </columns>
 *   <rows count="2">
 *     <row>
 *       <rank>1</rank>
 *       <method>com.example.Service.handle</method>
 *       ...
 * }</pre>
 *
 * <h2>Stability Guarantees</h2>
 *
 * <p><b>1. Element tag names match CSV column names character-for-character.</b> Downstream CI
 * scripts query elements such as {@code self_time_ns}; renaming a tag (e.g. to {@code selfTime})
 * would silently return empty/zero values in standard XML queries and invalidate historical baselines.
 *
 * <p><b>2. {@code schema} increments only on breaking structural changes.</b> Adding columns is
 * backward-compatible; removing or renaming tags or changing nesting increments {@code schema}.
 *
 * <p><b>3. Output omits timestamps and snapshot paths.</b> Exporting the same snapshot twice
 * yields byte-identical XML so CI jobs can rely directly on file diffs for regression detection.
 */
final class XmlExporter {

    /** XML schema version; incremented only on breaking structural changes, not additive fields. */
    static final String SCHEMA_VERSION = "1";

    private XmlExporter() {
    }

    static void render(String viewName, ExportTable table, StringBuilder out) {
        List<String> header = table.header();
        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        out.append("<vlx-export schema=\"").append(SCHEMA_VERSION)
                .append("\" view=\"").append(escape(viewName)).append("\">\n");

        out.append("  <columns>\n");
        for (String column : header) {
            out.append("    <column name=\"").append(escape(column))
                    .append("\" type=\"").append(ExportTable.typeOf(column)).append("\"/>\n");
        }
        out.append("  </columns>\n");

        out.append("  <rows count=\"").append(table.rows().size()).append("\">\n");
        for (List<String> row : table.rows()) {
            out.append("    <row>\n");
            for (int i = 0; i < header.size(); i++) {
                String tag = header.get(i);
                out.append("      <").append(tag).append('>')
                        .append(escape(i < row.size() ? row.get(i) : ""))
                        .append("</").append(tag).append(">\n");
            }
            out.append("    </row>\n");
        }
        out.append("  </rows>\n");
        out.append("</vlx-export>\n");
    }

    /**
     * Escapes the five predefined XML entities.
     *
     * <p>Java class and method names regularly contain {@code <} and {@code >} (for example
     * {@code <init>}, {@code <clinit>}, and generic signatures), so every character must be escaped
     * to keep the output well-formed XML.
     */
    private static String escape(String text) {
        StringBuilder sb = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            String replacement = switch (c) {
                case '<' -> "&lt;";
                case '>' -> "&gt;";
                case '&' -> "&amp;";
                case '"' -> "&quot;";
                case '\'' -> "&apos;";
                default -> null;
            };
            if (replacement == null) {
                if (sb != null) {
                    sb.append(c);
                }
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(text.length() + 16).append(text, 0, i);
            }
            sb.append(replacement);
        }
        return sb == null ? text : sb.toString();
    }
}
