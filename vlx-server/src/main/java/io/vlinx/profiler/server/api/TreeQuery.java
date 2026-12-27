package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.AggregationLevel;
import io.vlinx.profiler.engine.CallTreeOptions;
import io.vlinx.profiler.engine.MethodFilter;
import io.vlinx.profiler.engine.TimeMetric;
import io.vlinx.profiler.engine.ViewFilter;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;

/**
 * Shared query parameters across CPU, allocation, and instrumentation endpoints, corresponding to
 * {@code threadState}, {@code thread}, {@code aggregation}, and {@code measure} in the API contract.
 *
 * <p>The parsed parameters also serve as the cache key: identical parameters always produce the
 * same Call Tree, so concatenating them into a key prevents cross-query collisions.
 *
 * <p>Both filter types are parsed here, but only the <b>method-level</b> filter ({@link MethodFilter})
 * is included in the cache key. View-level filtering ({@link ViewFilter}) does not alter any weights;
 * it only controls which rows of an already-computed result are displayed. Including it in the cache
 * key would rebuild a multi-million-node tree on every keystroke and freeze the UI.
 */
public record TreeQuery(int threadState, int threadId, AggregationLevel level, TimeMetric metric,
                        long minWeight, double minPercent, int maxDepth,
                        MethodFilter methodFilter, ViewFilter viewFilter) {

    /** Sentinel value meaning no thread-state filter is applied. */
    public static final int ANY_STATE = -1;
    /** Sentinel value meaning no thread filter is applied. */
    public static final int ANY_THREAD = -1;
    /** Sentinel value meaning call tree depth is unlimited. */
    public static final int UNLIMITED_DEPTH = -1;

    /**
     * Parses query parameters from an HTTP request.
     *
     * @param defaultState default {@code threadState} when omitted. CPU views default to runnable
     *                     only because waiting threads do not consume CPU and would skew Hot Spots
     *                     rankings; allocation views default to all states since allocation is
     *                     independent of thread state
     */
    public static TreeQuery parse(HttpRequest request, int defaultState) {
        String stateText = request.query("threadState");
        int state = stateText == null || stateText.isEmpty() ? defaultState : parseState(stateText);

        int thread = request.queryInt("thread", ANY_THREAD);

        String aggText = request.query("aggregation", "method");
        AggregationLevel level = switch (aggText) {
            case "method" -> AggregationLevel.METHOD;
            case "class" -> AggregationLevel.CLASS;
            case "package" -> AggregationLevel.PACKAGE;
            default -> throw HttpException.badRequest(
                    "aggregation must be method, class, or package, got: " + aggText);
        };

        String measureText = request.query("measure", "total");
        TimeMetric metric = switch (measureText) {
            case "total" -> TimeMetric.TOTAL;
            case "self" -> TimeMetric.SELF;
            default -> throw HttpException.badRequest("measure must be total or self, got: " + measureText);
        };

        // Optional pruning threshold beyond the base contract. Dumping hundreds of thousands of
        // nodes in full produces tens of megabytes; clients can lower this when inspecting fine
        // details, while the default leaves the tree unpruned.
        long minWeight = 0;
        String minWeightText = request.query("minWeight");
        if (minWeightText != null && !minWeightText.isEmpty()) {
            try {
                minWeight = Long.parseLong(minWeightText.trim());
            } catch (NumberFormatException e) {
                throw HttpException.badRequest("minWeight is not an integer: " + minWeightText);
            }
        }

        // Percentage form of minWeight. Specifying an absolute nanosecond threshold requires
        // knowing total tree weight beforehand, which callers (especially MCP agents) do not have
        // on the first request. When both are specified, the stricter threshold wins.
        double minPercent = 0;
        String minPercentText = request.query("minPercent");
        if (minPercentText != null && !minPercentText.isEmpty()) {
            try {
                minPercent = Double.parseDouble(minPercentText.trim());
            } catch (NumberFormatException e) {
                throw HttpException.badRequest("minPercent is not a number: " + minPercentText);
            }
            if (minPercent < 0 || minPercent > 100) {
                throw HttpException.badRequest("minPercent must be between 0 and 100, got: " + minPercentText);
            }
        }

        // Maximum expansion depth; omitted or 0 means unlimited. Returning hundreds of thousands
        // of nodes at once produces tens of megabytes, whereas the top few levels are enough to
        // see where time is spent.
        int maxDepth = request.queryInt("depth", 0);
        if (maxDepth < 0) {
            throw HttpException.badRequest("depth must not be negative: " + maxDepth);
        }
        if (maxDepth == 0) {
            maxDepth = UNLIMITED_DEPTH;
        }

        // Method-level filters. The entire rule list fits into a single parameter, e.g.
        // filters=profiled:com.example;compact:org.springframework.
        // Keeping all rules in the query string makes the view fully reproducible from a shared URL.
        MethodFilter methodFilter;
        try {
            methodFilter = MethodFilter.parse(request.query("filters"));
        } catch (IllegalArgumentException e) {
            throw HttpException.badRequest("Failed to parse filters: " + e.getMessage());
        }

        // View-level filter, distinct from method-level filtering; see class Javadoc.
        ViewFilter.Mode viewMode;
        try {
            viewMode = ViewFilter.parseMode(request.query("viewMode"));
        } catch (IllegalArgumentException e) {
            throw HttpException.badRequest(e.getMessage());
        }
        ViewFilter viewFilter = ViewFilter.of(viewMode, request.query("view"));

        return new TreeQuery(state, thread, level, metric, minWeight, minPercent, maxDepth,
                methodFilter, viewFilter);
    }

    private static int parseState(String text) {
        return switch (text) {
            case "runnable" -> VlxFormat.THREAD_STATE_RUNNABLE;
            case "waiting" -> VlxFormat.THREAD_STATE_WAITING;
            case "blocked" -> VlxFormat.THREAD_STATE_BLOCKED;
            case "netio" -> VlxFormat.THREAD_STATE_NET_IO;
            case "fileio" -> VlxFormat.THREAD_STATE_FILE_IO;
            case "inactive" -> VlxFormat.THREAD_STATE_INACTIVE;
            case "all" -> ANY_STATE;
            default -> throw HttpException.badRequest(
                    "threadState must be runnable, waiting, blocked, netio, fileio, inactive, or all, got: " + text);
        };
    }

    public CallTreeOptions toOptions() {
        CallTreeOptions options = CallTreeOptions.defaults().level(level).metric(metric)
                .methodFilter(methodFilter);
        if (threadState != ANY_STATE) {
            options = options.threadStates(threadState);
        }
        if (threadId != ANY_THREAD) {
            options = options.threads(threadId);
        }
        return options;
    }

    /**
     * Returns the effective pruning threshold for a tree with the given total weight.
     *
     * <p>{@code minWeight} is an absolute value and {@code minPercent} is a percentage; when both
     * are provided, the stricter (larger) threshold takes effect.
     *
     * @param totalWeight total weight of the entire tree
     */
    public long effectiveMinWeight(long totalWeight) {
        if (minPercent <= 0 || totalWeight <= 0) {
            return minWeight;
        }
        long fromPercent = (long) Math.ceil(totalWeight * minPercent / 100.0);
        return Math.max(minWeight, fromPercent);
    }

    /** Returns the cache key segment; view-level filtering is intentionally excluded (see class Javadoc). */
    public String cacheKey() {
        return threadState + "|" + threadId + "|" + level + "|" + metric
                + "|" + methodFilter.toText();
    }
}
