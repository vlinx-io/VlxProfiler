package io.vlinx.profiler.server.http;

import io.vlinx.profiler.protocol.WireFormat;
import io.vlinx.profiler.server.json.JsonWriter;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An outgoing HTTP response buffered in memory before transmission. Buffering the full body yields
 * an exact {@code Content-Length} and lets the server replace the response cleanly with an error
 * payload if serialization fails midway.
 */
public final class HttpResponse {

    private final int status;
    private final byte[] body;
    private final Map<String, String> headers = new LinkedHashMap<>();

    public HttpResponse(int status, String contentType, byte[] body) {
        this.status = status;
        this.body = body == null ? new byte[0] : body;
        headers.put("Content-Type", contentType);
    }

    public HttpResponse header(String name, String value) {
        headers.put(name, value);
        return this;
    }

    public int status() {
        return status;
    }

    public byte[] body() {
        return body;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public static HttpResponse json(JsonWriter writer) {
        return json(200, writer.toByteArray());
    }

    public static HttpResponse json(int status, byte[] body) {
        return new HttpResponse(status, "application/json; charset=utf-8", body);
    }

    /**
     * Builds a binary wire response for Call Tree and Flame Graph endpoints (see
     * {@code docs/wire-format.md}).
     *
     * <p>The wire version is included in both the binary payload header and an HTTP response header
     * so packet captures and {@code curl -i} output show the version at a glance.
     */
    public static HttpResponse wire(byte[] body) {
        return new HttpResponse(200, WireFormat.CONTENT_TYPE, body)
                .header(WireFormat.VERSION_HEADER,
                        WireFormat.VERSION_MAJOR + "." + WireFormat.VERSION_MINOR);
    }

    public static HttpResponse text(int status, String body) {
        return new HttpResponse(status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    /** Builds a standard JSON error response of the form {@code {"error":"..."}}. */
    public static HttpResponse error(int status, String message) {
        JsonWriter w = new JsonWriter(256);
        w.beginObject().field("error", message == null ? "Unknown error" : message).endObject();
        return json(status, w.toByteArray());
    }

    public static String reasonPhrase(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 204 -> "No Content";
            case 304 -> "Not Modified";
            case 400 -> "Bad Request";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 409 -> "Conflict";
            case 413 -> "Payload Too Large";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            default -> "Status " + status;
        };
    }
}
