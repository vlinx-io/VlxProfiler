package io.vlinx.profiler.server.mcp;

import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.json.JsonWriter;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Exposes profiling analysis capabilities over MCP (Model Context Protocol) so AI agents can drive
 * snapshot and live analysis directly.
 *
 * <h2>Specification versions and references</h2>
 *
 * <ul>
 *   <li>Current protocol version: <b>2026-07-28</b>
 *       ({@code https://modelcontextprotocol.io/specification/versioning},
 *       {@code export const LATEST_PROTOCOL_VERSION = "2026-07-28";} in
 *       {@code schema/2026-07-28/schema.ts}).</li>
 *   <li>JSON-RPC version constant: {@code "2.0"}.</li>
 *   <li><b>2026-07-28 removed the stateful {@code initialize} handshake</b> in favor of per-request
 *       version and capability metadata under {@code _meta["io.modelcontextprotocol/protocolVersion"]},
 *       and requires servers to implement {@code server/discover} (modern era vs. legacy
 *       2025-11-25 and earlier).</li>
 *   <li>JSON-RPC batching was removed in <b>2025-06-18</b> and remains unsupported.</li>
 * </ul>
 *
 * <h2>Dual-era compatibility</h2>
 *
 * <p>Per the specification ("A dual-era server <b>MAY</b> serve both eras concurrently on the same
 * endpoint or process"), this server handles both modern and legacy clients:
 *
 * <ul>
 *   <li>Requests carrying modern {@code _meta} receive 2026-07-28 responses (including {@code resultType});</li>
 *   <li>{@code initialize} requests switch the connection to legacy mode and negotiate the requested legacy version.</li>
 * </ul>
 *
 * <h2>Stdio transport rules</h2>
 *
 * <ul>
 *   <li>Messages are newline-delimited compact JSON lines without embedded newlines.</li>
 *   <li>Nothing other than valid MCP messages may be written to {@code stdout}; {@link #captureStdout()}
 *       redirects {@code System.out} to {@code stderr} before any logging runs.</li>
 *   <li>Diagnostic logs write UTF-8 text to {@code stderr}.</li>
 *   <li>The server exits promptly when {@code stdin} reaches EOF.</li>
 *   <li>No HTTP-style {@code Content-Length} header framing is used.</li>
 * </ul>
 *
 * <h2>Tool execution</h2>
 *
 * <p>Each tool maps to an existing internal HTTP route and dispatches in-process against the shared
 * {@link Router}, guaranteeing identical results across the UI, CLI, and MCP; see {@link McpTool}.
 */
public final class McpServer {

    /** Current MCP specification version. */
    public static final String PROTOCOL_VERSION = "2026-07-28";

    /**
     * Supported legacy handshake protocol versions, newest first.
     *
     * <p>If a legacy client requests a listed version, that version is echoed back; otherwise the
     * newest supported legacy version is returned per specification rules.
     */
    static final List<String> LEGACY_VERSIONS = List.of("2025-11-25", "2025-06-18");

    /** Server identity fields reported in discovery and initialization responses. */
    static final String SERVER_NAME = "vlx-profiler";
    static final String SERVER_TITLE = "vlx-profiler Snapshot Analysis";
    static final String SERVER_VERSION = "1.0.0";

    /** Maximum response payload size in bytes for a single tool invocation. */
    static final int MAX_RESULT_BYTES = 512 * 1024;

    /** MCP error code for an unsupported requested protocol version (2026-07-28 versioning spec). */
    static final int ERROR_UNSUPPORTED_VERSION = -32022;

    /** Request {@code _meta} keys for modern protocol negotiation and server info. */
    static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    static final String META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";

    /** Protocol era detected on this connection. */
    private enum Era {
        /** Not yet determined. */
        UNKNOWN,
        /** Stateless per-request version metadata (2026-07-28+). */
        MODERN,
        /** Handshake-based negotiation (2025-11-25 and earlier). */
        LEGACY
    }

    private final Router router;
    private final List<McpTool> tools;
    private final PrintStream protocolOut;
    private Era era = Era.UNKNOWN;
    /** Version negotiated during legacy {@code initialize}. */
    private String legacyVersion = LEGACY_VERSIONS.get(0);

    /**
     * @param protocolOut dedicated protocol output stream; <b>caller must redirect {@code System.out}
     *                    away from stdout first</b> so log lines cannot corrupt the MCP stream
     */
    public McpServer(Router router, PrintStream protocolOut) {
        this.router = router;
        this.tools = McpTools.all();
        this.protocolOut = protocolOut;
    }

    /**
     * Captures the real stdout file descriptor for MCP framing and redirects {@code System.out} to
     * {@code stderr}. Must be called before emitting any server logs.
     */
    public static PrintStream captureStdout() {
        PrintStream real = new PrintStream(new FileOutputStream(FileDescriptor.out), true,
                StandardCharsets.UTF_8);
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.err), true,
                StandardCharsets.UTF_8));
        return real;
    }

    /** Processes newline-delimited JSON-RPC messages until {@code stdin} reaches EOF. */
    public void serve() throws IOException {
        BufferedReader in = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            handleLine(line);
        }
    }

    /** Handles a single JSON-RPC line; package-private for direct unit testing. */
    String handleLine(String line) {
        Map<String, Object> message;
        try {
            Object parsed = JsonParser.parse(line);
            if (!(parsed instanceof Map)) {
                // JSON arrays represent JSON-RPC batch requests, removed from MCP in 2025-06-18.
                return send(errorResponse(null, -32600,
                        parsed instanceof List
                                ? "MCP has not supported JSON-RPC batch requests since 2025-06-18; send one message per line"
                                : "Request must be a JSON object"));
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> obj = (Map<String, Object>) parsed;
            message = obj;
        } catch (RuntimeException e) {
            // JSON-RPC 2.0 requires id: null when parsing fails before the request ID can be read.
            return send(errorResponse(null, -32700, "Invalid JSON line: " + e.getMessage()));
        }

        Object id = message.get("id");
        String method = JsonParser.string(message, "method");
        if (method == null) {
            return id == null ? "" : send(errorResponse(id, -32600, "Missing method in request"));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> params = message.get("params") instanceof Map
                ? (Map<String, Object>) message.get("params") : Map.of();

        // Notifications omit "id" and must never receive a response.
        boolean notification = !message.containsKey("id");
        if (notification) {
            // notifications/initialized and notifications/cancelled require no server-side action here.
            return "";
        }

        try {
            return send(dispatch(id, method, params));
        } catch (RuntimeException e) {
            return send(errorResponse(id, -32603, "Internal server error: " + e));
        }
    }

    private JsonWriter dispatch(Object id, String method, Map<String, Object> params) {
        String requested = protocolVersionOf(params);
        if (requested != null) {
            era = Era.MODERN;
            if (!PROTOCOL_VERSION.equals(requested)) {
                return unsupportedVersion(id, requested);
            }
        }
        return switch (method) {
            case "server/discover" -> discover(id);
            case "initialize" -> initialize(id, params);
            case "ping" -> emptyResult(id);
            case "tools/list" -> toolsList(id);
            case "tools/call" -> toolsCall(id, params);
            // Unrecognized JSON-RPC methods return a protocol-level Method Not Found error.
            default -> errorResponse(id, -32601, "Unsupported method: " + method);
        };
    }

    /** Extracts the modern per-request protocol version from {@code params._meta}, if present. */
    private static String protocolVersionOf(Map<String, Object> params) {
        if (!(params.get("_meta") instanceof Map<?, ?> meta)) {
            return null;
        }
        Object v = meta.get(META_PROTOCOL_VERSION);
        return v instanceof String s ? s : null;
    }

    // ---------------- Protocol methods ----------------

    /**
     * Handles {@code server/discover}, returning supported protocol versions, capabilities, and
     * server metadata required by modern MCP clients.
     */
    private JsonWriter discover(Object id) {
        JsonWriter w = beginResult(id);
        w.field("resultType", "complete");
        w.name("supportedVersions").beginArray();
        w.value(PROTOCOL_VERSION);
        for (String v : LEGACY_VERSIONS) {
            w.value(v);
        }
        w.endArray();
        writeCapabilities(w);
        w.field("instructions", instructions());
        // Static tool catalog allows a 1-hour public cache TTL for CacheableResult.
        w.field("ttlMs", 3_600_000L);
        w.field("cacheScope", "public");
        writeServerInfoMeta(w);
        return endResult(w);
    }

    /**
     * Handles legacy {@code initialize} handshake negotiation.
     */
    private JsonWriter initialize(Object id, Map<String, Object> params) {
        era = Era.LEGACY;
        String asked = JsonParser.string(params, "protocolVersion");
        legacyVersion = LEGACY_VERSIONS.contains(asked) ? asked : LEGACY_VERSIONS.get(0);

        JsonWriter w = beginResult(id);
        w.field("protocolVersion", legacyVersion);
        writeCapabilities(w);
        w.name("serverInfo").beginObject()
                .field("name", SERVER_NAME)
                .field("title", SERVER_TITLE)
                .field("version", SERVER_VERSION)
                .endObject();
        w.field("instructions", instructions());
        return endResult(w);
    }

    private JsonWriter toolsList(Object id) {
        JsonWriter w = beginResult(id);
        writeResultType(w);
        w.name("tools").beginArray();
        for (McpTool tool : tools) {
            w.beginObject();
            w.field("name", tool.name());
            w.field("title", tool.title());
            w.field("description", tool.description());
            w.name("inputSchema");
            tool.writeInputSchema(w);
            w.name("annotations").beginObject()
                    .field("readOnlyHint", tool.readOnly())
                    // Tools operate strictly on local profiling sessions and snapshot files.
                    .field("openWorldHint", false)
                    .endObject();
            w.endObject();
        }
        w.endArray();
        // Entire catalog fits on one page; omit nextCursor to indicate end of list.
        if (era == Era.MODERN) {
            w.field("ttlMs", 3_600_000L);
            w.field("cacheScope", "public");
        }
        return endResult(w);
    }

    private JsonWriter toolsCall(Object id, Map<String, Object> params) {
        String name = JsonParser.string(params, "name");
        McpTool tool = tools.stream().filter(t -> t.name().equals(name)).findFirst().orElse(null);
        if (tool == null) {
            // Unknown tool names are protocol errors (-32602), whereas argument failures use isError.
            return errorResponse(id, -32602, "Unknown tool: " + name
                    + ". Use tools/list to query available tools.");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> arguments = params.get("arguments") instanceof Map
                ? (Map<String, Object>) params.get("arguments") : Map.of();

        for (McpTool.Param p : tool.params()) {
            if (p.required() && !arguments.containsKey(p.name())) {
                return toolError(id, "Missing required parameter " + p.name() + ": " + p.description());
            }
        }

        HttpResponse response;
        try {
            response = execute(tool, arguments);
        } catch (HttpException e) {
            // Domain errors (unknown session, missing heap section, etc.) use isError so the agent can adjust arguments.
            return toolError(id, e.getMessage());
        } catch (Exception e) {
            return toolError(id, "Tool execution failed: " + e);
        }

        byte[] body = response.body();
        if (response.status() >= 400) {
            return toolError(id, new String(body, StandardCharsets.UTF_8));
        }
        if (body.length > MAX_RESULT_BYTES) {
            return toolError(id, "Result size (" + body.length + " bytes) exceeds the maximum single-call limit of "
                    + MAX_RESULT_BYTES + " bytes. Reduce parameters such as n or limit and retry.");
        }

        JsonWriter w = beginResult(id);
        writeResultType(w);
        w.name("content").beginArray();
        w.beginObject()
                .field("type", "text")
                .field("text", new String(body, StandardCharsets.UTF_8))
                .endObject();
        w.endArray();
        w.field("isError", false);
        return endResult(w);
    }

    /** Translates an MCP tool invocation into an in-process HTTP request dispatched through {@link Router}. */
    private HttpResponse execute(McpTool tool, Map<String, Object> arguments) throws Exception {
        StringBuilder path = new StringBuilder(tool.path());
        StringBuilder query = new StringBuilder();
        // Accumulate POST fields into an ordered map so multi-parameter POST tools serialize all fields together.
        Map<String, String> body = new LinkedHashMap<>();

        for (McpTool.Param p : tool.params()) {
            Object raw = arguments.get(p.name());
            if (raw == null) {
                continue;
            }
            String value = asText(raw);
            if (tool.isPathParam(p.name())) {
                int at = path.indexOf("{" + p.name() + "}");
                // Path segments use percent-decoding rather than form '+' decoding, so encode spaces as %20.
                path.replace(at, at + p.name().length() + 2,
                        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20"));
            } else if ("thresholds".equals(p.name())) {
                // Expand comma-separated key=value threshold overrides into individual query parameters.
                appendThresholds(query, value);
            } else if ("POST".equals(tool.method())) {
                body.put(p.name(), value);
            } else {
                if (query.length() > 0) {
                    query.append('&');
                }
                query.append(URLEncoder.encode(p.name(), StandardCharsets.UTF_8)).append('=')
                        .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
            }
        }

        String target = query.length() == 0 ? path.toString() : path + "?" + query;
        HttpRequest request = new HttpRequest(tool.method(), target,
                Map.of("content-type", "application/json"),
                jsonObject(body).getBytes(StandardCharsets.UTF_8));
        Router.Handler handler = router.match(request);
        if (handler == null) {
            throw new HttpException(404, "Endpoint not found: " + target);
        }
        return handler.handle(request);
    }

    /** Expands {@code key=value,key=value} into URL-encoded query string parameters. */
    private static void appendThresholds(StringBuilder query, String spec) {
        for (String item : spec.split(",")) {
            String entry = item.trim();
            int eq = entry.indexOf('=');
            if (eq <= 0) {
                throw new HttpException(400, "Threshold entry must be key=value, got: " + entry);
            }
            if (query.length() > 0) {
                query.append('&');
            }
            query.append(URLEncoder.encode(entry.substring(0, eq).trim(),
                            StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.substring(eq + 1).trim(),
                            StandardCharsets.UTF_8));
        }
    }

    /** Formats parsed JSON primitives (Long, Double, Boolean, String) as query/body parameter text. */
    private static String asText(Object raw) {
        if (raw instanceof Double d && d == Math.rint(d) && !d.isInfinite()) {
            return String.valueOf(d.longValue());
        }
        return String.valueOf(raw);
    }

    /** Serializes string key-value pairs as a JSON object (or {@code {}} when empty). */
    private static String jsonObject(Map<String, String> fields) {
        JsonWriter w = new JsonWriter(256);
        w.beginObject();
        for (Map.Entry<String, String> e : fields.entrySet()) {
            w.field(e.getKey(), e.getValue());
        }
        w.endObject();
        return w.toString();
    }

    // ---------------- Response builders ----------------

    private void writeCapabilities(JsonWriter w) {
        // Only the tools capability family is exposed; listChanged is false because the tool list is static.
        w.name("capabilities").beginObject()
                .name("tools").beginObject().field("listChanged", false).endObject()
                .endObject();
    }

    private void writeServerInfoMeta(JsonWriter w) {
        w.name("_meta").beginObject()
                .name(META_SERVER_INFO).beginObject()
                .field("name", SERVER_NAME)
                .field("title", SERVER_TITLE)
                .field("version", SERVER_VERSION)
                .endObject()
                .endObject();
    }

    /**
     * Includes {@code resultType: "complete"} unless negotiated into legacy handshake mode.
     */
    private void writeResultType(JsonWriter w) {
        if (era != Era.LEGACY) {
            w.field("resultType", "complete");
        }
    }

    private static JsonWriter beginResult(Object id) {
        JsonWriter w = new JsonWriter(1 << 14);
        w.beginObject();
        w.field("jsonrpc", "2.0");
        writeId(w, id);
        w.name("result").beginObject();
        return w;
    }

    private static JsonWriter endResult(JsonWriter w) {
        w.endObject();   // result
        w.endObject();   // envelope
        return w;
    }

    private JsonWriter emptyResult(Object id) {
        JsonWriter w = beginResult(id);
        writeResultType(w);
        return endResult(w);
    }

    /** Builds a tool execution failure result with {@code isError: true} so the model can self-correct. */
    private JsonWriter toolError(Object id, String message) {
        JsonWriter w = beginResult(id);
        writeResultType(w);
        w.name("content").beginArray();
        w.beginObject().field("type", "text").field("text", message).endObject();
        w.endArray();
        w.field("isError", true);
        return endResult(w);
    }

    private static JsonWriter errorResponse(Object id, int code, String message) {
        JsonWriter w = new JsonWriter(1024);
        w.beginObject();
        w.field("jsonrpc", "2.0");
        writeId(w, id);
        w.name("error").beginObject()
                .field("code", code)
                .field("message", message)
                .endObject();
        w.endObject();
        return w;
    }

    private JsonWriter unsupportedVersion(Object id, String requested) {
        JsonWriter w = new JsonWriter(1024);
        w.beginObject();
        w.field("jsonrpc", "2.0");
        writeId(w, id);
        w.name("error").beginObject()
                .field("code", ERROR_UNSUPPORTED_VERSION)
                .field("message", "Unsupported protocol version: " + requested)
                .name("data").beginObject()
                .name("supported").beginArray();
        w.value(PROTOCOL_VERSION);
        for (String v : LEGACY_VERSIONS) {
            w.value(v);
        }
        w.endArray();
        w.field("requested", requested);
        w.endObject();   // data
        w.endObject();   // error
        w.endObject();
        return w;
    }

    /** Echoes string or integer JSON-RPC request IDs back verbatim. */
    private static void writeId(JsonWriter w, Object id) {
        w.name("id");
        if (id instanceof String s) {
            w.value(s);
        } else if (id instanceof Long l) {
            w.value(l.longValue());
        } else if (id instanceof Double d) {
            w.value(d.longValue());
        } else {
            w.nullValue();
        }
    }

    /** High-level usage guidance surfaced to AI models via discovery and initialization responses. */
    private static String instructions() {
        return "Snapshot analysis with vlx-profiler. First call open_snapshot on a .vlxsnap file to obtain a session ID, "
                + "then call session_overview to inspect what the snapshot recorded. "
                + "If you are unsure where to start, run diagnose: it checks monitor contention, GC pressure, N+1 queries, and thread pool starvation "
                + "in one pass, returning findings with criteria, evidence, confidence levels, "
                + "and pointers to the next views to inspect. The remaining tools expose raw data for individual views.";
    }

    /** Writes a single newline-delimited JSON-RPC message and returns the serialized line for testing. */
    private String send(JsonWriter w) {
        String line = w.toString();
        synchronized (protocolOut) {
            protocolOut.print(line);
            protocolOut.print('\n');
            protocolOut.flush();
        }
        return line;
    }

    /** Returns a discarding output stream for unit tests so stdout stays untouched. */
    static PrintStream discardingStream() {
        return new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8);
    }
}
