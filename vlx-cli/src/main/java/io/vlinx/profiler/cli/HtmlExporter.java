package io.vlinx.profiler.cli;

import io.vlinx.profiler.snapshot.SnapshotMeta;

import java.util.List;
import java.util.Locale;

/**
 * Render an exported snapshot view as a self-contained single-file HTML report.
 *
 * <p><b>No external resources are referenced.</b> Styles and filtering scripts are fully inlined
 * and only generic system font families are used, so archived reports render identically years
 * later on offline machines without relying on external CDNs.
 *
 * <p>Renders the exact same {@link ExportTable} and column names as CSV, adding human-readable
 * duration/byte subtitles next to raw numbers and inline proportion bars behind percentage cells.
 */
final class HtmlExporter {

    private HtmlExporter() {
    }

    /** Render a tabular view. */
    static void renderTable(String title, String note, SnapshotMeta meta, String snapshotName,
                            ExportTable table, StringBuilder out) {
        List<String> header = table.header();
        head(title, snapshotName, out);
        banner(title, note, meta, snapshotName, table.rows().size(), out);

        out.append("<section class=\"panel\">\n");
        out.append("<div class=\"toolbar\">\n");
        out.append("<input id=\"q\" type=\"search\" placeholder=\"Filter rows...\" "
                + "autocomplete=\"off\" spellcheck=\"false\">\n");
        out.append("<span id=\"count\" class=\"count\">").append(table.rows().size())
                .append(" rows</span>\n");
        out.append("</div>\n");

        out.append("<div class=\"scroll\">\n<table>\n<thead>\n<tr>");
        for (String column : header) {
            out.append("<th").append(ExportTable.isNumeric(column) ? " class=\"num\"" : "")
                    .append('>').append(escape(column)).append("</th>");
        }
        out.append("</tr>\n</thead>\n<tbody>\n");
        for (List<String> row : table.rows()) {
            out.append("<tr>");
            for (int i = 0; i < header.size(); i++) {
                cell(header.get(i), i < row.size() ? row.get(i) : "", out);
            }
            out.append("</tr>\n");
        }
        out.append("</tbody>\n</table>\n</div>\n</section>\n");

        footer(out);
        script(out);
        out.append("</body>\n</html>\n");
    }

    /** Render a Flame Graph by embedding the standalone SVG inside the standard report shell. */
    static void renderSvg(String title, String note, SnapshotMeta meta, String snapshotName,
                          CharSequence svg, StringBuilder out) {
        head(title, snapshotName, out);
        banner(title, note, meta, snapshotName, -1, out);
        out.append("<section class=\"panel flame\">\n");
        // Strip the leading XML declaration, which is valid only for standalone SVG documents
        // and would otherwise render as stray text above the chart inside HTML.
        out.append(stripXmlDeclaration(svg));
        out.append("\n</section>\n");
        footer(out);
        out.append("</body>\n</html>\n");
    }

    // ---------------- Page skeleton ----------------

    private static void head(String title, String snapshotName, StringBuilder out) {
        out.append("<!doctype html>\n<html lang=\"en\">\n<head>\n");
        out.append("<meta charset=\"utf-8\">\n");
        out.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n");
        out.append("<title>").append(escape(title)).append(" · ").append(escape(snapshotName))
                .append("</title>\n<style>\n").append(CSS).append("</style>\n</head>\n<body>\n");
    }

    private static void banner(String title, String note, SnapshotMeta meta, String snapshotName,
                               int rowCount, StringBuilder out) {
        out.append("<header class=\"top\">\n<h1>").append(escape(title)).append("</h1>\n");
        out.append("<p class=\"note\">").append(escape(note)).append("</p>\n<div class=\"chips\">");
        chip("Snapshot", snapshotName, out);
        chip("Process", meta.get("process.name"), out);
        chip("JVM", meta.get("jvm.version"), out);
        chip("OS", join(meta.get("os.name"), meta.get("os.arch")), out);
        chip("Sampler", meta.get("sampler.kind"), out);
        long duration = meta.getLong("recording.durationNanos", -1);
        if (duration > 0) {
            chip("Duration", VlxCli.humanNanos(duration), out);
        }
        if (rowCount >= 0) {
            chip("Rows", Integer.toString(rowCount), out);
        }
        out.append("</div>\n</header>\n");
    }

    private static void chip(String name, String value, StringBuilder out) {
        if (value == null || value.isBlank()) {
            return;
        }
        out.append("<span class=\"chip\"><b>").append(escape(name)).append("</b>")
                .append(escape(value)).append("</span>");
    }

    private static String join(String a, String b) {
        if (a == null || a.isBlank()) {
            return b;
        }
        return b == null || b.isBlank() ? a : a + " " + b;
    }

    private static void footer(StringBuilder out) {
        out.append("<footer class=\"foot\">Generated by vprof export. "
                + "Self-contained and ready for offline archiving.</footer>\n");
    }

    private static void script(StringBuilder out) {
        // Lightweight client-side substring filter over table rows with zero external dependencies.
        out.append("""
                <script>
                (function () {
                  var box = document.getElementById('q');
                  var counter = document.getElementById('count');
                  var rows = Array.prototype.slice.call(
                      document.querySelectorAll('tbody tr'));
                  var text = rows.map(function (r) {
                    return r.textContent.toLowerCase();
                  });
                  box.addEventListener('input', function () {
                    var q = box.value.trim().toLowerCase();
                    var shown = 0;
                    for (var i = 0; i < rows.length; i++) {
                      var hit = q === '' || text[i].indexOf(q) >= 0;
                      rows[i].hidden = !hit;
                      if (hit) { shown++; }
                    }
                    counter.textContent = shown === rows.length
                        ? shown + ' rows' : shown + ' / ' + rows.length + ' rows';
                  });
                })();
                </script>
                """);
    }

    // ---------------- Cells ----------------

    private static void cell(String column, String value, StringBuilder out) {
        String type = ExportTable.typeOf(column);
        if ("decimal".equals(type) && column.endsWith("_percent")) {
            percentCell(value, out);
            return;
        }
        if ("integer".equals(type)) {
            out.append("<td class=\"num\">").append(escape(group(value)));
            String human = human(column, value);
            if (human != null) {
                out.append("<i>").append(escape(human)).append("</i>");
            }
            out.append("</td>");
            return;
        }
        out.append(ExportTable.isNumeric(column) ? "<td class=\"num\">" : "<td>")
                .append(escape(value)).append("</td>");
    }

    /** Draw a horizontal fill bar behind percentage cells so dominant rows stand out at a glance. */
    private static void percentCell(String value, StringBuilder out) {
        double percent;
        try {
            percent = Double.parseDouble(value);
        } catch (NumberFormatException e) {
            out.append("<td class=\"num\">").append(escape(value)).append("</td>");
            return;
        }
        double width = Math.max(0, Math.min(100, percent));
        out.append("<td class=\"num bar\"><span class=\"fill\" style=\"width:")
                .append(String.format(Locale.ROOT, "%.2f", width))
                .append("%\"></span><span class=\"pv\">")
                .append(escape(value)).append("%</span></td>");
    }

    /** Format nanosecond and byte quantities into human-readable units alongside the raw value. */
    private static String human(String column, String value) {
        long number;
        try {
            number = Long.parseLong(value);
        } catch (NumberFormatException e) {
            return null;
        }
        // Skip small numbers where the formatted representation adds only visual noise (e.g. "24 B").
        if (column.endsWith("_ns") && number >= 1000) {
            return VlxCli.humanNanos(number);
        }
        if (column.endsWith("_bytes") && number >= 1024) {
            return VlxCli.humanBytes(number);
        }
        return null;
    }

    /** Insert thousands separators into 5+ digit integers for quick magnitude comparison. */
    private static String group(String value) {
        int start = value.startsWith("-") ? 1 : 0;
        for (int i = start; i < value.length(); i++) {
            if (value.charAt(i) < '0' || value.charAt(i) > '9') {
                return value;
            }
        }
        int digits = value.length() - start;
        if (digits <= 4) {
            return value;
        }
        StringBuilder sb = new StringBuilder(value.length() + digits / 3);
        sb.append(value, 0, start);
        int lead = digits % 3 == 0 ? 3 : digits % 3;
        sb.append(value, start, start + lead);
        for (int i = start + lead; i < value.length(); i += 3) {
            sb.append(',').append(value, i, i + 3);
        }
        return sb.toString();
    }

    static String stripXmlDeclaration(CharSequence svg) {
        String text = svg.toString();
        if (text.startsWith("<?xml")) {
            int end = text.indexOf("?>");
            if (end > 0) {
                return text.substring(end + 2).stripLeading();
            }
        }
        return text;
    }

    private static String escape(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            String replacement = switch (c) {
                case '<' -> "&lt;";
                case '>' -> "&gt;";
                case '&' -> "&amp;";
                case '"' -> "&quot;";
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

    /**
     * Inline stylesheet following {@code prefers-color-scheme} so locally opened reports match
     * the viewer's OS light/dark theme automatically.
     */
    private static final String CSS = """
            :root {
              --bg: #f6f7f9; --card: #ffffff; --ink: #1b1f24; --muted: #6b7684;
              --line: #e3e6ea; --accent: #2f6feb; --bar: #dde7fb; --zebra: #fafbfc;
            }
            @media (prefers-color-scheme: dark) {
              :root {
                --bg: #14171a; --card: #1c2024; --ink: #e6e9ee; --muted: #98a2b0;
                --line: #2a3037; --accent: #6ea0ff; --bar: #24334d; --zebra: #1f2429;
              }
            }
            * { box-sizing: border-box; }
            body {
              margin: 0; padding: 24px; background: var(--bg); color: var(--ink);
              font: 14px/1.5 -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
            }
            .top { max-width: 1180px; margin: 0 auto 18px; }
            h1 { margin: 0 0 4px; font-size: 21px; font-weight: 600; letter-spacing: .2px; }
            .note { margin: 0 0 12px; color: var(--muted); }
            .chips { display: flex; flex-wrap: wrap; gap: 8px; }
            .chip {
              background: var(--card); border: 1px solid var(--line); border-radius: 999px;
              padding: 3px 11px; font-size: 12px; color: var(--muted);
            }
            .chip b { font-weight: 600; color: var(--ink); margin-right: 6px; }
            .panel {
              max-width: 1180px; margin: 0 auto; background: var(--card);
              border: 1px solid var(--line); border-radius: 10px; overflow: hidden;
            }
            .toolbar {
              display: flex; align-items: center; gap: 12px;
              padding: 12px 14px; border-bottom: 1px solid var(--line);
            }
            #q {
              flex: 1; min-width: 0; padding: 7px 11px; border: 1px solid var(--line);
              border-radius: 7px; background: var(--bg); color: var(--ink); font: inherit;
            }
            #q:focus { outline: 2px solid var(--accent); outline-offset: -1px; }
            .count { color: var(--muted); font-size: 12px; white-space: nowrap; }
            .scroll { overflow-x: auto; max-height: 78vh; overflow-y: auto; }
            table { border-collapse: collapse; width: 100%; font-size: 13px; }
            thead th {
              position: sticky; top: 0; z-index: 1; background: var(--card);
              text-align: left; font-weight: 600; color: var(--muted);
              padding: 9px 12px; border-bottom: 1px solid var(--line); white-space: nowrap;
            }
            tbody td {
              padding: 7px 12px; border-bottom: 1px solid var(--line);
              vertical-align: top; word-break: break-word;
            }
            tbody tr:nth-child(even) { background: var(--zebra); }
            tbody tr:hover { background: var(--bar); }
            td.num, th.num { text-align: right; white-space: nowrap;
              font-variant-numeric: tabular-nums;
              font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; }
            td.num i { display: block; font-style: normal; color: var(--muted); font-size: 11px; }
            td.bar { position: relative; }
            td.bar .fill {
              position: absolute; left: 0; top: 0; bottom: 0; background: var(--bar);
            }
            td.bar .pv { position: relative; }
            .flame { padding: 12px; overflow-x: auto; }
            .flame svg { max-width: 100%; height: auto; }
            /* Hide the standalone SVG heading when embedded inside the HTML page header */
            .flame svg .title { display: none; }
            .foot {
              max-width: 1180px; margin: 14px auto 0; color: var(--muted); font-size: 12px;
            }
            """;
}
