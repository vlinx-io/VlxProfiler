package io.vlinx.profiler.server.mcp;

import io.vlinx.profiler.server.VlxServerTestAccess;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that every query parameter declared on an MCP tool is actually read by its backing
 * HTTP endpoint.
 *
 * <p>Guards against silent parameter-name drift (for example, a tool declaring {@code n} while the
 * endpoint reads {@code limit}), which would otherwise return default row counts without error.
 */
class McpParamsEffectiveTest {

    @TempDir
    Path dir;

    /**
     * Parameters not passed directly as literal query parameter names.
     *
     * <p>{@code path} is sent in the {@code open_snapshot} POST body, and {@code thresholds} is
     * expanded by {@code McpServer} into individual {@code key=value} query parameters such as
     * {@code gc.maxPauseShare=0.03}.
     */
    private static final Set<String> NOT_QUERY_PARAMS = Set.of("path", "thresholds");

    @Test
    void everyDeclaredQueryParameterIsReadByBackingEndpoint() throws Exception {
        Path snapshot = TestSnapshotFactory.writeFullSnapshot(dir.resolve("full.vlxsnap"));
        try (SessionManager sessions = new SessionManager()) {
            Session session = sessions.open(snapshot.toString());
            Router router = VlxServerTestAccess.router(sessions);

            List<String> problems = new ArrayList<>();
            for (McpTool tool : McpTools.all()) {
                if (!"GET".equals(tool.method())) {
                    continue;   // open_snapshot uses a JSON POST body rather than query parameters.
                }
                Set<String> declared = new TreeSet<>();
                StringBuilder query = new StringBuilder();
                String path = tool.path().replace("{session}", session.id());
                for (McpTool.Param p : tool.params()) {
                    if (tool.isPathParam(p.name())) {
                        path = path.replace("{" + p.name() + "}", sampleValue(tool, p));
                        continue;
                    }
                    if (NOT_QUERY_PARAMS.contains(p.name())) {
                        continue;
                    }
                    declared.add(p.name());
                    query.append(query.length() == 0 ? '?' : '&')
                            .append(p.name()).append('=').append(sampleValue(tool, p));
                }
                if (declared.isEmpty()) {
                    continue;
                }

                HttpRequest request = new HttpRequest("GET", path + query, Map.of(), new byte[0]);
                Router.Handler handler = router.match(request);
                assertNotNull(handler, "No route matched path for tool " + tool.name() + ": " + path);
                try {
                    handler.handle(request);
                } catch (RuntimeException e) {
                    // Synthetic snapshots may lack optional sections; query parameters are parsed beforehand.
                }
                Set<String> read = request.readQueryKeys();
                for (String name : declared) {
                    if (!read.contains(name)) {
                        problems.add(tool.name() + " declares parameter " + name
                                + ", but " + tool.path() + " never read it (actually read: "
                                + new TreeSet<>(read) + ")");
                    }
                }
            }
            assertTrue(problems.isEmpty(), String.join("\n", problems));
        }
    }

    /** Produces a type-compatible sample value for parameter parsing verification. */
    private static String sampleValue(McpTool tool, McpTool.Param p) {
        return switch (p.type()) {
            case "integer" -> "1";
            case "number" -> "1";
            case "boolean" -> "true";
            default -> defaultStringFor(p.name());
        };
    }

    /** Supplies valid enum values for string parameters so endpoints do not short-circuit with HTTP 400. */
    private static String defaultStringFor(String name) {
        return switch (name) {
            case "kind" -> "all";
            case "sort" -> "total";
            case "name" -> "gc-pressure";
            default -> "x";
        };
    }
}
