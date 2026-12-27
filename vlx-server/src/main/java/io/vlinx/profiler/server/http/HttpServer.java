package io.vlinx.profiler.server.http;

import io.vlinx.profiler.server.Log;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal HTTP/1.1 server running one virtual thread per connection.
 *
 * <p>Why not {@code com.sun.net.httpserver}: it does not expose the underlying socket needed for
 * WebSocket upgrades and relies on an internal JDK module. Why not an NIO event loop: with virtual
 * threads, thread-per-connection scales to tens of thousands of connections without callbacks or
 * state machines, keeping control flow straightforward.
 *
 * <p>Listens on IPv4 only. Dual-stack or IPv6-only binding causes hard-to-diagnose failures when a
 * browser resolves {@code localhost} to {@code 127.0.0.1} while the server is bound only to
 * {@code ::1}.
 */
public final class HttpServer implements Closeable {

    /** Maximum request line / header line length (8 KB) to guard against unbounded lines exhausting memory. */
    private static final int MAX_LINE = 8192;
    private static final int MAX_HEADERS = 64;
    /** Maximum request body size (8 MB); endpoints only accept small JSON control payloads. */
    private static final int MAX_BODY = 8 * 1024 * 1024;
    /** Closes idle keep-alive connections after this timeout without a new request. */
    private static final int IDLE_TIMEOUT_MILLIS = 120_000;

    /** WebSocket upgrade hook. Returning {@code true} transfers ownership of the socket away from the HTTP loop. */
    public interface UpgradeHandler {
        boolean upgrade(HttpRequest request, Socket socket, InputStream in, OutputStream out) throws IOException;
    }

    private final String host;
    private final int port;
    private final Router router;
    private final StaticSite site;
    private final UpgradeHandler upgradeHandler;

    private ServerSocket serverSocket;
    private volatile boolean running;

    public HttpServer(String host, int port, Router router, StaticSite site, UpgradeHandler upgradeHandler) {
        this.host = host;
        this.port = port;
        this.router = router;
        this.site = site;
        this.upgradeHandler = upgradeHandler;
    }

    public int port() {
        return serverSocket == null ? port : serverSocket.getLocalPort();
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(InetAddress.getByName(host), port), 256);
        running = true;
        Thread.ofVirtual().name("vlx-accept").start(this::acceptLoop);
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                Thread.ofVirtual().name("vlx-conn-" + socket.getPort()).start(() -> serve(socket));
            } catch (IOException e) {
                if (running) {
                    Log.error("Failed to accept client connection", e);
                }
                return;
            }
        }
    }

    private void serve(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(IDLE_TIMEOUT_MILLIS);
            // Wrap the socket stream in a single BufferedInputStream and pass it through: readLine
            // reads byte-by-byte (avoiding one syscall per byte), and a WebSocket upgrade must
            // reuse the exact same buffered stream so prefetched bytes are not lost.
            InputStream in = new java.io.BufferedInputStream(socket.getInputStream(), 8192);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 16384);
            while (running && !socket.isClosed()) {
                HttpRequest request;
                try {
                    request = readRequest(in, out);
                } catch (SocketTimeoutException | SocketException e) {
                    return;
                }
                if (request == null) {
                    return;                       // Peer closed connection cleanly
                }
                try (Log.RequestContext ignored = Log.request(request.header("x-request-id"))) {
                    if (request.isWebSocketUpgrade() && upgradeHandler != null
                            && upgradeHandler.upgrade(request, socket, in, out)) {
                        return;                       // Socket handed off to WebSocket
                    }
                    HttpResponse response = dispatch(request);
                    boolean keepAlive = !"close".equalsIgnoreCase(request.header("connection"));
                    writeResponse(out, response, keepAlive);
                    if (!keepAlive) {
                        return;
                    }
                }
            }
        } catch (IOException e) {
            Log.debug("Connection error: {}", e.getMessage());
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Nothing actionable on close failure
            }
        }
    }

    private HttpResponse dispatch(HttpRequest request) {
        long startNanos = System.nanoTime();
        HttpResponse response;
        try {
            if ("OPTIONS".equals(request.method())) {
                // Allow CORS preflight requests when the frontend dev server runs on a separate port
                response = new HttpResponse(204, "text/plain", new byte[0]);
            } else {
                Router.Handler handler = router.match(request);
                if (handler != null) {
                    response = handler.handle(request);
                } else if (isApiPath(request.path())) {
                    response = HttpResponse.error(404, "Endpoint not found: " + request.path());
                } else if (site != null) {
                    if (!"GET".equals(request.method())) {
                        response = HttpResponse.error(405, "Static assets and pages only support GET requests");
                        response.header("Allow", "GET");
                    } else {
                        response = site.serve(request.path());
                    }
                } else {
                    response = HttpResponse.error(404, "Resource not found; web UI assets are not available");
                }
            }
        } catch (HttpException e) {
            response = HttpResponse.error(e.status(), e.getMessage());
        } catch (Exception e) {
            Log.error(e, "Failed to handle request method={} path={}", request.method(), request.path());
            String detail = e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage());
            response = HttpResponse.error(500, "Internal server error: " + detail);
        }
        response.headers().putIfAbsent("Access-Control-Allow-Origin", "*");
        response.headers().putIfAbsent("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        response.headers().putIfAbsent("Access-Control-Allow-Headers", "Content-Type, X-Request-Id");
        response.headers().putIfAbsent("Access-Control-Expose-Headers", "X-Request-Id");
        response.headers().put("X-Request-Id", Log.requestId());
        long costMillis = (System.nanoTime() - startNanos) / 1_000_000;
        Log.info("method={} path={} status={} durationMs={} bytes={}", request.method(), request.path(),
                response.status(), costMillis, response.body().length);
        return response;
    }

    private static boolean isApiPath(String path) {
        return path.startsWith("/api/") || path.equals("/api")
                || path.startsWith("/ws/") || path.equals("/ws");
    }

    // ---------------- Wire framing ----------------

    private HttpRequest readRequest(InputStream in, OutputStream out) throws IOException {
        String requestLine = readLine(in);
        if (requestLine == null) {
            return null;
        }
        while (requestLine.isEmpty()) {          // Tolerate extra leading blank lines between keep-alive requests
            requestLine = readLine(in);
            if (requestLine == null) {
                return null;
            }
        }
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            throw new IOException("Malformed HTTP request line: " + requestLine);
        }
        String method = parts[0];
        String target = parts[1];

        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 0; i < MAX_HEADERS; i++) {
            String line = readLine(in);
            if (line == null) {
                return null;
            }
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(),
                        line.substring(colon + 1).trim());
            }
        }

        if ("100-continue".equalsIgnoreCase(headers.get("expect"))) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        byte[] body = new byte[0];
        String lengthHeader = headers.get("content-length");
        if (lengthHeader != null && !lengthHeader.isEmpty()) {
            int length;
            try {
                length = Integer.parseInt(lengthHeader.trim());
            } catch (NumberFormatException e) {
                throw new IOException("Invalid Content-Length header: " + lengthHeader);
            }
            if (length > MAX_BODY) {
                throw new IOException("Request body too large: " + length + " bytes");
            }
            body = in.readNBytes(length);
            if (body.length != length) {
                throw new IOException("Incomplete request body: expected " + length + " bytes, read " + body.length);
            }
        }
        return new HttpRequest(method, target, headers, body);
    }

    /** Reads a single CRLF/LF-terminated line without the line ending, or {@code null} on EOF. */
    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                byte[] bytes = buf.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') {
                    len--;
                }
                return new String(bytes, 0, len, StandardCharsets.UTF_8);
            }
            buf.write(c);
            if (buf.size() > MAX_LINE) {
                throw new IOException("Request line or header exceeds " + MAX_LINE + " bytes");
            }
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.UTF_8);
    }

    private static void writeResponse(OutputStream out, HttpResponse response, boolean keepAlive)
            throws IOException {
        StringBuilder head = new StringBuilder(256);
        head.append("HTTP/1.1 ").append(response.status()).append(' ')
                .append(HttpResponse.reasonPhrase(response.status())).append("\r\n");
        for (Map.Entry<String, String> e : response.headers().entrySet()) {
            head.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        head.append("Content-Length: ").append(response.body().length).append("\r\n");
        head.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n");
        head.append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.UTF_8));
        out.write(response.body());
        out.flush();
    }

    @Override
    public void close() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException e) {
            Log.debug("Failed to close server socket: {}", e.getMessage());
        }
    }
}
