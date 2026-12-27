package io.vlinx.profiler.engine.diagnosis;

import io.vlinx.profiler.snapshot.ProbeEventCursor;
import io.vlinx.profiler.snapshot.TraceSpanCursor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * N+1 Queries diagnosis: detects SQL templates executed repeatedly inside a single request.
 *
 * <h2>What Makes a Query Pattern N+1</h2>
 *
 * <p>A classic N+1 pattern fetches a list of {@code N} parent rows in one query and then issues
 * {@code N} individual follow-up queries for each row's associated data ({@code 1 + N} round-trips
 * total). Because execution count scales with result-set cardinality, a query that looks harmless
 * on a 10-row dev dataset degrades into thousands of round-trips in production.
 *
 * <h2>Criteria</h2>
 *
 * <p>A normalized SQL template is reported only when both conditions hold:
 *
 * <ol>
 *   <li>It executes at least {@link DiagnosisOptions#nPlusOneMinRepeats()} times (default 20)
 *       within <b>a single request</b>;
 *   <li>At least {@link DiagnosisOptions#nPlusOneMinRequests()} requests (default 1) exhibit that
 *       repetition.
 * </ol>
 *
 * <p>Scoping repeats to <b>a single request</b> is essential: without request boundaries, a normal
 * point-lookup query executed once per request across 10,000 requests would be misreported as N+1.
 * SQL literal normalization ({@code WHERE id = ?}) is already performed by the JDBC probe at
 * capture time.
 *
 * <h2>Determining Request Boundaries</h2>
 *
 * <p>Two boundary mechanisms are supported, preferring trace spans when available:
 *
 * <ol>
 *   <li><b>By request trace</b>: when {@link TraceSpanCursor} data is recorded, each trace ID
 *       defines one request, capturing async/cross-thread queries whose trace context propagated.
 *   <li><b>By split probe</b>: when trace spans are absent but a request-splitting probe (such as
 *       the HTTP server probe) is active, each split-probe event defines a request window on its
 *       thread, and nested same-thread JDBC events within {@code [start, end]} belong to it.
 *       Cross-thread queries cannot be attributed on this path, so unattributed event counts are
 *       surfaced in the evidence and lower confidence when dominant.
 * </ol>
 */
public final class NPlusOneDiagnosis implements Diagnosis {

    public static final String ID = "n-plus-one";

    /** Maximum SQL template characters shown inline in conclusion titles/evidence. */
    private static final int PAYLOAD_MAX_CHARS = 160;

    /** Maximum backward scan steps when resolving nested span intervals on a thread. */
    private static final int LOOKBACK_LIMIT = 64;

    /** Mechanism used to group probe events into single requests. */
    private enum Basis {
        TRACE("Grouped by trace",
                "Each trace represents one request, including cross-thread queries"),
        SPLIT("Grouped by split probe",
                "Each HTTP split-probe event represents one request; same-thread queries enclosed within its time window are attributed to it");

        final String label;
        final String note;

        Basis(String label, String note) {
            this.label = label;
            this.note = note;
        }
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String title() {
        return "N+1 Queries";
    }

    @Override
    public String summary() {
        return "SQL templates executed repeatedly within a single request";
    }

    @Override
    public String unavailableReason(DiagnosisContext context) {
        if (context.probeEvents().count() == 0) {
            // Probe names are colon-separated because commas separate top-level agent options:
            // probes=jdbc,http would silently parse as probes=jdbc plus an unknown http=true key.
            return "No probe events in this snapshot. Attach the Java agent and re-record: "
                    + "-javaagent:vlx-agent.jar=probes=jdbc:http (use a colon between probe names, not a comma).";
        }
        if (basisOf(context) == null) {
            return "No trace spans or split probes in this snapshot, so single-request boundaries "
                    + "cannot be determined. Total SQL execution count alone cannot distinguish "
                    + "repeated per-request queries (N+1) from high request volume. Enable the HTTP "
                    + "probe (-javaagent:vlx-agent.jar=probes=jdbc:http) or add trace=true and re-record.";
        }
        return "";
    }

    /** Selects the request-boundary mechanism for {@code context}, or {@code null} if neither is available. */
    private static Basis basisOf(DiagnosisContext context) {
        if (!context.traceSpans().isEmpty()) {
            return Basis.TRACE;
        }
        if (context.hasSplitProbe()) {
            return Basis.SPLIT;
        }
        return null;
    }

    @Override
    public List<Conclusion> run(DiagnosisContext context) {
        Basis basis = basisOf(context);
        if (basis == null) {
            return List.of();
        }
        ProbeEventCursor events = context.probeEvents();
        DiagnosisOptions options = context.options();

        Containers containers = basis == Basis.TRACE
                ? Containers.fromTraces(context)
                : Containers.fromSplitProbes(context);

        // Per-request execution counts keyed by (requestId << 32) | (payloadIdx & 0xFFFFFFFFL).
        Map<Long, Repeat> perRequest = new HashMap<>();
        Map<Integer, Template> templates = new LinkedHashMap<>();
        long attributed = 0;
        long unattributed = 0;

        for (int i = 0; i < events.count(); i++) {
            if (containers.isContainerEvent(i)) {
                continue;   // A split-probe request event is not a child query of itself
            }
            int request = containers.requestOf(events.threadIdAt(i), events.timeAt(i),
                    events.timeAt(i) + events.durationAt(i));
            if (request < 0) {
                unattributed++;
                continue;
            }
            attributed++;
            int payloadIdx = events.payloadIdxAt(i);
            long key = ((long) request << 32) | (payloadIdx & 0xFFFFFFFFL);
            Repeat repeat = perRequest.computeIfAbsent(key, k -> new Repeat());
            repeat.count++;
            repeat.totalNanos += events.durationAt(i);
            if (repeat.sampleEventId < 0) {
                repeat.sampleEventId = i;
            }
            final int index = i;
            templates.computeIfAbsent(payloadIdx, k -> new Template(events.payloadAt(index)));
        }

        // Roll up per-request repeats onto each SQL template
        for (Map.Entry<Long, Repeat> entry : perRequest.entrySet()) {
            int request = (int) (entry.getKey() >>> 32);
            int payloadIdx = (int) (entry.getKey() & 0xFFFFFFFFL);
            Repeat repeat = entry.getValue();
            Template template = templates.get(payloadIdx);
            template.requestsSeen++;
            if (repeat.count < options.nPlusOneMinRepeats()) {
                continue;
            }
            template.hits++;
            template.totalRepeatNanos += repeat.totalNanos;
            template.totalRepeatCount += repeat.count;
            // Break repeat-count ties in favor of the lowest request index so endpoint labels and
            // sample event IDs stay deterministic rather than varying with HashMap iteration order.
            if (repeat.count > template.maxRepeats
                    || (repeat.count == template.maxRepeats && request < template.worstRequest)) {
                template.maxRepeats = repeat.count;
                template.worstRequest = request;
                template.worstNanos = repeat.totalNanos;
                template.sampleEventId = repeat.sampleEventId;
            }
        }

        List<Conclusion> out = new ArrayList<>();
        for (Template template : templates.values()) {
            if (template.hits < options.nPlusOneMinRequests()
                    || template.maxRepeats < options.nPlusOneMinRepeats()) {
                continue;
            }
            out.add(build(context, basis, containers, template, attributed, unattributed));
        }

        // Rank by total time spent across repeated requests (with deterministic title tie-breaker),
        // prioritizing slow repeated queries over sub-microsecond repeats.
        out.sort(Comparator.comparingLong(Conclusion::impact).reversed()
                .thenComparing(Conclusion::title));
        if (out.size() > options.nPlusOneMaxConclusions()) {
            out = new ArrayList<>(out.subList(0, options.nPlusOneMaxConclusions()));
        }
        return out;
    }

    private Conclusion build(DiagnosisContext context, Basis basis, Containers containers,
                             Template template, long attributed, long unattributed) {
        DiagnosisOptions options = context.options();
        String where = containers.labelOf(template.worstRequest);
        String shortSql = shorten(template.payload);

        Confidence confidence;
        String reason;
        double unattributedShare = attributed + unattributed == 0 ? 0
                : (double) unattributed / (attributed + unattributed);
        if (unattributedShare > 0.5) {
            confidence = Confidence.LOW;
            reason = Evidence.formatPercent(unattributedShare)
                    + " of probe events could not be attributed to any request"
                    + (basis == Basis.SPLIT
                            ? " (likely cross-thread queries invisible to split-probe attribution)"
                            : "")
                    + ", so this conclusion reflects partial visibility.";
        } else if (template.hits >= 3) {
            confidence = Confidence.HIGH;
            reason = "The same per-request repetition appeared across " + template.hits
                    + " requests, indicating a consistent query pattern rather than a one-off batch.";
        } else {
            confidence = Confidence.MEDIUM;
            reason = "Observed in only " + template.hits
                    + " request(s); the pattern matches N+1, though more requests would confirm steady-state behavior.";
        }

        double avgRepeats = (double) template.totalRepeatCount / Math.max(1, template.hits);

        Conclusion.Builder builder = Conclusion.builder(ID)
                .title("SQL executed " + template.maxRepeats + " times in a single \""
                        + where + "\" request, which looks like N+1: " + shortSql)
                .detail("Repeated across " + template.hits + " request(s), averaging "
                        + String.format(java.util.Locale.ROOT, "%.1f", avgRepeats)
                        + " executions per offending request and spending "
                        + Evidence.formatNanos(template.totalRepeatNanos) + " in total. "
                        + "N+1 execution counts scale with row count and often stay hidden on small test datasets.")
                .basis("Requires both: the same SQL template executes at least "
                        + options.nPlusOneMinRepeats() + " times in one request (max observed: "
                        + template.maxRepeats + ") across at least "
                        + options.nPlusOneMinRequests() + " request(s) (observed: "
                        + template.hits + "). The default of 20 is a project heuristic chosen to "
                        + "avoid misreporting endpoints that intentionally run 5-6 fixed lookups. "
                        + "Keys: nplusone.minRepeats and nplusone.minRequests.")
                .confidence(confidence, reason)
                .impact(template.totalRepeatNanos, Conclusion.ImpactUnit.NANOS,
                        "Cumulative execution duration of this SQL template across requests exceeding the repeat threshold.")
                .evidence("SQL Template", shortSql)
                .evidence("Endpoint", where)
                .evidence("Max Executions in One Request", template.maxRepeats + " times")
                .evidence("Requests Exceeding Threshold", template.hits)
                .evidence("Total Requests Touching Template", template.requestsSeen)
                .duration("Total Duration in Repeated Requests", template.totalRepeatNanos)
                .duration("Duration in Worst Request", template.worstNanos)
                .evidence("Request Boundary Basis", basis.label + " - " + basis.note)
                .verify("Drill down from the endpoint to this SQL template in the Probes Hot Spots view, "
                        + "or query /api/sessions/{id}/probes/hotspots."
                        + (template.sampleEventId >= 0
                        ? " Sample probe event #" + template.sampleEventId
                        + " provides a call stack at /api/sessions/{id}/probes/events/"
                        + template.sampleEventId + "." : ""));

        if (unattributed > 0) {
            builder.evidence("Unattributed Probe Events",
                    unattributed + " (" + Evidence.formatPercent(unattributedShare) + ")");
        }
        return builder.build();
    }

    private static String shorten(String payload) {
        String one = payload.replace('\n', ' ').replace('\r', ' ').trim();
        if (one.length() <= PAYLOAD_MAX_CHARS) {
            return one;
        }
        return one.substring(0, PAYLOAD_MAX_CHARS) + "...";
    }

    /** Per-request repetition accumulator for one SQL template. */
    private static final class Repeat {
        long count;
        long totalNanos;
        int sampleEventId = -1;
    }

    /** Cross-request summary for one SQL template. */
    private static final class Template {
        final String payload;
        /** Total requests in which this template executed at least once. */
        long requestsSeen;
        /** Number of requests where execution count met {@code nPlusOneMinRepeats}. */
        long hits;
        long maxRepeats;
        long totalRepeatCount;
        long totalRepeatNanos;
        long worstNanos;
        int worstRequest = -1;
        int sampleEventId = -1;

        Template(String payload) {
            this.payload = payload;
        }
    }

    /**
     * Per-thread sorted interval index representing single-request execution windows.
     *
     * <p>To attribute a probe event on a thread, binary search finds the last interval starting at
     * or before the event start, then scans backward up to {@link #LOOKBACK_LIMIT} intervals for an
     * enclosing window (handling nested trace spans on the same thread).
     */
    private static final class Containers {

        /** Thread ID -> interval indices sorted by start timestamp. */
        private final Map<Integer, int[]> byThread = new HashMap<>();
        private long[] start = new long[0];
        private long[] end = new long[0];
        /** Logical request ID for each interval (multiple spans in one trace share one request ID). */
        private int[] request = new int[0];
        private final List<String> requestLabels = new ArrayList<>();
        /** Marks split-probe events themselves so they are not counted as child queries. */
        private boolean[] containerEvent = new boolean[0];

        static Containers fromTraces(DiagnosisContext context) {
            TraceSpanCursor spans = context.traceSpans();
            Containers c = new Containers();
            c.containerEvent = markSplitProbeEvents(context);
            int n = spans.size();
            c.start = new long[n];
            c.end = new long[n];
            c.request = new int[n];
            Map<String, Integer> traceIds = new LinkedHashMap<>();
            Map<Integer, List<Integer>> perThread = new HashMap<>();
            for (int i = 0; i < n; i++) {
                c.start[i] = spans.timestampAt(i);
                c.end[i] = spans.timestampAt(i) + spans.durationNanosAt(i);
                String traceId = spans.traceIdAt(i);
                Integer id = traceIds.get(traceId);
                if (id == null) {
                    id = traceIds.size();
                    traceIds.put(traceId, id);
                    // Use the first encountered span name as the human-readable endpoint label
                    c.requestLabels.add(labelOfSpan(spans, i, traceId));
                }
                c.request[i] = id;
                perThread.computeIfAbsent(spans.threadIdAt(i), k -> new ArrayList<>()).add(i);
            }
            c.finish(perThread);
            return c;
        }

        private static String labelOfSpan(TraceSpanCursor spans, int i, String traceId) {
            String name = spans.nameAt(i);
            if (name != null && !name.isEmpty()) {
                return name;
            }
            return "trace " + (traceId.length() > 8 ? traceId.substring(0, 8) : traceId);
        }

        /** Flags probe events emitted by split probes (i.e. request container events). */
        private static boolean[] markSplitProbeEvents(DiagnosisContext context) {
            ProbeEventCursor events = context.probeEvents();
            java.util.function.IntPredicate splitProbe = context.splitProbe();
            boolean[] marks = new boolean[events.count()];
            for (int i = 0; i < marks.length; i++) {
                marks[i] = splitProbe.test(events.probeIdAt(i));
            }
            return marks;
        }

        static Containers fromSplitProbes(DiagnosisContext context) {
            ProbeEventCursor events = context.probeEvents();
            Containers c = new Containers();
            c.containerEvent = markSplitProbeEvents(context);
            List<Integer> picked = new ArrayList<>();
            for (int i = 0; i < c.containerEvent.length; i++) {
                if (c.containerEvent[i]) {
                    picked.add(i);
                }
            }
            int n = picked.size();
            c.start = new long[n];
            c.end = new long[n];
            c.request = new int[n];
            Map<Integer, List<Integer>> perThread = new HashMap<>();
            for (int k = 0; k < n; k++) {
                int i = picked.get(k);
                c.start[k] = events.timeAt(i);
                c.end[k] = events.timeAt(i) + events.durationAt(i);
                c.request[k] = k;
                String label = events.payloadAt(i);
                c.requestLabels.add(label == null || label.isEmpty() ? "unknown request" : label);
                perThread.computeIfAbsent(events.threadIdAt(i), t -> new ArrayList<>()).add(k);
            }
            c.finish(perThread);
            return c;
        }

        private void finish(Map<Integer, List<Integer>> perThread) {
            for (Map.Entry<Integer, List<Integer>> e : perThread.entrySet()) {
                int[] ids = new int[e.getValue().size()];
                for (int i = 0; i < ids.length; i++) {
                    ids[i] = e.getValue().get(i);
                }
                // Sort by start timestamp, breaking ties by interval index for determinism
                Integer[] boxed = new Integer[ids.length];
                for (int i = 0; i < ids.length; i++) {
                    boxed[i] = ids[i];
                }
                Arrays.sort(boxed, Comparator.<Integer>comparingLong(id -> start[id])
                        .thenComparingInt(id -> id));
                for (int i = 0; i < ids.length; i++) {
                    ids[i] = boxed[i];
                }
                byThread.put(e.getKey(), ids);
            }
        }

        boolean isContainerEvent(int eventIndex) {
            return eventIndex < containerEvent.length && containerEvent[eventIndex];
        }

        /** Returns the enclosing request ID for {@code [from, to]} on {@code threadId}, or -1 if none. */
        int requestOf(int threadId, long from, long to) {
            int[] ids = byThread.get(threadId);
            if (ids == null || ids.length == 0) {
                return -1;
            }
            int lo = 0;
            int hi = ids.length - 1;
            int at = -1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (start[ids[mid]] <= from) {
                    at = mid;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            for (int step = 0; at >= 0 && step < LOOKBACK_LIMIT; step++, at--) {
                int id = ids[at];
                if (end[id] >= to) {
                    return request[id];
                }
            }
            return -1;
        }

        String labelOf(int requestId) {
            if (requestId < 0 || requestId >= requestLabels.size()) {
                return "unknown request";
            }
            return requestLabels.get(requestId);
        }
    }
}
