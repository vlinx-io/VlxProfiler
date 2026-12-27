package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.LiveFrames;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.live.LiveSession;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Map;

/**
 * REST endpoints exclusive to a {@link LiveSession}.
 *
 * <h2>Why Control Commands Are Available over Both WebSocket and HTTP</h2>
 *
 * <p>The browser UI sends control commands over its existing WebSocket connection and receives
 * asynchronous command acknowledgments on the same stream without opening extra connections.
 *
 * <p>CLI and MCP clients, however, follow a one-shot request/response workflow where maintaining
 * a persistent WebSocket connection would be unnecessary overhead. Exposing the same commands over
 * HTTP lets both channels invoke the exact same {@link LiveSession#sendCommand} entry point.
 */
public final class LiveApi {

    private final SessionManager sessions;

    public LiveApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/live", this::state);
        router.post("/api/sessions/{id}/live/command", this::command);
        router.post("/api/sessions/{id}/live/save", this::save);
    }

    /** Returns the current live session status and command availability. */
    private HttpResponse state(HttpRequest request) {
        LiveSession live = requireLive(request.pathParam("id"));
        JsonWriter w = new JsonWriter(1 << 11);
        w.beginObject()
                .field("id", live.id())
                .field("connected", live.isConnected())
                .field("durationNanos", live.data().durationNanos())
                .field("agentDropped", live.data().agentDropped())
                .field("serverDropped", live.data().serverDropped())
                .field("serverBufferPermyriad", live.data().peakFillPermyriad())
                .field("hasHeap", live.hasHeap())
                .field("receivingHeap", live.isReceivingHeap())
                .field("heapProgressPermyriad", live.heapProgressPermyriad());
        for(int section=27;section<=29;section++)w.field("cpuRecordingSection"+section+"InvalidFrames",Long.toString(live.data().cpuRecordingInvalidFrames(section)));
        if (!live.isConnected()) {
            w.field("disconnectedAt", live.disconnectedAtMillis());
            w.field("disconnectReason", live.disconnectReason());
        }
        w.name("commands").beginArray();
        for (String[] row : live.commandAvailability()) {
            w.beginObject()
                    .field("cmd", row[0])
                    .field("enabled", "true".equals(row[1]))
                    .field("why", row[2])
                    .endObject();
        }
        w.endArray().endObject();
        return HttpResponse.json(w);
    }

    /** Sends a control command to the attached agent. */
    private HttpResponse command(HttpRequest request) {
        LiveSession live = requireLive(request.pathParam("id"));
        Map<String, Object> body = JsonParser.parseObject(request.bodyText());
        String name = JsonParser.string(body, "cmd");
        if (name == null || name.isBlank()) {
            return HttpResponse.error(400, "Missing required 'cmd' field. See GET /api/sessions/{id}/live for available commands.");
        }
        String arg = JsonParser.string(body, "arg");
        int cmd = LiveSession.requireCommandCode(name);
        long id = live.sendCommand(cmd, arg == null ? "" : arg);
        return HttpResponse.json(new JsonWriter(128).beginObject()
                .field("id", id)
                .field("cmd", LiveFrames.commandName(cmd))
                // Command acknowledgments arrive asynchronously over WebSocket; this response only confirms dispatch.
                .field("sent", true)
                .endObject());
    }

    /**
     * Saves the buffered data currently held by the server for this live session as a snapshot file.
     *
     * <p>This differs from the {@code saveSnapshot} agent control command: {@code saveSnapshot} asks
     * the <b>agent</b> to write a full snapshot on the target machine, whereas this endpoint writes
     * the data received by the <b>server</b> so far - matching what is currently visible in the UI.
     */
    private HttpResponse save(HttpRequest request) {
        LiveSession live = requireLive(request.pathParam("id"));
        Map<String, Object> body = JsonParser.parseObject(request.bodyText());
        String rawPath = JsonParser.string(body, "path");
        if (rawPath == null || rawPath.isBlank()) {
            return HttpResponse.error(400, "Missing required 'path' field");
        }
        Path target;
        try {
            target = Path.of(rawPath.trim()).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return HttpResponse.error(400, "Invalid file path: " + rawPath);
        }
        Path saved;
        try {
            saved = live.saveSnapshot(target);
        } catch (IOException e) {
            return HttpResponse.error(500, "Failed to write snapshot: " + e.getMessage());
        }

        JsonWriter w = new JsonWriter(512);
        w.beginObject().field("path", saved.toString());
        // Open the saved snapshot immediately unless open=false was requested.
        boolean open = !"false".equals(JsonParser.string(body, "open"));
        if (open) {
            Session offline = sessions.open(saved.toString());
            w.field("sessionId", offline.id());
        }
        // Report dropped event counts so callers know whether the server-side snapshot is partial.
        w.field("agentDropped", live.data().agentDropped());
        w.field("serverDropped", live.data().serverDropped());
        w.endObject();
        return HttpResponse.json(w);
    }

    private LiveSession requireLive(String id) {
        Session session = sessions.require(id);
        if (!(session instanceof LiveSession live)) {
            throw new HttpException(409, "Session " + id + " is an offline snapshot without a live agent channel");
        }
        return live;
    }
}
