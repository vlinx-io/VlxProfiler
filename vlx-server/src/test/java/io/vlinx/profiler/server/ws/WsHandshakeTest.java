package io.vlinx.profiler.server.ws;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class WsHandshakeTest {
    @Test void handshakeAcceptDigestMatchesRfc6455OfficialExample() {
        // https://www.rfc-editor.org/rfc/rfc6455#section-1.3
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
                WsHandshake.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="));
        String response = new String(WsHandshake.response("dGhlIHNhbXBsZSBub25jZQ=="),
                StandardCharsets.US_ASCII);
        assertTrue(response.startsWith("HTTP/1.1 101 Switching Protocols\r\n"));
        assertTrue(response.endsWith("\r\n\r\n"));
        assertTrue(response.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n"));
    }
}
