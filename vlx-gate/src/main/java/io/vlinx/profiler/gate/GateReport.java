package io.vlinx.profiler.gate;

import java.util.List;
import java.util.Locale;

/**
 * Complete result of a gate evaluation run.
 *
 * <p>Rendered in two forms: human-readable text printed directly to build logs, and machine-readable
 * JSON written to a file so CI pipelines can plot trends or inspect verdicts without scraping logs.
 */
public record GateReport(List<Finding> findings, String baselinePath, String currentPath,
                         boolean instrumentMode) {

    /** Returns {@code true} only if no finding is blocking (including {@link Finding.Verdict#UNDECIDED}). */
    public boolean passed() {
        return findings.stream().noneMatch(Finding::blocking);
    }

    public long blockingCount() {
        return findings.stream().filter(Finding::blocking).count();
    }

    /** Human-readable summary for build logs. */
    public String toText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Performance regression gate: ").append(passed() ? "PASSED" : "FAILED").append('\n');
        sb.append("  Baseline snapshot  ").append(baselinePath).append('\n');
        sb.append("  Current snapshot   ").append(currentPath).append('\n');
        sb.append("  Capture mode       ").append(instrumentMode
                ? "instrumentation (exact invocation counts and timings)"
                : "sampling (estimated method timings)").append('\n');
        for (Finding f : findings) {
            String mark = switch (f.verdict()) {
                case PASS -> "  · ";
                case FAIL -> "  ✗ ";
                case UNDECIDED -> "  ? ";
            };
            sb.append(mark).append(f.message()).append('\n');
            if (f.note() != null && !f.note().isBlank()) {
                sb.append("      Note: ").append(f.note()).append('\n');
            }
        }
        if (!passed()) {
            sb.append('\n').append(blockingCount()).append(" rule(s) did not pass. ")
                    .append("If this change is intentional, save the new snapshot as the baseline and re-run.\n");
        }
        return sb.toString();
    }

    /** Machine-readable JSON report, serialized directly to avoid adding a JSON library dependency to build plugins. */
    public String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"passed\": ").append(passed()).append(",\n");
        sb.append("  \"baseline\": \"").append(escape(baselinePath)).append("\",\n");
        sb.append("  \"current\": \"").append(escape(currentPath)).append("\",\n");
        sb.append("  \"mode\": \"").append(instrumentMode ? "instrument" : "sample").append("\",\n");
        sb.append("  \"findings\": [\n");
        for (int i = 0; i < findings.size(); i++) {
            Finding f = findings.get(i);
            sb.append("    {\n");
            sb.append("      \"target\": \"").append(escape(f.target())).append("\",\n");
            sb.append("      \"metric\": \"").append(escape(f.metricName())).append("\",\n");
            sb.append("      \"verdict\": \"").append(f.verdict().name().toLowerCase(Locale.ROOT))
                    .append("\",\n");
            sb.append("      \"unit\": \"").append(f.unit().name().toLowerCase(Locale.ROOT))
                    .append("\",\n");
            sb.append("      \"baseline\": ").append(f.baseline()).append(",\n");
            sb.append("      \"current\": ").append(f.current()).append(",\n");
            sb.append("      \"driftPercent\": ")
                    .append(Double.isNaN(f.driftPercent()) ? "null"
                            : String.format(Locale.ROOT, "%.4f", f.driftPercent())).append(",\n");
            sb.append("      \"driftLimitPercent\": ")
                    .append(f.driftLimit() == null ? "null"
                            : String.format(Locale.ROOT, "%.4f", f.driftLimit())).append(",\n");
            sb.append("      \"absoluteLimit\": ")
                    .append(f.absoluteLimit() == null ? "null" : f.absoluteLimit()).append(",\n");
            sb.append("      \"message\": \"").append(escape(f.message())).append("\"\n");
            sb.append("    }").append(i + 1 < findings.size() ? "," : "").append('\n');
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String escape(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
