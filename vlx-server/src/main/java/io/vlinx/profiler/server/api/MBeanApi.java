package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.WireProtocol;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.live.LiveSession;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;

import java.util.Map;

/**
 * MBean browser REST endpoints.
 *
 * <p><b>Available only on live sessions.</b> Offline snapshots capture historical profiling data,
 * whereas MBeans reflect the live state of a running JVM process. Offline sessions always receive
 * HTTP 409 on these endpoints, and the UI hides the MBeans entry for offline snapshots.
 *
 * <p>Requests are forwarded to the agent, which queries the target JVM's {@code MBeanServer} and
 * returns a JSON payload. The server passes the agent's JSON response through verbatim rather than
 * parsing and re-serializing it, avoiding schema drift between agent and server.
 *
 * <h2>Write Operations</h2>
 *
 * <p>Modifying attributes and invoking operations mutate the target process and are guarded at
 * three layers: explicit confirmation in the UI, {@code POST}-only HTTP routes (preventing prefetch
 * or caching side effects), and an agent-side read-only flag ({@code mbeanreadonly=true}).
 */
public final class MBeanApi {

    /** Maximum wait time for a single MBean reply; target processes or attribute getters may be slow. */
    private static final long TIMEOUT_MILLIS = 10_000;
    /** Listing all MBeans traverses the entire MBeanServer and gets a longer timeout. */
    private static final long LIST_TIMEOUT_MILLIS = 20_000;

    private final SessionManager sessions;

    public MBeanApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/mbeans", this::list);
        router.get("/api/sessions/{id}/mbeans/info", this::info);
        router.post("/api/sessions/{id}/mbeans/write", this::write);
        router.post("/api/sessions/{id}/mbeans/invoke", this::invoke);
        router.post("/api/sessions/{id}/mbeans/subscribe", this::subscribe);
        router.post("/api/sessions/{id}/mbeans/unsubscribe", this::unsubscribe);
        router.get("/api/sessions/{id}/mbeans/notifications", this::notifications);
    }

    private HttpResponse list(HttpRequest request) {
        LiveSession live = requireLive(request.pathParam("id"));
        return passthrough(live, WireProtocol.CMD_MBEAN_LIST,
                "{\"op\":\"list\"}", LIST_TIMEOUT_MILLIS);
    }

    private HttpResponse info(HttpRequest request) {
        LiveSession live = requireLive(request.pathParam("id"));
        String name = request.query("name");
        if (name == null || name.isBlank()) {
            return HttpResponse.error(400, "Missing required MBean 'name' parameter");
        }
        return passthrough(live, WireProtocol.CMD_MBEAN_INFO,
                "{\"op\":\"info\",\"name\":\"" + escape(name) + "\"}", TIMEOUT_MILLIS);
    }

    private HttpResponse write(HttpRequest request) {
        LiveSession live = requireLive(request.pathParam("id"));
        Map<String, Object> body = JsonParser.parseObject(request.bodyText());
        String name = JsonParser.string(body, "name");
        String attr = JsonParser.string(body, "attr");
        String value = JsonParser.string(body, "value");
        if (name == null || attr == null) {
            return HttpResponse.error(400, "Missing required MBean 'name' or 'attr' field");
        }
        return passthrough(live, WireProtocol.CMD_MBEAN_WRITE,
                "{\"op\":\"write\",\"name\":\"" + escape(name)
                        + "\",\"attr\":\"" + escape(attr)
                        + "\",\"value\":\"" + escape(value == null ? "" : value) + "\"}",
                TIMEOUT_MILLIS);
    }

    private HttpResponse invoke(HttpRequest request) {
        LiveSession live = requireLive(request.pathParam("id"));
        Map<String, Object> body = JsonParser.parseObject(request.bodyText());
        String name = JsonParser.string(body, "name");
        String operation = JsonParser.string(body, "operation");
        if (name == null || operation == null) {
            return HttpResponse.error(400, "Missing required MBean 'name' or 'operation' field");
        }
        // Pass operation arguments through verbatim, escaping each user-supplied value before
        // embedding it into the JSON command payload sent to the agent.
        StringBuilder args = new StringBuilder("[");
        Object raw = body.get("args");
        if (raw instanceof java.util.List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    args.append(',');
                }
                args.append('"').append(escape(String.valueOf(list.get(i)))).append('"');
            }
        }
        args.append(']');

        return passthrough(live, WireProtocol.CMD_MBEAN_INVOKE,
                "{\"op\":\"invoke\",\"name\":\"" + escape(name)
                        + "\",\"op2\":\"" + escape(operation)
                        + "\",\"args\":" + args + "}",
                TIMEOUT_MILLIS);
    }

    private HttpResponse subscribe(HttpRequest request) {
        return subscription(request, WireProtocol.CMD_MBEAN_SUBSCRIBE, "subscribe");
    }

    private HttpResponse unsubscribe(HttpRequest request) {
        return subscription(request, WireProtocol.CMD_MBEAN_UNSUBSCRIBE, "unsubscribe");
    }

    private HttpResponse subscription(HttpRequest request, int cmd, String op) {
        LiveSession live = requireLive(request.pathParam("id"));
        Map<String, Object> body = JsonParser.parseObject(request.bodyText());
        String name = JsonParser.string(body, "name");
        if (name == null || name.isBlank()) {
            return HttpResponse.error(400, "Missing required MBean 'name' field");
        }
        return passthrough(live, cmd,
                "{\"op\":\"" + op + "\",\"name\":\"" + escape(name) + "\"}",
                TIMEOUT_MILLIS);
    }

    /**
     * Drains queued MBean notifications from the agent in a single call.
     *
     * <p>Draining clears the agent-side queue so notifications are not delivered twice. Callers
     * <b>must not automatically retry</b> failed requests, or drained notifications could be lost;
     * polling clients should wait for the next scheduled poll interval instead.
     */
    private HttpResponse notifications(HttpRequest request) {
        LiveSession live = requireLive(request.pathParam("id"));
        return passthrough(live, WireProtocol.CMD_MBEAN_NOTIFICATIONS,
                "{\"op\":\"notifications\"}", TIMEOUT_MILLIS);
    }

    /**
     * Forwards the command payload to the agent and returns its JSON reply verbatim.
     *
     * <p>Avoids parsing and re-serializing on the server because the JSON schema is owned by
     * {@code MBeanBridge} in the agent.
     */
    private HttpResponse passthrough(LiveSession live, int cmd, String payload, long timeout) {
        String reply = live.sendCommandAwait(cmd, payload, timeout);
        if (reply == null || reply.isBlank()) {
            return HttpResponse.error(502, "Agent returned an empty response");
        }
        return HttpResponse.json(200, reply.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private LiveSession requireLive(String id) {
        Session session = sessions.require(id);
        if (!(session instanceof LiveSession live)) {
            throw new HttpException(409,
                    "Session " + id + " is an offline snapshot. MBeans represent the live state of a running process "
                            + "and are not available in snapshots.");
        }
        return live;
    }

    /** Escapes backslashes and double quotes for embedding ObjectName or argument strings in JSON. */
    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
