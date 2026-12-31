package io.vlinx.profiler.server;

import io.vlinx.profiler.server.api.CompareApi;
import io.vlinx.profiler.server.api.CpuApi;
import io.vlinx.profiler.server.api.CallTracerApi;
import io.vlinx.profiler.server.api.ComplexityApi;
import io.vlinx.profiler.server.api.DiagnosticsApi;
import io.vlinx.profiler.server.api.ExceptionsApi;
import io.vlinx.profiler.server.api.GcApi;
import io.vlinx.profiler.server.api.HeapApi;
import io.vlinx.profiler.server.api.ProbeApi;
import io.vlinx.profiler.server.api.ProbeDetailsApi;
import io.vlinx.profiler.server.api.HeapWalkerApi;
import io.vlinx.profiler.server.api.InspectionsApi;
import io.vlinx.profiler.server.api.LiveApi;
import io.vlinx.profiler.server.api.MBeanApi;
import io.vlinx.profiler.server.api.MonitorsApi;
import io.vlinx.profiler.server.api.SessionApi;
import io.vlinx.profiler.server.api.ThreadDumpsApi;
import io.vlinx.profiler.server.api.ThreadsApi;
import io.vlinx.profiler.server.api.TraceApi;
import io.vlinx.profiler.server.http.HttpServer;
import io.vlinx.profiler.server.live.AgentListener;
import io.vlinx.profiler.server.live.LiveHub;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.http.StaticSite;
import io.vlinx.profiler.server.mcp.McpServer;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.server.ws.WsConnection;
import io.vlinx.profiler.server.ws.WsHandshake;

import java.awt.Desktop;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Server entry point.
 *
 * <p>Listens on {@code 127.0.0.1} by default. Profiler data contains full call stacks, SQL
 * queries, and heap object contents, which are far more sensitive than ordinary application
 * logs and should not be exposed on the network by default. Remote access requires passing
 * {@code --host} explicitly.
 */
public final class VlxServerMain {

    private static final int DEFAULT_PORT = 19870;
    /** Port that the profiling agent connects to; see WireProtocol.DEFAULT_AGENT_PORT. */
    private static final int DEFAULT_AGENT_PORT =
            io.vlinx.profiler.protocol.WireProtocol.DEFAULT_AGENT_PORT;

    private VlxServerMain() {
    }

    public static void main(String[] args) throws Exception {
        // Default console encoding on Windows may not be UTF-8; align stdout/stderr with file logs.
        System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out),
                true, java.nio.charset.StandardCharsets.UTF_8));
        System.setErr(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.err),
                true, java.nio.charset.StandardCharsets.UTF_8));
        if (has(args, "--help") || has(args, "-h")) {
            printUsage();
            return;
        }

        // MCP mode must capture stdout before any log line is emitted; otherwise early log output
        // corrupts the JSON-RPC stream on stdout and fails client parsing.
        if (has(args, "--mcp")) {
            runMcp(args);
            return;
        }

        int port = Integer.parseInt(value(args, "--port", String.valueOf(DEFAULT_PORT)));
        String host = value(args, "--host", "127.0.0.1");
        String openPath = value(args, "--open", null);
        boolean noBrowser = has(args, "--no-browser");
        if (has(args, "--debug")) Log.setDebugEnabled(true);

        int agentPort = Integer.parseInt(
                value(args, "--agent-port", String.valueOf(DEFAULT_AGENT_PORT)));
        // The agent channel binds to loopback independently of --host. Its initial frame carries
        // full target process metadata and accepts reverse control commands, so exposing it on
        // external interfaces would expose target JVM control. Remote attach uses SSH tunneling.
        String agentHost = value(args, "--agent-host", "127.0.0.1");
        String agentToken = value(args, "--agent-token", null);
        boolean noAgentChannel = has(args, "--no-agent-channel");

        SessionManager sessions = new SessionManager();
        Router router = buildRouter(sessions);
        LiveHub hub = new LiveHub(sessions);
        LIVE_HUB = hub;

        AgentListener agentListener = null;
        if (!noAgentChannel) {
            Path workDir = liveWorkDir();
            try {
                agentListener = agentToken == null
                        ? new AgentListener(sessions, workDir, agentHost, agentPort)
                        : new AgentListener(sessions, workDir, agentHost, agentPort, agentToken);
                agentListener.addListener(hub);
                agentListener.start();
            } catch (java.io.IOException e) {
                // Failure to bind the agent port must not abort the entire server because offline
                // snapshot analysis does not depend on it, but log clearly that live sessions are unavailable.
                Log.error("Failed to start agent data channel ({}:{}): {}. Live sessions are unavailable; "
                        + "offline snapshot analysis is unaffected", agentHost, agentPort, e.getMessage());
            }
        }

        // Serve built web frontend assets if available so a single JAR provides the full service.
        StaticSite site = findWebRoot();
        if (site != null) {
            Log.info("Frontend asset directory: {}", site.root());
        } else {
            Log.info("Frontend build assets not found; serving API only. Build frontend with: ./build.sh web");
        }

        HttpServer server = new HttpServer(host, port, router, site, VlxServerMain::upgrade);
        server.start();

        String base = "http://" + host + ":" + server.port();
        Log.info("Server started: {}", base);

        if (openPath != null) {
            try {
                var session = sessions.open(openPath);
                Log.info("Opened snapshot {}, session {}", openPath, session.id());
                if (!noBrowser) {
                    browse(base + "/s/" + session.id());
                }
            } catch (Exception e) {
                Log.error("Failed to open snapshot: {}", e.getMessage());
            }
        } else if (!noBrowser) {
            browse(base);
        }

        AgentListener toClose = agentListener;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            Log.info("Shutting down");
            server.close();
            if (toClose != null) {
                toClose.close();
            }
            sessions.close();
        }));

        if (has(args, "--exit-on-stdin-eof")) {
            // Windows has no SIGTERM; parent launchers (IDE plugins, test harnesses) would otherwise
            // forcefully terminate the process, skipping shutdown hooks and leaving token files behind.
            // Closing stdin triggers a clean shutdown via the registered shutdown hooks.
            try (var in = System.in) {
                while (in.read() >= 0) {
                    // Discard input bytes; wait only for EOF.
                }
            }
            Log.info("Standard input closed; exiting");
            System.exit(0);
        }

        // Park the main thread while worker threads serve requests.
        Thread.currentThread().join();
    }

    /**
     * Registers all API endpoints onto a single router.
     *
     * <p>Both the HTTP server and the MCP server share this routing table: each MCP tool dispatches
     * an in-process request against the same router so UI views and AI agents always observe identical numbers.
     */
    static Router buildRouter(SessionManager sessions) {
        Router router = new Router();
        new SessionApi(sessions).register(router);
        new CpuApi(sessions).register(router);
        new CallTracerApi(sessions).register(router);
        new ComplexityApi(sessions).register(router);
        new HeapApi(sessions).register(router);
        new HeapWalkerApi(sessions).register(router);   // Heap Walker selection step chains
        new InspectionsApi(sessions).register(router);  // Built-in heap inspections
        // Automated diagnostics across analyzers, leak suspects, and heap inspections
        new DiagnosticsApi(sessions).register(router);
        // Exceptions aggregated by exception class and throw site (opt-in collection)
        new ExceptionsApi(sessions).register(router);
        // Individual GC pause events rather than the monotonic cumulative telemetry curve
        new GcApi(sessions).register(router);
        new ThreadsApi(sessions).register(router);
        // Thread dumps: per-thread stack frames at a point in time and diffs between two dumps
        new ThreadDumpsApi(sessions).register(router);
        new MonitorsApi(sessions).register(router);
        // Probes: individual JDBC SQL queries, HTTP requests, and other high-level events
        new ProbeApi(sessions).register(router);
        new ProbeDetailsApi(sessions).register(router);
        // Distributed request tracing across multiple JVM snapshots correlated by trace ID
        new TraceApi(sessions).register(router);
        // Cross-snapshot comparison (operates on two or more sessions rather than a single session)
        new CompareApi(sessions).register(router);
        // Live sessions: status, control commands, and saving buffered live data as a snapshot
        new LiveApi(sessions).register(router);
        // MBean browser (live sessions only; returns 409 for offline snapshots)
        new MBeanApi(sessions).register(router);
        return router;
    }

    /**
     * Runs as an MCP server reading JSON-RPC from stdin and writing JSON-RPC to stdout.
     *
     * <p>The MCP specification forbids writing anything other than protocol messages to stdout,
     * whereas {@link Log} writes to {@code System.out}. Redirect {@code System.out} to stderr first
     * and reserve the original stdout stream exclusively for MCP framing.
     *
     * <p>Register with Claude Code using:
     * {@code claude mcp add vlx -- java -jar dist/vlx-server.jar --mcp}
     */
    private static void runMcp(String[] args) throws Exception {
        java.io.PrintStream protocolOut = McpServer.captureStdout();
        if (has(args, "--debug")) Log.setDebugEnabled(true);
        SessionManager sessions = new SessionManager();
        Runtime.getRuntime().addShutdownHook(new Thread(sessions::close));
        // Startup logs go to stderr; MCP clients do not treat stderr output as an error signal.
        Log.info("MCP server ready, protocol version {}", McpServer.PROTOCOL_VERSION);
        new McpServer(buildRouter(sessions), protocolOut).serve();
        Log.info("Standard input closed; exiting");
    }

    /**
     * Hub for live sessions. Held in a static field because the WebSocket upgrade callback
     * cannot close over local variables in {@code main}; assigned once during startup.
     */
    private static volatile LiveHub LIVE_HUB;

    /**
     * Handles WebSocket upgrades.
     *
     * <p>Live sessions use this channel to stream real-time telemetries and send control commands.
     * Offline snapshot sessions may also connect without error; they receive an initial offline
     * status frame so the frontend can hide live recording controls.
     */
    private static boolean upgrade(io.vlinx.profiler.server.http.HttpRequest request,
                                   java.net.Socket socket, java.io.InputStream in,
                                   java.io.OutputStream out) throws java.io.IOException {
        long startNanos = System.nanoTime();
        String path = request.path();
        if (!path.startsWith("/ws/sessions/")) {
            return false;
        }
        String sessionId = path.substring("/ws/sessions/".length());

        String key = request.header("Sec-WebSocket-Key");
        if (key == null || key.isBlank()) {
            return false;
        }
        out.write(WsHandshake.response(key, Log.requestId()));
        out.flush();
        Log.info("method={} path={} status=101 durationMs={}", request.method(), path,
                (System.nanoTime() - startNanos) / 1_000_000);

        LiveHub hub = LIVE_HUB;
        WsConnection connection = new WsConnection(sessionId, socket, in, out,
                new WsConnection.Listener() {
                    @Override
                    public void onOpen(WsConnection conn) {
                        Log.debug("WebSocket connected: {}", conn.id());
                        if (hub != null) {
                            hub.attach(conn);
                        }
                    }

                    @Override
                    public void onText(WsConnection conn, String text) {
                        if (hub == null) {
                            conn.sendText("{\"type\":\"error\",\"text\":\"Live channel is not enabled\"}");
                            return;
                        }
                        hub.onText(conn, text);
                    }

                    @Override
                    public void onClose(WsConnection conn, int code, String reason) {
                        Log.debug("WebSocket disconnected: {} ({})", conn.id(), code);
                        if (hub != null) {
                            hub.detach(conn);
                        }
                    }
                });
        connection.readLoop();
        return true;
    }

    /**
     * Creates the staging directory for temporary live-session snapshots.
     *
     * <p>Placed in a dedicated subdirectory under the system temporary directory so each session
     * cleans up its own files on close without cluttering the user's working directory.
     */
    private static Path liveWorkDir() {
        try {
            // Separate server instances must not share staging files such as live-s1.
            return java.nio.file.Files.createTempDirectory("vlx-live-");
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Failed to create temporary directory for live sessions", e);
        }
    }

    /** Searches standard locations for built frontend assets: next to the JAR, parent dir, or source tree. */
    private static StaticSite findWebRoot() {
        Path[] candidates = {
                Path.of("vlx-web", "dist"),
                Path.of("web"),
                Path.of("..", "vlx-web", "dist"),
        };
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                StaticSite site = StaticSite.openIfPresent(candidate);
                if (site != null) {
                    return site;
                }
            }
        }
        return null;
    }

    private static void browse(String url) {
        try {
            if (Desktop.isDesktopSupported()
                    && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(new URI(url));
            }
        } catch (Throwable t) {
            // Failing to launch a browser is non-fatal; the server URL has already been logged.
            Log.debug("Could not open browser automatically: {}", t.toString());
        }
    }

    private static boolean has(String[] args, String name) {
        for (String arg : args) {
            if (arg.equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static String value(String[] args, String name, String defaultValue) {
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals(name)) {
                return args[i + 1];
            }
        }
        return defaultValue;
    }

    private static void printUsage() {
        System.out.println("""
                vlx-server -- Profiling analysis server and web UI

                Usage: java -jar vlx-server.jar [options]

                  --port <port>       HTTP listen port (default: 19870)
                  --host <addr>       HTTP listen address (default: 127.0.0.1)
                  --open <snapshot>   Open a snapshot file immediately on startup
                  --no-browser        Do not open a web browser automatically
                  --debug             Enable debug logging

                  --agent-port <port>  Port for incoming agent connections (default: 19871)
                  --agent-host <addr>  Listen address for the agent channel (default: 127.0.0.1)
                  --agent-token <str>  Handshake token; generated randomly into a restricted file if omitted
                  --no-agent-channel   Disable the agent channel (offline analysis only)
                  --exit-on-stdin-eof  Exit cleanly when stdin closes (useful on Windows where SIGTERM is unavailable)
                  --mcp                Run as an MCP server reading/writing JSON-RPC over stdin/stdout
                                       without starting the HTTP server.
                                       Register with Claude Code:
                                       claude mcp add vlx -- java -jar vlx-server.jar --mcp

                Binds to the loopback interface by default. Profiler snapshots contain full call
                stacks, SQL queries, and heap contents; pass --host 0.0.0.0 explicitly for remote
                access and enforce your own access controls.

                The agent channel listen address is independent of --host and always defaults to
                loopback because connected agents transmit target process data and accept control
                commands. To profile a process on a remote host, use vprof attach --host, which
                forwards the port over an SSH tunnel.

                Pass server and token options when loading the native agent:
                java -agentpath:libvlxagent.so=cpu=true,server=127.0.0.1:19871,token=<token>
                """);
    }
}
