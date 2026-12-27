package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.TraceSpanCursor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Indexes flat trace spans in a single snapshot by trace ID for Request Tracing analysis.
 *
 * <p>Groups spans sharing the same trace ID and computes local timing summaries (start timestamp,
 * local wall-clock span, longest individual span, total wait/busy time, and local entry root span).
 *
 * <p><b>Process-local scope:</b> a distributed trace typically crosses multiple processes, whereas
 * a single snapshot contains only spans recorded inside this JVM. Consequently,
 * {@link Trace#localSpanNanos()} reflects this process's local wall-clock window rather than the
 * end-to-end distributed request latency.
 */
public final class TraceIndex {

    /** Process-local view of a single trace within this snapshot. */
    public static final class Trace {
        private final String traceId;
        private final List<Integer> spanIndexes = new ArrayList<>();
        private long firstNanos = Long.MAX_VALUE;
        private long lastEndNanos;
        private long longestSpanNanos;
        private long waitNanos;
        private long busyNanos;
        private int rootSpan = -1;
        private int serverSpans;
        private int clientSpans;

        Trace(String traceId) {
            this.traceId = traceId;
        }

        public String traceId() {
            return traceId;
        }

        /** Cursor indices of spans belonging to this trace in snapshot order. */
        public List<Integer> spanIndexes() {
            return spanIndexes;
        }

        public int spanCount() {
            return spanIndexes.size();
        }

        public long startNanos() {
            return firstNanos == Long.MAX_VALUE ? 0 : firstNanos;
        }

        /**
         * Wall-clock span from earliest start to latest finish recorded inside this process
         * (not end-to-end distributed latency across remote services).
         */
        public long localSpanNanos() {
            return lastEndNanos - startNanos();
        }

        /** Duration of the longest individual span recorded for this trace in this snapshot. */
        public long longestSpanNanos() {
            return longestSpanNanos;
        }

        /**
         * Sum of wait durations across all local spans of this trace in nanoseconds (additive
         * across concurrent threads rather than a wall-clock interval).
         */
        public long waitNanos() {
            return waitNanos;
        }

        /** Sum of active execution durations ({@code duration - wait}) across all local spans. */
        public long busyNanos() {
            return busyNanos;
        }

        public int serverSpans() {
            return serverSpans;
        }

        public int clientSpans() {
            return clientSpans;
        }

        /**
         * Cursor index of the entry span for this trace in this process: prefers a true root span
         * ({@code parentSpanId == 0}) over a span whose parent lives in a remote process.
         */
        public int rootSpanIndex() {
            return rootSpan;
        }
    }

    private final TraceSpanCursor spans;
    private final Map<String, Trace> traces = new LinkedHashMap<>();
    /** Set of all span IDs present in this snapshot, used to test whether a parent span is remote. */
    private final java.util.HashSet<Long> localSpanIds = new java.util.HashSet<>();

    public TraceIndex(TraceSpanCursor spans) {
        this.spans = spans;
        build();
    }

    private void build() {
        for (int i = 0; i < spans.size(); i++) {
            localSpanIds.add(spans.spanIdAt(i));
        }
        for (int i = 0; i < spans.size(); i++) {
            Trace trace = traces.computeIfAbsent(spans.traceIdAt(i), Trace::new);
            trace.spanIndexes.add(i);
            long start = spans.timestampAt(i);
            long end = start + spans.durationNanosAt(i);
            trace.firstNanos = Math.min(trace.firstNanos, start);
            trace.lastEndNanos = Math.max(trace.lastEndNanos, end);
            trace.longestSpanNanos = Math.max(trace.longestSpanNanos, spans.durationNanosAt(i));
            trace.waitNanos += spans.waitNanosAt(i);
            trace.busyNanos += spans.busyNanosAt(i);
            if (spans.kindAt(i) == VlxFormat.TRACE_KIND_SERVER) {
                trace.serverSpans++;
            } else if (spans.kindAt(i) == VlxFormat.TRACE_KIND_CLIENT) {
                trace.clientSpans++;
            }
            long parent = spans.parentSpanIdAt(i);
            // Prefer a true root span (parent == 0) over a callback span with a remote parent,
            // because a callback finishes earlier than the outbound initiating span.
            if (parent == 0) {
                if (trace.rootSpan < 0 || spans.parentSpanIdAt(trace.rootSpan) != 0) {
                    trace.rootSpan = i;
                }
            } else if (trace.rootSpan < 0 && !localSpanIds.contains(parent)) {
                trace.rootSpan = i;
            }
        }
        for (Trace trace : traces.values()) {
            if (trace.rootSpan < 0 && !trace.spanIndexes.isEmpty()) {
                // Fallback when recording started mid-trace and every captured span had a local parent.
                trace.rootSpan = trace.spanIndexes.get(0);
            }
        }
    }

    public TraceSpanCursor spans() {
        return spans;
    }

    /**
     * Returns {@code true} if {@code spanIndex} has a non-zero parent span ID that does not exist
     * in this snapshot (evaluated per span so multiple re-entrant server calls from a remote
     * caller are all recognized as having remote parents).
     */
    public boolean parentIsRemote(int spanIndex) {
        long parent = spans.parentSpanIdAt(spanIndex);
        return parent != 0 && !localSpanIds.contains(parent);
    }

    public int traceCount() {
        return traces.size();
    }

    public boolean isEmpty() {
        return traces.isEmpty();
    }

    public Trace find(String traceId) {
        return traceId == null ? null : traces.get(traceId);
    }

    /**
     * Returns traces sorted by the requested criterion, breaking ties deterministically by trace ID.
     *
     * @param sort {@code longest} (default), {@code time}, {@code spans}, {@code wait}, or {@code busy}
     */
    public List<Trace> sorted(String sort) {
        List<Trace> all = new ArrayList<>(traces.values());
        Comparator<Trace> order;
        switch (sort == null ? "longest" : sort) {
            case "time":
                order = Comparator.comparingLong(Trace::startNanos);
                break;
            case "spans":
                order = Comparator.comparingInt(Trace::spanCount).reversed();
                break;
            case "wait":
                order = Comparator.comparingLong(Trace::waitNanos).reversed();
                break;
            case "busy":
                order = Comparator.comparingLong(Trace::busyNanos).reversed();
                break;
            default:
                order = Comparator.comparingLong(Trace::longestSpanNanos).reversed();
        }
        all.sort(order.thenComparing(Trace::traceId));
        return all;
    }
}
