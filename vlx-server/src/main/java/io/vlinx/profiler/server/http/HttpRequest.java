package io.vlinx.profiler.server.http;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * A parsed HTTP/1.1 request.
 *
 * <p>Header names are normalized to lowercase on insertion for case-insensitive lookup. When a
 * query parameter appears multiple times, only the first occurrence is kept; no endpoint in this
 * server uses multi-valued parameters.
 */
public final class HttpRequest {

    private final String method;
    private final String rawTarget;
    private final String path;
    private final Map<String, String> query;
    private final Map<String, String> headers;
    private final byte[] body;
    /** Path template variables populated by the router upon matching. */
    private Map<String, String> pathParams = Map.of();
    /**
     * Query parameter keys actually read while handling this request.
     *
     * <p>Used in tests to verify that declared parameters are actually wired up. For example, if an
     * MCP tool declares {@code n} while the endpoint reads {@code limit}, the limit parameter is
     * silently ignored while still returning a plausible response. Tracking read keys at runtime
     * catches such mismatches automatically.
     */
    private final Set<String> readQueryKeys = new LinkedHashSet<>();

    public HttpRequest(String method, String rawTarget, Map<String, String> headers, byte[] body) {
        this.method = method;
        this.rawTarget = rawTarget;
        int q = rawTarget.indexOf('?');
        this.path = decode(q < 0 ? rawTarget : rawTarget.substring(0, q), false);
        this.query = q < 0 ? Map.of() : parseQuery(rawTarget.substring(q + 1));
        this.headers = headers;
        this.body = body;
    }

    public String method() {
        return method;
    }

    public String rawTarget() {
        return rawTarget;
    }

    /** Percent-decoded request path, e.g. {@code /api/sessions/s1/cpu/tree}. */
    public String path() {
        return path;
    }

    public byte[] body() {
        return body;
    }

    public String bodyText() {
        return new String(body, StandardCharsets.UTF_8);
    }

    public String header(String name) {
        return headers.get(name.toLowerCase());
    }

    public Map<String, String> headers() {
        return headers;
    }

    /**
     * Returns the full query parameter map. Accessing the entire map marks every present key as
     * read because individual key accesses can no longer be distinguished.
     */
    public Map<String, String> query() {
        readQueryKeys.addAll(query.keySet());
        return query;
    }

    public String query(String name) {
        readQueryKeys.add(name);
        return query.get(name);
    }

    public String query(String name, String defaultValue) {
        readQueryKeys.add(name);
        String v = query.get(name);
        return v == null || v.isEmpty() ? defaultValue : v;
    }

    public int queryInt(String name, int defaultValue) {
        readQueryKeys.add(name);
        String v = query.get(name);
        if (v == null || v.isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new HttpException(400, "Parameter " + name + " is not an integer: " + v);
        }
    }

    /** Parses a 64-bit integer query parameter (used for nanosecond timestamps that overflow {@code int}). */
    public long queryLong(String name, long defaultValue) {
        readQueryKeys.add(name);
        String v = query.get(name);
        if (v == null || v.isEmpty()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            throw new HttpException(400, "Parameter " + name + " is not an integer: " + v);
        }
    }

    /** Returns the query parameter names read while handling this request (see {@link #readQueryKeys}). */
    public Set<String> readQueryKeys() {
        return Set.copyOf(readQueryKeys);
    }

    void pathParams(Map<String, String> params) {
        this.pathParams = params;
    }

    public String pathParam(String name) {
        return pathParams.get(name);
    }

    public int pathParamInt(String name) {
        String v = pathParams.get(name);
        try {
            return Integer.parseInt(v);
        } catch (RuntimeException e) {
            throw new HttpException(400, "Path parameter " + name + " is not an integer: " + v);
        }
    }

    /** Returns {@code true} if this request is a WebSocket upgrade handshake. */
    public boolean isWebSocketUpgrade() {
        String upgrade = header("upgrade");
        String connection = header("connection");
        return upgrade != null && upgrade.equalsIgnoreCase("websocket")
                && connection != null && connection.toLowerCase().contains("upgrade");
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String part : raw.split("&")) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            String key = decode(eq < 0 ? part : part.substring(0, eq), true);
            String value = eq < 0 ? "" : decode(part.substring(eq + 1), true);
            map.putIfAbsent(key, value);
        }
        return map;
    }

    /**
     * Percent-decodes a URL component.
     *
     * <p>Avoids {@link java.net.URLDecoder} because it unconditionally converts valid {@code +}
     * characters in URL path segments into spaces, conflating path encoding with form encoding.
     * Query strings pass {@code plusAsSpace = true}; request paths decode percent sequences only.
     */
    static String decode(String s, boolean plusAsSpace) {
        if (s.indexOf('%') < 0 && (!plusAsSpace || s.indexOf('+') < 0)) {
            return s;
        }
        byte[] out = new byte[s.length()];
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out[n++] = (byte) ((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            if (c == '+' && plusAsSpace) {
                out[n++] = ' ';
            } else {
                out[n++] = (byte) c;
            }
        }
        return new String(out, 0, n, StandardCharsets.UTF_8);
    }
}
