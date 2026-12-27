package io.vlinx.profiler.server;

import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.session.SessionManager;

/**
 * Exposes the full server routing table to tests in subpackages.
 *
 * <p>{@code VlxServerMain.buildRouter} is package-private, while MCP integration tests reside
 * under the {@code mcp} subpackage. Providing a test-only bridge keeps the production entry
 * point internal.
 */
public final class VlxServerTestAccess {

    private VlxServerTestAccess() {
    }

    public static Router router(SessionManager sessions) {
        return VlxServerMain.buildRouter(sessions);
    }
}
