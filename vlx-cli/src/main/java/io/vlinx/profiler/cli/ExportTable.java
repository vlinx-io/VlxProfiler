package io.vlinx.profiler.cli;

import java.util.ArrayList;
import java.util.List;

/**
 * Intermediate tabular representation for exports: one header row plus zero or more data rows.
 *
 * <p>CSV, XML, and HTML all export the exact same table through a single pipeline: each view
 * renders CSV first, and XML or HTML parses that CSV back into an {@code ExportTable} for layout.
 * Routing through CSV keeps <b>column names defined in one place</b>: XML element names and HTML
 * table headers come verbatim from the CSV columns, eliminating any risk of schema drift across
 * formats.
 */
final class ExportTable {

    private final List<String> header;
    private final List<List<String>> rows;

    private ExportTable(List<String> header, List<List<String>> rows) {
        this.header = header;
        this.rows = rows;
    }

    List<String> header() {
        return header;
    }

    List<List<String>> rows() {
        return rows;
    }

    /**
     * Parse RFC 4180 CSV back into a table, symmetrically reversing {@link CsvWriter}:
     * enclosing quotes are stripped and doubled quotes inside a cell collapse to a single quote.
     */
    static ExportTable parse(CharSequence csv) {
        List<List<String>> all = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        boolean cellStarted = false;
        for (int i = 0; i < csv.length(); i++) {
            char c = csv.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < csv.length() && csv.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(c);
                }
                continue;
            }
            if (c == '"' && cell.length() == 0) {
                quoted = true;
                cellStarted = true;
            } else if (c == ',') {
                row.add(cell.toString());
                cell.setLength(0);
                cellStarted = false;
            } else if (c == '\n') {
                row.add(cell.toString());
                cell.setLength(0);
                cellStarted = false;
                all.add(row);
                row = new ArrayList<>();
            } else if (c != '\r') {
                cell.append(c);
                cellStarted = true;
            }
        }
        // Flush any trailing row when the input does not end with a newline.
        if (cellStarted || cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            all.add(row);
        }
        if (all.isEmpty()) {
            return new ExportTable(List.of(), List.of());
        }
        return new ExportTable(all.get(0), all.subList(1, all.size()));
    }

    /**
     * Determine column type strictly from the column name rather than inspecting cell values.
     *
     * <p>Inferring types from cell values would make a percentage column look like {@code integer}
     * when all rows happen to be {@code 0} in one snapshot and {@code decimal} in another, breaking
     * typed CI parsers. Column suffixes already follow a strict convention ({@code _ns},
     * {@code _bytes}, {@code _percent}), providing a deterministic type contract.
     */
    static String typeOf(String column) {
        if (column.endsWith("_percent")) {
            return "decimal";
        }
        if (column.endsWith("_ns") || column.endsWith("_bytes") || column.endsWith("_count")
                || column.endsWith("_id") || column.equals("rank") || column.equals("row")
                || column.equals("parent_row") || column.equals("depth")) {
            return "integer";
        }
        return "text";
    }

    /** Numeric columns are right-aligned in rendered tables, using the same rule as {@link #typeOf}. */
    static boolean isNumeric(String column) {
        return !"text".equals(typeOf(column));
    }
}
