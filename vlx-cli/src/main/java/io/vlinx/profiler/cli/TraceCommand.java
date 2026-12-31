package io.vlinx.profiler.cli;

import io.vlinx.profiler.engine.TraceIndex;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.TraceSpanCursor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Inspects Request Tracing spans in one or two snapshots: lists traces in a snapshot, drills into
 * spans of a single trace within the process, or correlates cross-process hops across two snapshots.
 *
 * <p>Usage:
 * <pre>
 *   vlx trace &lt;snapshot&gt; [-n limit]              List traces sorted by longest span
 *   vlx trace &lt;snapshot&gt; --sort wait             Sort by wait time (also busy/time/spans)
 *   vlx trace &lt;snapshot&gt; --id &lt;trace-id&gt;         Show every local span of a single trace
 *   vlx trace &lt;snapshotA&gt; &lt;snapshotB&gt; --linked   Show traces shared across two processes
 * </pre>
 *
 * <p>Wait time and unparked wall-clock time are reported separately. Unmeasured and incomplete
 * spans are marked explicitly rather than treating zero as zero wait or calling unparked
 * wall-clock time actual CPU time.
 */
public final class TraceCommand {

    private TraceCommand() {
    }

    public static void run(String[] args) throws Exception {
        List<String> files = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("-")) {
                if ("-n".equals(args[i]) || "--id".equals(args[i])
                        || "--sort".equals(args[i])) {
                    i++;
                }
                continue;
            }
            files.add(args[i]);
        }
        if (files.isEmpty()) {
            System.err.println("Usage: vprof trace <snapshot> [-n limit] [--id <trace-id>]");
            System.exit(1);
        }
        int limit = Integer.parseInt(VlxCli.option(args, "-n", "25"));
        String wantedId = VlxCli.option(args, "--id", null);
        String sort = VlxCli.option(args, "--sort", "longest");
        boolean linked = VlxCli.flag(args, "--linked") || files.size() > 1;

        Path first = Path.of(files.get(0));
        if (!Files.isReadable(first)) {
            System.err.println("Cannot read file: " + first);
            System.exit(2);
        }

        if (linked && files.size() > 1) {
            printLinked(first, Path.of(files.get(1)), limit);
            return;
        }

        try (SnapshotReader reader = SnapshotReader.open(first)) {
            TraceSpanCursor spans = reader.traceSpans();
            if (spans.isEmpty()) {
                System.err.println("This snapshot contains no trace data. Pass trace=true in "
                        + "the -javaagent arguments and enable HTTP server or client probes "
                        + "to propagate trace headers.");
                System.exit(3);
            }
            TraceIndex index = new TraceIndex(spans);
            if (wantedId != null) {
                printOne(index, wantedId);
            } else {
                printList(reader, index, limit, sort);
            }
        }
    }

    private static void printList(SnapshotReader reader, TraceIndex index, int limit,
                                  String sort) {
        TraceSpanCursor spans = index.spans();
        System.out.printf("Total %d traces, %d spans%n", index.traceCount(), spans.size());
        long injectFailed = reader.meta().getLong("trace.injectFailed", 0);
        long continued = reader.meta().getLong("trace.continued", 0);
        System.out.printf("%d spans continued from upstream traces; outbound header injection "
                        + "succeeded %d times, failed %d times%n",
                continued, reader.meta().getLong("trace.injected", 0), injectFailed);
        if (injectFailed > 0) {
            // Highlight injection failures prominently: downstream snapshots for those hops
            // cannot correlate trace IDs, which otherwise looks like missing downstream capture.
            System.out.println("  Note: failed to inject trace headers into " + injectFailed
                    + " outbound requests; downstream snapshots for those hops will start separate"
                    + " traces. Request objects in OkHttp and java.net.http are immutable.");
        }
        System.out.println();
        int missing=0,incomplete=0;
        for(int i=0;i<spans.size();i++){if(!spans.waitMeasuredAt(i))missing++;else if(!spans.waitCompleteAt(i))incomplete++;}
        System.out.printf("Wait measurement: %d unmeasured, %d incomplete; unparked values are wall-clock differences, not actual CPU time%n%n",missing,incomplete);
        System.out.printf("%-34s %6s %6s %6s  %-10s %-10s %-10s %s%n",
                "Trace ID", "Spans", "Server", "Client", "Longest", "Unparked", "Wait", "Entry");
        List<TraceIndex.Trace> all = index.sorted(sort);
        for (int i = 0; i < all.size() && i < limit; i++) {
            TraceIndex.Trace trace = all.get(i);
            System.out.printf("%-34s %6d %6d %6d  %-10s %-10s %-10s %s%n",
                    trace.traceId(), trace.spanCount(), trace.serverSpans(),
                    trace.clientSpans(), micros(trace.longestSpanNanos()),
                    uncovered(spans.waitSummary(trace.spanIndexes())), waiting(spans.waitSummary(trace.spanIndexes())),
                    spans.nameAt(trace.rootSpanIndex()));
        }
    }

    private static void printOne(TraceIndex index, String traceId) {
        TraceIndex.Trace trace = index.find(traceId);
        if (trace == null) {
            System.err.println("Trace not found in this snapshot: " + traceId);
            System.exit(3);
            return;
        }
        TraceSpanCursor spans = index.spans();
        System.out.printf("Trace %s: %d spans in this process%n", traceId, trace.spanCount());
        // Clarify that local span time is not end-to-end latency because remote hops reside in other snapshots.
        System.out.printf("In-process span time: %s (not end-to-end latency; spans in other processes are not in this snapshot)%n%n",
                micros(trace.localSpanNanos()));
        TraceSpanCursor.WaitSummary summary=spans.waitSummary(trace.spanIndexes());
        System.out.printf("Total unparked wall time across spans: %s, measured wait total: %s (not actual CPU time)%n",uncovered(summary),waiting(summary));
        System.out.printf("Wait measurement: %d unmeasured, %d incomplete%n%n",summary.unmeasuredSpans,summary.incompleteSpans);
        System.out.printf("%-18s %-18s %-8s %-10s %-10s %-10s %s%n",
                "Span ID", "Parent Span", "Kind", "Duration", "Unparked", "Wait", "Name");
        for (int i : trace.spanIndexes()) {
            String parent = spans.parentSpanIdAt(i) == 0 ? "(none, local root)"
                    : spans.parentSpanIdHexAt(i);
            System.out.printf("%-18s %-18s %-8s %-10s %-10s %-10s %s%n",
                    spans.spanIdHexAt(i), parent, spans.kindNameAt(i),
                    micros(spans.durationNanosAt(i)), spans.waitCompleteAt(i) ? micros(spans.busyNanosAt(i)) : spans.waitMeasuredAt(i)?"incomplete":"unmeasured",
                    spans.waitMeasuredAt(i) ? micros(spans.waitNanosAt(i)) + (spans.waitCompleteAt(i) ? "" : " (incomplete)") : "unmeasured", spans.nameAt(i));
        }
    }

    /** Prints traces present in both snapshots to inspect cross-process hops. */
    private static void printLinked(Path a, Path b, int limit) throws Exception {
        try (SnapshotReader ra = SnapshotReader.open(a);
             SnapshotReader rb = SnapshotReader.open(b)) {
            TraceIndex ia = new TraceIndex(ra.traceSpans());
            TraceIndex ib = new TraceIndex(rb.traceSpans());
            if (ia.isEmpty() || ib.isEmpty()) {
                System.err.println("At least one snapshot has no trace data; cannot compare.");
                System.exit(3);
            }
            List<TraceIndex.Trace> shared = new ArrayList<>();
            for (TraceIndex.Trace trace : ia.sorted("longest")) {
                if (ib.find(trace.traceId()) != null) {
                    shared.add(trace);
                }
            }
            System.out.printf("%s: %d traces%n%s: %d traces%nShared traces: %d%n%n",
                    a.getFileName(), ia.traceCount(), b.getFileName(), ib.traceCount(),
                    shared.size());
            if (shared.isEmpty()) {
                System.out.println("No shared traces found between the two snapshots. Either they "
                        + "were not recorded during the same requests, or trace headers were not "
                        + "propagated (check trace.injectFailed in both snapshots).");
                return;
            }
            System.out.printf("%-34s %10s %10s  %s%n", "Trace ID", a.getFileName(),
                    b.getFileName(), "Entry");
            for (int i = 0; i < shared.size() && i < limit; i++) {
                TraceIndex.Trace trace = shared.get(i);
                TraceIndex.Trace other = ib.find(trace.traceId());
                System.out.printf("%-34s %4d spans %4d spans  %s%n", trace.traceId(),
                        trace.spanCount(), other.spanCount(),
                        ia.spans().nameAt(trace.rootSpanIndex()));
            }
        }
    }

    private static String uncovered(TraceSpanCursor.WaitSummary s) {
        return s.complete()?micros(s.uncoveredWallNanos):s.unmeasuredSpans>0?"unmeasured":"incomplete";
    }
    private static String waiting(TraceSpanCursor.WaitSummary s) {
        if(s.measuredSpans==0)return "unmeasured";
        return micros(s.measuredWaitNanos)+(s.unmeasuredSpans>0?" (partial)":s.incompleteSpans>0?" (incomplete)":"");
    }

    private static String micros(long nanos) {
        if (nanos >= 1_000_000_000L) {
            return String.format("%.2f s", nanos / 1e9);
        }
        if (nanos >= 1_000_000L) {
            return String.format("%.2f ms", nanos / 1e6);
        }
        return String.format("%.0f us", nanos / 1e3);
    }
}
