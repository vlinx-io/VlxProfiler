package io.vlinx.profiler.server.ws;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/**
 * WebSocket frame parser and encoder (RFC 6455 Section 5).
 *
 * <p>Frame headers are variable-length: the first byte carries the FIN flag and opcode, and the
 * second byte carries the MASK flag and base payload length. Payloads shorter than 126 bytes fit
 * directly in the 7-bit length field; 126 indicates an unsigned 16-bit extended length, and 127
 * indicates a 64-bit extended length, keeping common small frames down to a 2-byte header.
 *
 * <p>Masking is asymmetric: client-to-server frames <b>must</b> XOR payloads with a 4-byte
 * masking key, whereas server-to-client frames <b>must not</b> be masked. Masking provides no
 * confidentiality (the key travels in cleartext inside the frame header); it prevents malicious
 * browser scripts from crafting predictable plaintext byte sequences to poison legacy HTTP
 * intermediary caches.
 */
public final class WsFrame {

    public static final int OP_CONTINUATION = 0x0;
    public static final int OP_TEXT = 0x1;
    public static final int OP_BINARY = 0x2;
    public static final int OP_CLOSE = 0x8;
    public static final int OP_PING = 0x9;
    public static final int OP_PONG = 0xA;

    /** Maximum single-frame payload size (16 MB). Control messages are tens of bytes; this cap guards against oversized length fields. */
    public static final int MAX_PAYLOAD = 16 * 1024 * 1024;

    private final boolean fin;
    private final int opcode;
    private final byte[] payload;

    public WsFrame(boolean fin, int opcode, byte[] payload) {
        this.fin = fin;
        this.opcode = opcode;
        this.payload = payload;
    }

    public boolean fin() {
        return fin;
    }

    public int opcode() {
        return opcode;
    }

    public byte[] payload() {
        return payload;
    }

    public boolean isControl() {
        return (opcode & 0x8) != 0;
    }

    /** Reads a single WebSocket frame, returning {@code null} on clean stream EOF. */
    public static WsFrame read(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) {
            return null;
        }
        int b1 = readByte(in);
        boolean fin = (b0 & 0x80) != 0;
        if ((b0 & 0x70) != 0) {
            throw new IOException("Non-zero WebSocket RSV bits with no negotiated extensions");
        }
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long length = b1 & 0x7F;
        if (length == 126) {
            length = (readByte(in) << 8) | readByte(in);
        } else if (length == 127) {
            length = 0;
            for (int i = 0; i < 8; i++) {
                length = (length << 8) | readByte(in);
            }
        }
        if (length < 0 || length > MAX_PAYLOAD) {
            throw new IOException("WebSocket frame too large: " + length + " bytes");
        }
        if ((opcode & 0x8) != 0) {
            // RFC 6455 forbids fragmented control frames and limits control frame payloads to 125 bytes.
            if (!fin) {
                throw new IOException("Control frames must not be fragmented");
            }
            if (length > 125) {
                throw new IOException("Control frame payload exceeds 125 bytes: " + length);
            }
        }
        byte[] mask = null;
        if (masked) {
            mask = new byte[4];
            readFully(in, mask);
        }
        byte[] payload = new byte[(int) length];
        readFully(in, payload);
        if (mask != null) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i & 3];
            }
        }
        return new WsFrame(fin, opcode, payload);
    }

    /** Encodes an unmasked frame for server-to-client transmission. */
    public static byte[] encode(boolean fin, int opcode, byte[] payload) {
        return encode(fin, opcode, payload, null);
    }

    /**
     * Encodes a WebSocket frame, applying masking when {@code maskKey} is non-null (client-to-server).
     *
     * @param maskKey 4-byte masking key, or {@code null} for an unmasked frame
     */
    public static byte[] encode(boolean fin, int opcode, byte[] payload, byte[] maskKey) {
        if (payload == null) {
            payload = new byte[0];
        }
        if (maskKey != null && maskKey.length != 4) {
            throw new IllegalArgumentException("Masking key must be 4 bytes");
        }
        int len = payload.length;
        int headerSize = 2 + (len < 126 ? 0 : len <= 0xFFFF ? 2 : 8) + (maskKey == null ? 0 : 4);
        byte[] frame = new byte[headerSize + len];
        int p = 0;
        frame[p++] = (byte) ((fin ? 0x80 : 0) | (opcode & 0x0F));
        int maskBit = maskKey == null ? 0 : 0x80;
        if (len < 126) {
            frame[p++] = (byte) (maskBit | len);
        } else if (len <= 0xFFFF) {
            frame[p++] = (byte) (maskBit | 126);
            frame[p++] = (byte) (len >>> 8);
            frame[p++] = (byte) len;
        } else {
            frame[p++] = (byte) (maskBit | 127);
            for (int i = 7; i >= 0; i--) {
                frame[p++] = (byte) (((long) len) >>> (i * 8));
            }
        }
        if (maskKey != null) {
            System.arraycopy(maskKey, 0, frame, p, 4);
            p += 4;
            for (int i = 0; i < len; i++) {
                frame[p + i] = (byte) (payload[i] ^ maskKey[i & 3]);
            }
        } else {
            System.arraycopy(payload, 0, frame, p, len);
        }
        return frame;
    }

    /** Builds a CLOSE frame payload consisting of a 2-byte status code followed by an optional UTF-8 reason (truncated to 123 bytes). */
    public static byte[] closePayload(int code, String reason) {
        byte[] text = reason == null ? new byte[0]
                : reason.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (text.length > 123) {
            text = java.util.Arrays.copyOf(text, 123);
        }
        byte[] payload = new byte[2 + text.length];
        payload[0] = (byte) (code >>> 8);
        payload[1] = (byte) code;
        System.arraycopy(text, 0, payload, 2, text.length);
        return payload;
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new EOFException("Unexpected EOF while reading WebSocket frame header");
        }
        return b;
    }

    private static void readFully(InputStream in, byte[] out) throws IOException {
        int off = 0;
        while (off < out.length) {
            int n = in.read(out, off, out.length - off);
            if (n < 0) {
                throw new EOFException("Unexpected EOF while reading WebSocket frame payload (" + (out.length - off) + " bytes remaining)");
            }
            off += n;
        }
    }
}
