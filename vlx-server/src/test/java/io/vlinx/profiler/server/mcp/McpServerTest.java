package io.vlinx.profiler.server.mcp;

import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.session.SessionManager;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Protocol-level unit tests for {@link McpServer} JSON-RPC framing, dual-era version negotiation,
 * tool schema shapes, and error classification.
 *
 * <p>End-to-end stdio integration and CLI parity checks live in {@code tools/mcp_check.py}.
 * Specification version references are documented in {@link McpServer}.
 */
class McpServerTest {

    private final SessionManager sessions = new SessionManager();
    private final McpServer server = new McpServer(routerOf(sessions), McpServer.discardingStream());

    private static Router routerOf(SessionManager sessions) {
        Router router = new Router();
        new io.vlinx.profiler.server.api.SessionApi(sessions).register(router);
        new io.vlinx.profiler.server.api.DiagnosticsApi(sessions).register(router);
        return router;
    }

    private Map<String, Object> send(String line) {
        String out = server.handleLine(line);
        assertFalse(out.isEmpty(), "Expected a response for request: " + line);
        // Stdio MCP messages must be single compact lines without embedded newlines.
        assertFalse(out.contains("\n"), "Response must not contain embedded newlines: " + out);
        return JsonParser.parseObject(out);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resultOf(Map<String, Object> message) {
        Object result = message.get("result");
        assertNotNull(result, "Expected result field; actual: " + message);
        return (Map<String, Object>) result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> errorOf(Map<String, Object> message) {
        Object error = message.get("error");
        assertNotNull(error, "Expected error field; actual: " + message);
        return (Map<String, Object>) error;
    }

    @Test
    void everyResponsePreservesRequestIdAndJsonRpcVersion() {
        Map<String, Object> got = send("""
                {"jsonrpc":"2.0","id":7,"method":"tools/list"}""");
        assertEquals("2.0", got.get("jsonrpc"));
        assertEquals(7L, got.get("id"), "Numeric request ID must be echoed back verbatim");

        // String IDs must also be preserved without coercion to numbers.
        Map<String, Object> byName = send("""
                {"jsonrpc":"2.0","id":"a-1","method":"tools/list"}""");
        assertEquals("a-1", byName.get("id"));
    }

    @Test
    void notificationsProduceNoResponse() {
        // Per MCP specification: notifications omit "id" and must receive no response.
        assertEquals("", server.handleLine("""
                {"jsonrpc":"2.0","method":"notifications/initialized"}"""));
        assertEquals("", server.handleLine("""
                {"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":1}}"""));
    }

    @Test
    @SuppressWarnings("unchecked")
    void discoverReportsSupportedVersionsAndCapabilities() {
        Map<String, Object> result = resultOf(send("""
                {"jsonrpc":"2.0","id":1,"method":"server/discover","params":{"_meta":{\
                "io.modelcontextprotocol/protocolVersion":"2026-07-28",\
                "io.modelcontextprotocol/clientCapabilities":{}}}}"""));
        assertEquals("complete", result.get("resultType"));
        List<Object> versions = (List<Object>) result.get("supportedVersions");
        assertTrue(versions.contains(McpServer.PROTOCOL_VERSION),
                "Current protocol version must be listed: " + versions);
        Map<String, Object> caps = (Map<String, Object>) result.get("capabilities");
        assertNotNull(caps.get("tools"), "Tools capability must be declared");
        Map<String, Object> meta = (Map<String, Object>) result.get("_meta");
        Map<String, Object> info = (Map<String, Object>) meta.get(McpServer.META_SERVER_INFO);
        assertEquals(McpServer.SERVER_NAME, info.get("name"));
        assertNotNull(info.get("version"));
        assertNotNull(result.get("instructions"), "Server instructions must be provided for the model");
    }

    @Test
    void negotiatesLegacyInitializeHandshake() {
        Map<String, Object> result = resultOf(send("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{\
                "protocolVersion":"2025-11-25","capabilities":{},\
                "clientInfo":{"name":"t","version":"1"}}}"""));
        assertEquals("2025-11-25", result.get("protocolVersion"),
                "Supported legacy protocol version should be echoed back");
        assertNotNull(result.get("serverInfo"));
        assertNull(result.get("resultType"),
                "Legacy responses must omit the modern resultType field");
    }

    @Test
    void fallsBackToSupportedLegacyVersionWhenRequestedVersionIsUnknown() {
        Map<String, Object> result = resultOf(send("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{\
                "protocolVersion":"1999-01-01","capabilities":{}}}"""));
        assertEquals(McpServer.LEGACY_VERSIONS.get(0), result.get("protocolVersion"),
                "Server should offer its newest supported legacy version when the requested one is unrecognized");
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsUnsupportedVersionErrorCodeForUnknownModernProtocolVersion() {
        Map<String, Object> error = errorOf(send("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{\
                "io.modelcontextprotocol/protocolVersion":"1900-01-01"}}}"""));
        assertEquals((long) McpServer.ERROR_UNSUPPORTED_VERSION, error.get("code"));
        Map<String, Object> data = (Map<String, Object>) error.get("data");
        assertTrue(((List<Object>) data.get("supported")).contains(McpServer.PROTOCOL_VERSION),
                "Error data must list supported protocol versions");
        assertEquals("1900-01-01", data.get("requested"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolsListConformsToSchemaSpecification() {
        Map<String, Object> result = resultOf(send("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}"""));
        List<Object> tools = (List<Object>) result.get("tools");
        assertEquals(McpTools.all().size(), tools.size());
        for (Object one : tools) {
            Map<String, Object> tool = (Map<String, Object>) one;
            String name = (String) tool.get("name");
            assertNotNull(name);
            assertFalse(name.isBlank());
            assertFalse(((String) tool.get("description")).isBlank(),
                    name + " must have a non-empty description");
            Map<String, Object> schema = (Map<String, Object>) tool.get("inputSchema");
            assertEquals("object", schema.get("type"),
                    name + " inputSchema must be a JSON Schema with type=object");
            assertNotNull(schema.get("properties"));
        }
        assertNull(result.get("nextCursor"), "Single-page catalog must omit nextCursor");
    }

    @Test
    void exposesDiagnoseToolInCatalog() {
        // Guard the high-level automated diagnostic summary entry point in the MCP catalog.
        assertTrue(McpTools.all().stream().anyMatch(t -> t.name().equals("diagnose")),
                "diagnose must be exposed in the MCP tool catalog");
    }

    @Test
    @SuppressWarnings("unchecked")
    void distinguishesUnknownToolProtocolErrorFromMissingArgumentToolError() {
        // Unknown tool names return a JSON-RPC protocol error (-32602), while invalid/missing
        // arguments return a tool result with isError=true so the model can self-correct.
        Map<String, Object> error = errorOf(send("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"nonexistent_tool","arguments":{}}}"""));
        assertEquals(-32602L, error.get("code"));

        Map<String, Object> result = resultOf(send("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"diagnose","arguments":{}}}"""));
        assertEquals(Boolean.TRUE, result.get("isError"), "Missing required parameter should return isError=true");
        List<Object> content = (List<Object>) result.get("content");
        assertEquals("text", ((Map<String, Object>) content.get(0)).get("type"));
        assertTrue(((String) ((Map<String, Object>) content.get(0)).get("text")).contains("session"),
                "Error message must name the missing parameter");
    }

    @Test
    void returnsIsErrorForRecoverableDomainFailures() {
        // Missing session ID is recoverable by the agent and must return isError=true.
        Map<String, Object> result = resultOf(send("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"diagnose",\
                "arguments":{"session":"nonexistent-session"}}}"""));
        assertEquals(Boolean.TRUE, result.get("isError"));
    }

    @Test
    void rejectsJsonRpcBatchRequestsExplicitly() {
        // JSON-RPC batching was removed from MCP in 2025-06-18.
        Map<String, Object> got = JsonParser.parseObject(
                server.handleLine("""
                        [{"jsonrpc":"2.0","id":1,"method":"tools/list"}]"""));
        assertEquals(-32600L, errorOf(got).get("code"));
        assertNull(got.get("id"), "Batch rejection must report id: null per JSON-RPC 2.0");
    }

    @Test
    void returnsParseErrorForMalformedJson() {
        Map<String, Object> got = JsonParser.parseObject(server.handleLine("not valid JSON"));
        assertEquals(-32700L, errorOf(got).get("code"));
    }

    @Test
    void returnsMethodNotFoundForUnsupportedMethod() {
        assertEquals(-32601L, errorOf(send("""
                {"jsonrpc":"2.0","id":1,"method":"resources/list"}""")).get("code"));
    }

    @Test
    void toolPathPlaceholdersMatchDeclaredParameters() {
        // Every {placeholder} in a tool path template must correspond to a declared parameter.
        for (McpTool tool : McpTools.all()) {
            int at = 0;
            while ((at = tool.path().indexOf('{', at)) >= 0) {
                int end = tool.path().indexOf('}', at);
                assertTrue(end > at, tool.name() + " has an unclosed brace in path");
                String param = tool.path().substring(at + 1, end);
                assertTrue(tool.params().stream().anyMatch(p -> p.name().equals(param)),
                        tool.name() + " references {" + param + "} in path without declaring it in params");
                at = end;
            }
        }
    }
}
