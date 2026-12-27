package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.WireFormat;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;

/**
 * Content format negotiation between JSON and binary wire format for an HTTP request.
 *
 * <p><b>JSON is always the default.</b> Clients that do not opt into binary receive the exact same
 * JSON response as before, preserving compatibility with existing UI code, CLI commands, and unit
 * tests. Binary format is strictly opt-in.
 *
 * <p>Clients can request the format in two ways:
 *
 * <ul>
 *   <li>Query parameter {@code format=binary} ({@code wire} is an alias), or {@code format=json};</li>
 *   <li>Request header {@code Accept: application/vnd.vlinx.vlxwire}.</li>
 * </ul>
 *
 * <p>When both are present, the query parameter wins. Giving URL parameters higher precedence keeps
 * shared URLs self-contained since request headers cannot be shared via the address bar.
 */
final class WireNegotiation {

    private WireNegotiation() {
    }

    static boolean wantsWire(HttpRequest request) {
        String format = request.query("format");
        if (format != null && !format.isEmpty()) {
            switch (format) {
                case "binary":
                case "wire":
                    return true;
                case "json":
                    return false;
                default:
                    // Do not silently fall back to the default on a typo: returning JSON for
                    // format=binry would make callers suspect binary serialization is broken.
                    throw HttpException.badRequest("format must be json, binary, or wire, got: " + format);
            }
        }
        String accept = request.header("accept");
        return accept != null && accept.contains(WireFormat.CONTENT_TYPE);
    }
}
