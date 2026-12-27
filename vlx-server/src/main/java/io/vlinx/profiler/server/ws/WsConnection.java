package io.vlinx.profiler.server.ws;

import io.vlinx.profiler.server.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An established WebSocket connection after HTTP upgrade handshake completion.
 *
 * <p>Reads run in a blocking loop on a dedicated virtual thread. Writes may originate from any
 * thread (heartbeats, telemetry pushes), so frame transmission is synchronized on
 * {@link #writeLock} at full-frame granularity -- interleaving raw bytes from concurrent writers
 * on the same socket would corrupt frame boundaries on the wire.
 *
 * <p>Fragmented messages are reassembled here before delivery so higher-level listeners always
 * receive complete messages regardless of how the client frames its JSON payloads.
 */
public final class WsConnection {

    /** Upper-layer WebSocket event listener. */
    public interface Listener {
        void onOpen(WsConnection connection);

        void onText(WsConnection connection, String message);

        void onClose(WsConnection connection, int code, String reason);
    }

    private static final AtomicLong SEQ = new AtomicLong();

    private final String id;
    private final String sessionId;
    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Listener listener;
    private final Object writeLock = new Object();
    private volatile boolean closed;

    public WsConnection(String sessionId, Socket socket, InputStream in, OutputStream out, Listener listener) {
        this.id = "ws" + SEQ.incrementAndGet();
        this.sessionId = sessionId;
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.listener = listener;
    }

    public String id() {
        return id;
    }

    public String sessionId() {
        return sessionId;
    }

    public boolean isOpen() {
        return !closed && !socket.isClosed();
    }

    /** Blocks reading frames until the peer closes the connection or an I/O error occurs. Run on a dedicated virtual thread. */
    public void readLoop() {
        try {
            listener.onOpen(this);
            ByteArrayOutputStream fragments = new ByteArrayOutputStream();
            int fragmentOpcode = -1;
            while (isOpen()) {
                WsFrame frame = WsFrame.read(in);
                if (frame == null) {
                    break;
                }
                switch (frame.opcode()) {
                    case WsFrame.OP_PING -> sendFrame(WsFrame.OP_PONG, frame.payload());
                    case WsFrame.OP_PONG -> {
                        // Peer replied to our heartbeat ping; nothing else to do.
                    }
                    case WsFrame.OP_CLOSE -> {
                        int code = frame.payload().length >= 2
                                ? ((frame.payload()[0] & 0xFF) << 8) | (frame.payload()[1] & 0xFF)
                                : 1005;
                        String reason = frame.payload().length > 2
                                ? new String(frame.payload(), 2, frame.payload().length - 2, StandardCharsets.UTF_8)
                                : "";
                        closeWith(code == 1005 ? 1000 : code, reason);
                        return;
                    }
                    case WsFrame.OP_TEXT, WsFrame.OP_BINARY -> {
                        if (frame.fin()) {
                            deliver(frame.opcode(), frame.payload());
                        } else {
                            fragments.reset();
                            fragments.write(frame.payload());
                            fragmentOpcode = frame.opcode();
                        }
                    }
                    case WsFrame.OP_CONTINUATION -> {
                        if (fragmentOpcode < 0) {
                            throw new IOException("Received continuation frame without an active fragmented message");
                        }
                        fragments.write(frame.payload());
                        if (frame.fin()) {
                            deliver(fragmentOpcode, fragments.toByteArray());
                            fragments.reset();
                            fragmentOpcode = -1;
                        }
                    }
                    default -> throw new IOException("Unsupported WebSocket opcode: " + frame.opcode());
                }
            }
        } catch (IOException e) {
            Log.debug("WebSocket {} read loop ended: {}", id, e.getMessage());
        } finally {
            closeQuietly(1001, "Connection closed");
        }
    }

    private void deliver(int opcode, byte[] payload) {
        if (opcode != WsFrame.OP_TEXT) {
            Log.debug("WebSocket {} ignoring unexpected binary frame (text-only protocol)", id);
            return;
        }
        try {
            listener.onText(this, new String(payload, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            Log.error("Error handling WebSocket message", e);
        }
    }

    public void sendText(String text) {
        sendFrame(WsFrame.OP_TEXT, text.getBytes(StandardCharsets.UTF_8));
    }

    public void sendPing() {
        sendFrame(WsFrame.OP_PING, new byte[0]);
    }

    private void sendFrame(int opcode, byte[] payload) {
        if (closed) {
            return;
        }
        byte[] frame = WsFrame.encode(true, opcode, payload);
        synchronized (writeLock) {
            try {
                out.write(frame);
                out.flush();
            } catch (IOException e) {
                Log.debug("WebSocket {} send failed: {}", id, e.getMessage());
                closeQuietly(1011, "Send failed");
            }
        }
    }

    /** Initiates an orderly close by sending a CLOSE control frame before closing the underlying socket. */
    public void closeWith(int code, String reason) {
        if (closed) {
            return;
        }
        try {
            byte[] frame = WsFrame.encode(true, WsFrame.OP_CLOSE, WsFrame.closePayload(code, reason));
            synchronized (writeLock) {
                out.write(frame);
                out.flush();
            }
        } catch (IOException e) {
            Log.debug("Failed to send WebSocket close frame: {}", e.getMessage());
        }
        closeQuietly(code, reason);
    }

    private void closeQuietly(int code, String reason) {
        if (closed) {
            return;
        }
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
            // Socket is already closed.
        }
        try {
            listener.onClose(this, code, reason);
        } catch (RuntimeException e) {
            Log.error("Error in WebSocket onClose callback", e);
        }
    }
}
