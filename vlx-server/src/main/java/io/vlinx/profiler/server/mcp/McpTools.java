package io.vlinx.profiler.server.mcp;

import io.vlinx.profiler.server.mcp.McpTool.Param;

import java.util.ArrayList;
import java.util.List;

/**
 * Curated set of MCP tools exposed to AI agents.
 *
 * <h2>Tool Selection Principles</h2>
 *
 * <p>Rather than exposing all ~60 REST endpoints -- where too many tools increase selection
 * mistakes and bloat the agent's context window -- we keep only the 18 tools actually needed to
 * investigate a performance issue: opening a snapshot, inspecting what it contains, asking
 * directly what problems exist, and drilling down into CPU, heap, monitors, GC, threads, probes,
 * and request traces.
 *
 * <p>Among them, {@code diagnose} is the primary entry point: instead of dumping raw tables, it
 * summarizes what is wrong in the snapshot, pairing each finding with its criterion, evidence,
 * and confidence. Competing profiler MCP integrations merely expose raw data endpoints and leave
 * interpretation entirely to the agent, pushing the hardest step back onto the caller.
 *
 * <p>Parameters are passed straight through to the underlying HTTP handlers without adding a
 * separate layer of default values here, preventing discrepancies between what the UI shows and
 * what an agent sees.
 */
public final class McpTools {

    private static final Param SESSION = Param.string("session", true,
            "Session ID returned by open_snapshot. Remains valid once a snapshot is opened.");

    private McpTools() {
    }

    /**
     * Returns all MCP tools in a fixed, deterministic order.
     *
     * <p>The MCP specification recommends returning tools in a deterministic order and keeping
     * the tool set stable across a connection; a static list satisfies both requirements.
     */
    public static List<McpTool> all() {
        List<McpTool> tools = new ArrayList<>();

        tools.add(new McpTool("open_snapshot", "Open Snapshot",
                "Open a .vlxsnap snapshot file and return its session ID for use with all"
                        + " subsequent tools. Reopening an unchanged snapshot file reuses the"
                        + " existing session without duplicating memory.",
                "POST", "/api/sessions/open",
                List.of(Param.string("path", true,
                        "Path to the .vlxsnap snapshot file (an absolute path is recommended).")),
                false));

        tools.add(new McpTool("list_sessions", "List Open Sessions",
                "List currently open sessions and their backing snapshot file paths.",
                "GET", "/api/sessions", List.of(), true));

        tools.add(new McpTool("close_session", "Close Session",
                "Close a session that is no longer needed and release its memory mappings and"
                        + " cached analysis state.",
                "DELETE", "/api/sessions/{session}", List.of(SESSION), false));

        tools.add(new McpTool("session_overview", "Session Overview",
                "Show which data categories were recorded in this snapshot, their record counts,"
                        + " and the recording duration. Call this before drilling down: tools for"
                        + " unrecorded categories will have nothing to report.",
                "GET", "/api/sessions/{session}", List.of(SESSION), true));

        tools.add(new McpTool("diagnose", "Diagnose Snapshot",
                "Run all automated diagnostic analyzers in one pass: lock contention hot spots,"
                        + " GC pressure, N+1 queries, thread pool starvation, plus leak suspects"
                        + " and the six heap inspections when heap=true. Every finding includes"
                        + " its criterion (threshold value and provenance), evidence (SQL"
                        + " template, endpoint, invocation count, duration in nanoseconds), and"
                        + " confidence. Start here when unsure where to look; findings point to"
                        + " the next view to inspect.",
                "GET", "/api/sessions/{session}/diagnostics",
                List.of(SESSION,
                        Param.bool("heap", "Include heap analysis (leak suspects and heap"
                                + " inspections). Requires computing the dominator tree first,"
                                + " which can take minutes on heaps with tens of millions of"
                                + " objects, so it defaults to false."),
                        Param.string("thresholds", false,
                                "Override diagnostic thresholds as key=value,key=value (for"
                                        + " example, gc.maxPauseShare=0.03). All supported keys"
                                        + " and the provenance of their defaults are returned in"
                                        + " the diagnose response.")),
                true));

        tools.add(new McpTool("diagnosis_detail", "Diagnosis Group Detail",
                "Fetch findings from a single diagnostic analyzer, such as lock-contention,"
                        + " gc-pressure, n-plus-one, pool-starvation, leak-suspects, or the short"
                        + " ID of a specific heap inspection.",
                "GET", "/api/sessions/{session}/diagnostics/{name}",
                List.of(SESSION, Param.string("name", true,
                        "Short analyzer ID, matching the id field of a group in the diagnose"
                                + " response.")),
                true));

        tools.add(new McpTool("cpu_hotspots", "CPU Hot Spots",
                "Methods consuming the most CPU time, ordered by self time descending. Note that"
                        + " this does not show time spent waiting on database calls because"
                        + " threads do not burn CPU while waiting on I/O; use probe_hotspots for"
                        + " that.",
                "GET", "/api/sessions/{session}/cpu/hotspots",
                List.of(SESSION, Param.integer("limit",
                        "Maximum number of entries to return (default 100).")), true));

        tools.add(new McpTool("cpu_tree", "CPU Call Tree",
                "Top-down CPU Call Tree showing caller-callee paths. While Hot Spots identify"
                        + " which methods consume CPU time, the Call Tree reveals which call"
                        + " paths lead to them.",
                "GET", "/api/sessions/{session}/cpu/tree",
                List.of(SESSION,
                        Param.integer("depth", "Maximum tree depth to expand."),
                        Param.number("minPercent",
                                "Prune branches whose share of total samples is below this"
                                        + " percentage.")),
                true));

        tools.add(new McpTool("heap_classes", "Heap Class Histogram",
                "Heap Walker class histogram showing instance count and total shallow size per"
                        + " class.",
                "GET", "/api/sessions/{session}/heap/classes",
                List.of(SESSION, Param.integer("limit",
                        "Maximum number of classes to return (default 1000).")), true));

        tools.add(new McpTool("heap_biggest_objects", "Biggest Heap Objects",
                "Objects ordered by retained size (the total memory that would be freed if the"
                        + " object were garbage-collected). Computing the dominator tree on first"
                        + " call may take a while on large heaps.",
                "GET", "/api/sessions/{session}/heap/dominators",
                List.of(SESSION, Param.integer("limit",
                        "Maximum number of objects to return (default 100).")), true));

        tools.add(new McpTool("heap_leaks", "Leak Suspects",
                "Identify objects that single-handedly retain a large share of the heap and"
                        + " pinpoint the data structures accumulating that memory.",
                "GET", "/api/sessions/{session}/heap/leaks", List.of(SESSION), true));

        tools.add(new McpTool("heap_inspections", "Heap Inspections",
                "Run six built-in heap inspections -- huge arrays, sparse arrays, thread-local"
                        + " retained memory, duplicate strings, empty collections, and class"
                        + " loader leaks -- reporting findings and estimated memory savings for"
                        + " each.",
                "GET", "/api/sessions/{session}/inspections", List.of(SESSION), true));

        tools.add(new McpTool("monitors_stats", "Monitor Contention Statistics",
                "Monitor contention statistics aggregated by monitor, by class, and by thread,"
                        + " plus detected deadlock cycles. Use diagnose when you want direct"
                        + " conclusions on which locks matter; this tool returns the raw"
                        + " aggregation tables.",
                "GET", "/api/sessions/{session}/monitors/stats",
                List.of(SESSION, Param.integer("limit",
                        "Maximum number of rows per aggregation table.")), true));

        tools.add(new McpTool("gc_events", "GC Events",
                "Individual GC pause events including timestamp, pause duration, collector name,"
                        + " and heap usage before and after each collection (distinct from the"
                        + " monotonic cumulative GC time telemetry curve).",
                "GET", "/api/sessions/{session}/gc",
                List.of(SESSION, Param.integer("limit",
                        "Maximum number of GC events to return.")), true));

        tools.add(new McpTool("threads", "Thread List",
                "Per-thread CPU time, allocation volume, monitor contention count and duration,"
                        + " and last observed thread state.",
                "GET", "/api/sessions/{session}/threads",
                List.of(SESSION,
                        Param.string("kind", false, "Thread kind filter: all, platform, or virtual."),
                        Param.string("sort", false, "Sort key: cpu, alloc, blocked, name, or start."),
                        Param.integer("limit", "Maximum number of threads to return.")),
                true));

        tools.add(new McpTool("thread_dumps", "Thread Dumps",
                "Point-in-time Thread Dumps showing the exact line and held/waited locks for"
                        + " every thread. Essential when an application is completely deadlocked"
                        + " or frozen and CPU sampling captures no activity.",
                "GET", "/api/sessions/{session}/threads/dumps", List.of(SESSION), true));

        tools.add(new McpTool("probe_hotspots", "Probe Hot Spots",
                "Probe events grouped by payload description (for example, execution count and"
                        + " total duration per SQL template). Database wait time is largely"
                        + " invisible in CPU views; inspect it here.",
                "GET", "/api/sessions/{session}/probes/hotspots",
                List.of(SESSION,
                        Param.integer("probe",
                                "Filter to a single probe ID (see session_overview for available"
                                        + " probe IDs)."),
                        Param.string("split", false,
                                "Filter to probe calls occurring under a specific entry-point"
                                        + " split, such as GET /orders/{}."),
                        Param.string("sort", false, "Sort key: total, count, max, or avg."),
                        Param.integer("limit", "Maximum number of groups to return.")),
                true));

        tools.add(new McpTool("traces", "Request Tracing",
                "Distributed request traces captured in this snapshot, including in-process"
                        + " duration and span count for each trace. Note that in-process duration"
                        + " is not end-to-end latency when the request also traversed other"
                        + " processes.",
                "GET", "/api/sessions/{session}/traces",
                List.of(SESSION,
                        Param.string("sort", false,
                                "Sort key: longest, time, spans, wait, or busy."),
                        Param.integer("limit", "Maximum number of traces to return.")),
                true));

        return List.copyOf(tools);
    }
}
