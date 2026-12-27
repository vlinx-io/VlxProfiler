package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.FlameGraph;
import io.vlinx.profiler.snapshot.SnapshotMeta;

import java.util.Locale;

/**
 * Render a {@link FlameGraph} as a standalone, interactive SVG document.
 *
 * <p><b>No external resources are referenced</b>: styles and interactive scripts are inlined,
 * frame colors are precomputed into attributes, and only generic monospace font families are used.
 * This ensures archived CI artifacts remain usable years later on air-gapped machines without
 * depending on external CDNs.
 *
 * <p>Frame coordinates are stored as nanosecond spans from {@link FlameGraph} and projected onto
 * the canvas width by the inline layout script, so initial rendering and click-to-zoom share the
 * exact same coordinate formula.
 */
final class FlameSvgRenderer {

    private static final int PAD_X = 10;
    private static final int HEADER = 52;
    private static final int FOOTER = 30;
    private static final int ROW_HEIGHT = 16;
    private static final int FONT_SIZE = 12;
    /** Omit text labels on frames narrower than this pixel threshold to avoid illegible clutter. */
    private static final double MIN_TEXT_PX = 24;

    private FlameSvgRenderer() {
    }

    static void render(FlameGraph graph, SnapshotMeta meta, int width,
                       double minWidthPercent, StringBuilder out) {
        long total = graph.totalWidth();
        int depth = Math.max(1, graph.maxDepth());
        int plotWidth = width - 2 * PAD_X;
        int height = HEADER + depth * ROW_HEIGHT + FOOTER;
        double minWidthNanos = total * Math.max(0, minWidthPercent) / 100.0;

        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        out.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(width)
                .append("\" height=\"").append(height)
                .append("\" viewBox=\"0 0 ").append(width).append(' ').append(height)
                .append("\" font-family=\"ui-monospace, SFMono-Regular, Menlo, Consolas, monospace\">\n");

        style(out);

        out.append("<rect id=\"bg\" class=\"bg\" x=\"0\" y=\"0\" width=\"").append(width)
                .append("\" height=\"").append(height).append("\"/>\n");

        // Count frames that pass --min-width first so the subtitle reflects what is actually drawn.
        int visible = 0;
        for (int i = 0; i < graph.rectCount(); i++) {
            long w = graph.widthOf(i);
            if (w > 0 && w >= minWidthNanos) {
                visible++;
            }
        }

        String title = "CPU Flame Graph";
        String subtitle = subtitle(meta, graph, total, visible);
        out.append("<text class=\"title\" x=\"").append(PAD_X).append("\" y=\"22\">")
                .append(escape(title)).append("</text>\n");
        out.append("<text class=\"sub\" x=\"").append(PAD_X).append("\" y=\"40\">")
                .append(escape(subtitle)).append("</text>\n");
        out.append("<text id=\"reset\" class=\"reset\" x=\"").append(width - PAD_X)
                .append("\" y=\"22\" text-anchor=\"end\">Reset Zoom</text>\n");

        out.append("<g id=\"frames\">\n");
        int drawn = 0;
        for (int i = 0; i < graph.rectCount(); i++) {
            long w = graph.widthOf(i);
            if (w <= 0 || w < minWidthNanos) {
                continue;
            }
            int d = graph.depthOf(i);
            int y = HEADER + (depth - 1 - d) * ROW_HEIGHT;
            String label = graph.labelOf(i);
            String escaped = escape(label);
            out.append("<g class=\"fr\" data-x=\"").append(graph.startOf(i))
                    .append("\" data-w=\"").append(w)
                    .append("\" data-n=\"").append(escaped)
                    .append("\" data-t=\"").append(escape(detail(label, w, total)))
                    .append("\">");
            out.append("<title>").append(escaped).append('\n')
                    .append(escape(detail(label, w, total))).append("</title>");
            out.append("<rect y=\"").append(y).append("\" height=\"").append(ROW_HEIGHT - 1)
                    .append("\" x=\"0\" width=\"0\" fill=\"").append(color(label)).append("\"/>");
            out.append("<text class=\"lbl\" y=\"").append(y + ROW_HEIGHT - 4)
                    .append("\" x=\"0\"></text>");
            out.append("</g>\n");
            drawn++;
        }
        out.append("</g>\n");

        out.append("<text id=\"detail\" class=\"detail\" x=\"").append(PAD_X)
                .append("\" y=\"").append(height - 10).append("\"></text>\n");

        script(out, plotWidth, total, drawn);
        out.append("</svg>\n");
    }

    private static void style(StringBuilder out) {
        // Dark mode adjusts only background and text colors while keeping frame fills identical
        // so screenshots taken across light/dark machines remain visually comparable.
        out.append("<style><![CDATA[\n")
                .append(".bg{fill:#fdfcfb}\n")
                .append(".title{font-size:15px;font-weight:600;fill:#1c1917}\n")
                .append(".sub{font-size:11px;fill:#78716c}\n")
                .append(".detail{font-size:11px;fill:#44403c}\n")
                .append(".reset{font-size:11px;fill:#0369a1;cursor:pointer;text-decoration:underline}\n")
                .append(".lbl{font-size:").append(FONT_SIZE)
                .append("px;fill:#1c1917;pointer-events:none}\n")
                .append(".fr{cursor:pointer}\n")
                .append(".fr rect{stroke:rgba(0,0,0,.12);stroke-width:.5}\n")
                .append(".fr:hover rect{stroke:#1c1917;stroke-width:1.2}\n")
                .append("@media (prefers-color-scheme: dark){\n")
                .append(".bg{fill:#1c1917}.title{fill:#fafaf9}.sub{fill:#a8a29e}")
                .append(".detail{fill:#e7e5e4}.reset{fill:#7dd3fc}\n")
                .append(".fr rect{stroke:rgba(255,255,255,.18)}.fr:hover rect{stroke:#fafaf9}\n")
                .append("}\n")
                .append("]]></style>\n");
    }

    /**
     * Zoom by recomputing each frame's {@code x} and {@code width} rather than applying an SVG
     * {@code transform}, which would distort glyph aspect ratios horizontally.
     */
    private static void script(StringBuilder out, int plotWidth, long total, int frameCount) {
        out.append("<script type=\"text/javascript\"><![CDATA[\n");
        out.append("var PAD=").append(PAD_X).append(",PLOT=").append(plotWidth)
                .append(",TOTAL=").append(total).append(",CHAR=")
                .append(String.format(Locale.ROOT, "%.2f", FONT_SIZE * 0.6))
                .append(",MINTEXT=").append((int) MIN_TEXT_PX).append(";\n");
        out.append("""
                var frames=[].slice.call(document.querySelectorAll('.fr'));
                var detail=document.getElementById('detail');
                var view0=0,view1=TOTAL;
                function layout(){
                  var span=view1-view0; if(span<=0){span=1;}
                  var scale=PLOT/span;
                  for(var i=0;i<frames.length;i++){
                    var g=frames[i];
                    var x=+g.getAttribute('data-x'),w=+g.getAttribute('data-w');
                    var a=x>view0?x:view0, b=(x+w)<view1?(x+w):view1;
                    var rect=g.firstElementChild.nextElementSibling, txt=rect.nextElementSibling;
                    if(b<=a){g.style.display='none';continue;}
                    var px=PAD+(a-view0)*scale, pw=(b-a)*scale;
                    if(pw<0.4){g.style.display='none';continue;}
                    g.style.display='';
                    rect.setAttribute('x',px.toFixed(2));
                    rect.setAttribute('width',pw.toFixed(2));
                    if(pw<MINTEXT){txt.textContent='';continue;}
                    var name=g.getAttribute('data-n');
                    var room=Math.floor((pw-6)/CHAR);
                    txt.setAttribute('x',(px+3).toFixed(2));
                    txt.textContent=name.length<=room?name:(room>2?name.slice(0,room-1)+'\\u2026':'');
                  }
                }
                function zoom(g){
                  view0=+g.getAttribute('data-x');
                  view1=view0+(+g.getAttribute('data-w'));
                  layout();
                }
                for(var i=0;i<frames.length;i++){
                  (function(g){
                    g.addEventListener('click',function(e){e.stopPropagation();zoom(g);});
                    g.addEventListener('mouseenter',function(){
                      detail.textContent=g.getAttribute('data-n')+'  '+g.getAttribute('data-t');
                    });
                    g.addEventListener('mouseleave',function(){detail.textContent='';});
                  })(frames[i]);
                }
                function reset(){view0=0;view1=TOTAL;layout();}
                document.getElementById('reset').addEventListener('click',reset);
                document.getElementById('bg').addEventListener('click',reset);
                document.addEventListener('keydown',function(e){if(e.key==='Escape'){reset();}});
                layout();
                """);
        out.append("]]></script>\n");
    }

    private static String subtitle(SnapshotMeta meta, FlameGraph graph, long total, int visible) {
        StringBuilder sb = new StringBuilder();
        String process = meta.processName();
        if (process != null && !process.isBlank()) {
            sb.append(process).append("  ");
        }
        String jvm = meta.jvmVersion();
        if (jvm != null && !jvm.isBlank()) {
            sb.append("JVM ").append(jvm).append("  ");
        }
        sb.append("Total ").append(VlxCli.humanNanos(total));
        sb.append("  ").append(visible).append('/').append(graph.rectCount()).append(" frames shown");
        sb.append("  max depth ").append(graph.maxDepth());
        return sb.toString();
    }

    private static String detail(String label, long width, long total) {
        return VlxCli.humanNanos(width) + " ("
                + CsvWriter.percent(width, total) + "%)";
    }

    /**
     * Derive a deterministic warm color from the method label so the same method always renders
     * in the same color across before/after snapshots.
     */
    private static String color(String label) {
        int h = 0;
        for (int i = 0; i < label.length(); i++) {
            h = h * 31 + label.charAt(i);
        }
        double t = (Math.abs(h) % 1000) / 1000.0;
        int r = 205 + (int) (50 * t);
        int g = 30 + (int) (200 * fract(t * 7.3));
        int b = 30 + (int) (45 * fract(t * 3.1));
        return String.format(Locale.ROOT, "#%02x%02x%02x", r, g, b);
    }

    private static double fract(double v) {
        return v - Math.floor(v);
    }

    static String escape(String text) {
        StringBuilder sb = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&apos;");
                default -> {
                    // XML 1.0 forbids control characters below 0x20 (except tab/LF/CR) even when escaped.
                    if (c < 0x20 && c != '\t' && c != '\n') {
                        sb.append(' ');
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
