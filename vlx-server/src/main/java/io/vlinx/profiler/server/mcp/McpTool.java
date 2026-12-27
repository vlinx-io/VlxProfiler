package io.vlinx.profiler.server.mcp;

import io.vlinx.profiler.server.json.JsonWriter;

import java.util.List;

/**
 * Definition of an MCP tool callable by AI agents.
 *
 * <h2>Direct mapping to internal HTTP endpoints</h2>
 *
 * <p>Each tool points to an existing server HTTP route and executes in-process against the same
 * router, returning the response payload verbatim. Sharing the exact same execution path ensures UI
 * views, CLI commands, and MCP tools never diverge.
 *
 * <p>Any multi-view aggregation belongs in {@code vlx-engine} as a proper endpoint so CLI, UI, and
 * MCP all benefit equally.
 *
 * @param name        tool identifier in snake_case
 * @param title       human-readable display title
 * @param description explanation of what question the tool answers and when an agent should use it
 * @param method      HTTP method
 * @param path        route template whose {@code {placeholders}} match entries in {@code params}
 * @param params      tool parameters (path placeholders become path arguments; others become query/body parameters)
 * @param readOnly    true if invoking the tool mutates no state (reported in MCP {@code readOnlyHint})
 */
public record McpTool(String name, String title, String description,
                      String method, String path, List<Param> params, boolean readOnly) {

    /**
     * Tool input parameter descriptor.
     *
     * @param name        parameter name
     * @param type        JSON Schema primitive type: {@code string}, {@code integer}, {@code number}, or {@code boolean}
     * @param required    whether the parameter is mandatory
     * @param description parameter semantics shown to the model
     */
    public record Param(String name, String type, boolean required, String description) {

        public static Param string(String name, boolean required, String description) {
            return new Param(name, "string", required, description);
        }

        public static Param integer(String name, String description) {
            return new Param(name, "integer", false, description);
        }

        public static Param number(String name, String description) {
            return new Param(name, "number", false, description);
        }

        public static Param bool(String name, String description) {
            return new Param(name, "boolean", false, description);
        }
    }

    public McpTool {
        params = List.copyOf(params);
    }

    /** Returns true if {@code paramName} substitutes a {@code {placeholder}} in {@link #path}. */
    public boolean isPathParam(String paramName) {
        return path.contains("{" + paramName + "}");
    }

    /**
     * Writes the JSON Schema {@code inputSchema} object for this tool.
     *
     * <p>Per MCP specification, {@code inputSchema} must always be a JSON Schema object with
     * {@code type: "object"}, even for parameterless tools.
     */
    public void writeInputSchema(JsonWriter w) {
        w.beginObject();
        w.field("type", "object");
        w.name("properties").beginObject();
        for (Param p : params) {
            w.name(p.name()).beginObject()
                    .field("type", p.type())
                    .field("description", p.description())
                    .endObject();
        }
        w.endObject();
        w.name("required").beginArray();
        for (Param p : params) {
            if (p.required()) {
                w.value(p.name());
            }
        }
        w.endArray();
        // Reject undeclared argument names so misspelled parameters surface immediately instead of being ignored.
        w.field("additionalProperties", false);
        w.endObject();
    }
}
