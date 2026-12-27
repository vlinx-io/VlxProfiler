package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.FrameCodec;
import io.vlinx.profiler.protocol.LiveFrames;
import io.vlinx.profiler.protocol.TokenFiles;
import io.vlinx.profiler.protocol.WireProtocol;
import io.vlinx.profiler.server.Log;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * TCP listener accepting reverse connections from profiling agents.
 *
 * <h2>Why the agent connects to the server (reverse connection)</h2>
 *
 * <p>Target JVMs frequently run inside containers. Connecting inbound from outside requires
 * discovering the container IP, exposing a port, and opening network policies. Having the agent
 * dial out avoids all of that: the agent only needs a reachable {@code host:port}.
 *
 * <h2>Loopback-only by default</h2>
 *
 * <p>The initial handshake frame carries full target process metadata, and the same channel accepts
 * live profiling control commands in the reverse direction. Exposing this listener to the network
 * would hand control of the profiled JVM to anyone able to reach the port. Cross-machine attach
 * tunnels over SSH (established locally by {@code vlx attach --host}) without exposing the listener.
 *
 * <h2>Authentication token</h2>
 *
 * <p>On startup the server generates a random token and writes it to a permission-restricted file.
 * The agent authenticates via {@code server=host:port,token=@/path/to/file}. Passing the token by
 * file keeps it out of URLs, shell history, and process listings ({@code ps}).
 *
 * <p>Token authentication is enforced even on loopback because other local users on a shared host
 * can also connect to loopback ports.
 */
public final class AgentListener implements AutoCloseable {

    /** Heartbeat interval advertised to the agent during the welcome handshake. */
    private static final int HEARTBEAT_MILLIS = 2000;
    /** Read timeout before treating a silent connection as dead (4x heartbeat interval to tolerate jitter). */
    private static final int READ_TIMEOUT_MILLIS = HEARTBEAT_MILLIS * 4;

    private final SessionManager sessions;
    private final Path workDir;
    private final String token;
    private final Path tokenFile;
    private final ServerSocket serverSocket;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final List<Connection> connections = new CopyOnWriteArrayList<>();
    /** Active connections indexed by session ID, used to route control commands to the right agent. */
    private final Map<String, Connection> bySession = new ConcurrentHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    /** Callback interface for live session lifecycle and frame events (used by WebSocket telemetry push). */
    public interface Listener {
        void onFrame(LiveSession session, FrameCodec.Frame frame);

        void onConnected(LiveSession session);

        void onDisconnected(LiveSession session, String reason);
    }

    public AgentListener(SessionManager sessions, Path workDir, String host, int port)
            throws IOException {
        this(sessions, workDir, host, port, generateToken());
    }

    public AgentListener(SessionManager sessions, Path workDir, String host, int port,
                         String token) throws IOException {
        this.sessions = sessions;
        this.workDir = workDir;
        this.token = token;
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        // Bind explicitly to an IPv4 address. Leaving the address family unspecified can bind to
        // IPv6 :: in some environments, causing connection failures when clients dial 127.0.0.1.
        this.serverSocket.bind(new InetSocketAddress(InetAddress.getByName(host), port), 32);
        try { this.tokenFile = TokenFiles.create(workDir, token); }
        catch (IOException e) { this.serverSocket.close(); throw e; }
    }

    /** Returns the bound TCP port (useful when {@code 0} was passed to let the OS assign an ephemeral port). */
    public int port() {
        return serverSocket.getLocalPort();
    }

    public Path tokenFile() { return tokenFile; }

    public String token() {
        return token;
    }

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    /** Starts the background accept thread; each accepted agent connection spawns its own reader thread. */
    public void start() {
        Thread acceptor = new Thread(this::acceptLoop, "vlx-agent-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
        Log.info("Agent data listener ready on {}:{}", serverSocket.getInetAddress().getHostAddress(), port());
        Log.info("Agent token file: {} (pass via --token-file when attaching)", tokenFile);
    }

    private void acceptLoop() {
        while (running.get()) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                if (running.get()) {
                    Log.error("Error accepting agent connection", e);
                }
                return;
            }
            Connection connection = new Connection(socket);
            connections.add(connection);
            Thread worker = new Thread(connection::run, "vlx-agent-" + socket.getPort());
            worker.setDaemon(true);
            worker.start();
        }
    }

    /** Looks up the active agent connection for {@code sessionId} to send control commands, or {@code null} if absent. */
    public Connection connectionOf(String sessionId) {
        return bySession.get(sessionId);
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        try {
            serverSocket.close();
            java.nio.file.Files.deleteIfExists(tokenFile);
        } catch (IOException ignored) {
            // Failing to close the server socket does not prevent closing active connections below.
        }
        for (Connection c : connections) {
            c.closeQuietly("Server shutting down");
        }
        connections.clear();
        bySession.clear();
    }

    private static String generateToken() {
        byte[] bytes = new byte[18];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** A single connected agent channel. */
    public final class Connection implements LiveSession.CommandSink {

        private final Socket socket;
        private volatile LiveSession session;
        private OutputStream out;
        /** Serializes outbound writes: handshake replies run on this reader thread while control commands arrive on HTTP threads. */
        private final Object writeLock = new Object();

        Connection(Socket socket) {
            this.socket = socket;
        }

        public LiveSession session() {
            return session;
        }

        void run() {
            String reason = "Connection closed normally";
            try {
                socket.setTcpNoDelay(true);      // Latency matters more than batching on a live control/telemetry channel
                socket.setSoTimeout(READ_TIMEOUT_MILLIS);
                InputStream in = new BufferedInputStream(socket.getInputStream(), 1 << 16);
                synchronized (writeLock) {
                    out = new BufferedOutputStream(socket.getOutputStream(), 1 << 14);
                }

                FrameCodec.Frame first = FrameCodec.read(in);
                if (first == null || first.type() != WireProtocol.FRAME_HELLO) {
                    reject("First frame must be HELLO handshake, got "
                            + (first == null ? "EOF" : first.typeName()));
                    return;
                }
                LiveFrames.Hello hello = LiveFrames.Hello.decode(first.payload());
                String problem = check(hello);
                if (problem != null) {
                    reject(problem);
                    reason = problem;
                    return;
                }

                String id = sessions.nextId();
                LiveSession live = new LiveSession(id, workDir, hello, this);
                this.session = live;
                sessions.register(live);
                bySession.put(id, this);
                send(WireProtocol.FRAME_WELCOME,
                        LiveFrames.Welcome.accept(id, HEARTBEAT_MILLIS).encode());
                Log.info("Session {} attached to agent: pid {} ({}), {} {}",
                        id, hello.pid, hello.processName, hello.jvmVendor, hello.jvmVersion);
                for (Listener l : listeners) {
                    l.onConnected(live);
                }

                readFrames(in, live);
            } catch (java.net.SocketTimeoutException e) {
                reason = "Connection timed out after " + READ_TIMEOUT_MILLIS + " ms without incoming frames";
            } catch (EOFException e) {
                reason = "Connection closed mid-frame: " + e.getMessage();
            } catch (IOException e) {
                reason = "Connection I/O error: " + e.getMessage();
            } catch (RuntimeException e) {
                // Always drop the connection on frame decode errors; continuing would interpret misaligned bytes as frames.
                reason = "Malformed frame received, closing connection: " + e.getMessage();
                Log.error("Received malformed frame on agent connection", e);
            } finally {
                finish(reason);
            }
        }

        private void readFrames(InputStream in, LiveSession live) throws IOException {
            while (running.get()) {
                FrameCodec.Frame frame = FrameCodec.read(in);
                if (frame == null) {
                    return;
                }
                live.data().accept(frame);
                for (Listener l : listeners) {
                    try {
                        l.onFrame(live, frame);
                    } catch (RuntimeException e) {
                        // A failing listener must not tear down the agent connection.
                        Log.error("Listener failed while dispatching " + frame.typeName(), e);
                    }
                }
            }
        }

        /** Validates the agent HELLO frame; returns {@code null} if valid or a rejection message otherwise. */
        private String check(LiveFrames.Hello hello) {
            if (hello.protocolVersion != WireProtocol.PROTOCOL_VERSION) {
                return "Protocol version mismatch: agent sent " + hello.protocolVersion
                        + ", server expects " + WireProtocol.PROTOCOL_VERSION
                        + ". Use matching vlx versions on both sides";
            }
            // Constant-time comparison rather than String.equals: short-circuiting leaks prefix
            // match length via timing side channels, which is unnecessary to leave open even on loopback.
            if (!constantTimeEquals(token, hello.token)) {
                return "Invalid authentication token. Check the token file path logged at server startup";
            }
            return null;
        }

        private void reject(String reason) {
            Log.info("Rejected agent connection: {}", reason);
            try {
                send(WireProtocol.FRAME_WELCOME, LiveFrames.Welcome.reject(reason).encode());
            } catch (IOException ignored) {
                // Peer may have already disconnected; best-effort rejection frame only.
            }
            closeQuietly(reason);
        }

        @Override
        public void send(LiveFrames.Command command) throws IOException {
            send(WireProtocol.FRAME_COMMAND, command.encode());
        }

        private void send(int type, byte[] payload) throws IOException {
            synchronized (writeLock) {
                if (out == null) {
                    throw new IOException("Connection output stream is not initialized yet");
                }
                FrameCodec.write(out, type, payload);
            }
        }

        private void finish(String reason) {
            LiveSession live = session;
            if (live != null) {
                bySession.remove(live.id());
                live.markDisconnected(reason);
                for (Listener l : listeners) {
                    try {
                        l.onDisconnected(live, reason);
                    } catch (RuntimeException e) {
                        Log.error("Listener failed while handling disconnect notification", e);
                    }
                }
            }
            connections.remove(this);
            closeQuietly(reason);
        }

        void closeQuietly(String reason) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Ignore close errors on an already-closed socket.
            }
        }
    }

    /**
     * Constant-time string comparison for equal-length strings.
     *
     * <p>Returns {@code false} immediately when lengths differ since token length is fixed and public.
     */
    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    /** Returns the number of currently connected agents. */
    public int liveConnectionCount() {
        return bySession.size();
    }

    /** Returns all currently active live sessions. */
    public List<Session> liveSessions() {
        return List.copyOf(sessions.list().stream().filter(Session::isLive).toList());
    }
}
