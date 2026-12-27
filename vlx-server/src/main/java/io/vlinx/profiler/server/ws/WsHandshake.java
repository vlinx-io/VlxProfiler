package io.vlinx.profiler.server.ws;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * WebSocket HTTP upgrade handshake helper (RFC 6455 Section 4.2.2).
 *
 * <p>The handshake is an HTTP upgrade request carrying a random {@code Sec-WebSocket-Key}; the
 * server concatenates that key with the RFC 6455 magic GUID, computes its SHA-1 digest, and
 * returns the Base64-encoded result in {@code Sec-WebSocket-Accept}. This is not a cryptographic
 * authentication mechanism -- it simply proves that the server speaks WebSocket rather than
 * returning an unrelated HTTP 101 response.
 */
public final class WsHandshake {

    /** RFC 6455 handshake GUID constant (must not be modified). */
    public static final String MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private WsHandshake() {
    }

    public static String acceptKey(String clientKey) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((clientKey + MAGIC).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 MessageDigest unavailable in this JDK", e);
        }
    }

    /** Builds the HTTP 101 Switching Protocols handshake response bytes. */
    public static byte[] response(String clientKey) { return response(clientKey, "system"); }

    public static byte[] response(String clientKey, String requestId) {
        if (!requestId.matches("[A-Za-z0-9._-]{1,64}"))
            throw new IllegalArgumentException("Invalid request ID");
        String text = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + acceptKey(clientKey) + "\r\n"
                + "X-Request-Id: " + requestId + "\r\n"
                + "\r\n";
        return text.getBytes(StandardCharsets.US_ASCII);
    }
}
