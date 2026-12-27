package io.vlinx.profiler.server.http;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Dispatches HTTP requests by URL path templates.
 *
 * <p>Templates take the form {@code /api/sessions/{id}/heap/objects/{oid}/refs/out}, where
 * brace-enclosed segments capture path variables accessible via {@link HttpRequest#pathParam(String)}.
 *
 * <p>Routes are matched linearly in registration order: with only a few dozen endpoints, a linear
 * scan of string comparisons is simpler than a radix trie and avoids implicit specificity rules -
 * the first matching route wins.
 *
 * <p>Paths are split on {@code /} and compared segment-by-segment without regular expressions,
 * avoiding regex overhead and accidental unescaped metacharacter bugs.
 */
public final class Router {

    /** Route handler. Throw {@link HttpException} for client/domain errors; other exceptions map to HTTP 500. */
    public interface Handler {
        HttpResponse handle(HttpRequest request) throws Exception;
    }

    private record Route(String method, String[] segments, Handler handler) {
    }

    private final List<Route> routes = new ArrayList<>();

    public Router get(String pattern, Handler handler) {
        return add("GET", pattern, handler);
    }

    public Router post(String pattern, Handler handler) {
        return add("POST", pattern, handler);
    }

    public Router delete(String pattern, Handler handler) {
        return add("DELETE", pattern, handler);
    }

    public Router add(String method, String pattern, Handler handler) {
        routes.add(new Route(method, split(pattern), handler));
        return this;
    }

    /**
     * Finds the matching handler and populates path parameters on the request, or returns
     * {@code null} if no route matches the path.
     *
     * <p>Throws HTTP 405 when the path matches a registered route but the HTTP method does not,
     * allowing callers to distinguish wrong URLs from wrong HTTP methods.
     */
    public Handler match(HttpRequest request) {
        String[] parts = split(request.path());
        boolean pathMatched = false;
        for (Route route : routes) {
            Map<String, String> params = matchSegments(route.segments(), parts);
            if (params == null) {
                continue;
            }
            pathMatched = true;
            if (!route.method().equals(request.method())) {
                continue;
            }
            request.pathParams(params);
            return route.handler();
        }
        if (pathMatched) {
            throw new HttpException(405, "Method " + request.method() + " is not allowed for this path");
        }
        return null;
    }

    /** Returns captured path variables if segment count and all segments match, or {@code null} otherwise. */
    static Map<String, String> matchSegments(String[] pattern, String[] parts) {
        if (pattern.length != parts.length) {
            return null;
        }
        Map<String, String> params = null;
        for (int i = 0; i < pattern.length; i++) {
            String p = pattern[i];
            if (p.length() > 2 && p.charAt(0) == '{' && p.charAt(p.length() - 1) == '}') {
                if (parts[i].isEmpty()) {
                    return null;
                }
                if (params == null) {
                    params = new LinkedHashMap<>(4);
                }
                params.put(p.substring(1, p.length() - 1), parts[i]);
            } else if (!p.equals(parts[i])) {
                return null;
            }
        }
        return params == null ? Map.of() : params;
    }

    /** Splits a path on {@code /}, ignoring leading and trailing slashes. {@code "/"} yields an empty array. */
    static String[] split(String path) {
        int from = 0;
        int to = path.length();
        while (from < to && path.charAt(from) == '/') {
            from++;
        }
        while (to > from && path.charAt(to - 1) == '/') {
            to--;
        }
        if (from >= to) {
            return new String[0];
        }
        List<String> out = new ArrayList<>(8);
        int start = from;
        for (int i = from; i < to; i++) {
            if (path.charAt(i) == '/') {
                out.add(path.substring(start, i));
                start = i + 1;
            }
        }
        out.add(path.substring(start, to));
        return out.toArray(new String[0]);
    }
}
