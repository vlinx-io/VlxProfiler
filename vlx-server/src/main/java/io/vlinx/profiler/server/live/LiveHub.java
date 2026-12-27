package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.FrameCodec;
import io.vlinx.profiler.protocol.LiveFrames;
import io.vlinx.profiler.protocol.WireProtocol;
import io.vlinx.profiler.server.Log;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.server.ws.WsConnection;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Bridges the agent TCP channel and browser WebSocket watchers for live sessions.
 *
 * <p>Two directions:
 *
 * <ul>
 *   <li><b>Upstream</b>: forwards telemetry points, agent log lines, and asynchronous command
 *       replies as JSON to browsers watching the session. High-volume streams such as CPU and
 *       allocation samples are queried as aggregated views via snapshot materialization instead.</li>
 *   <li><b>Downstream</b>: translates control commands from browser watchers into
 *       {@code FRAME_COMMAND} frames sent to the agent.</li>
 * </ul>
 *
 * <p>Multiple browser tabs may watch the same session concurrently; a send failure on one socket
 * (typically a closed tab) does not affect other watchers.
 */
public final class LiveHub implements AgentListener.Listener {

    private final SessionManager sessions;
    /** Session ID -> active WebSocket watchers for that session. */
    private final Map<String, List<WsConnection>> watchers = new ConcurrentHashMap<>();

    public LiveHub(SessionManager sessions) {
        this.sessions = sessions;
    }

    // ---------------- Browser side ----------------

    public void attach(WsConnection connection) {
        watchers.computeIfAbsent(connection.sessionId(), k -> new CopyOnWriteArrayList<>())
                .add(connection);
        Session session = sessions.find(connection.sessionId());
        if (session == null) {
            connection.sendText(error("Session not found: " + connection.sessionId()));
            return;
        }
        if (!(session instanceof LiveSession live)) {
            // Offline snapshots have no live stream; notify the UI explicitly so it can hide live controls.
            connection.sendText(new JsonWriter(128).beginObject()
                    .field("type", "kind")
                    .field("kind", session.kind())
                    .field("text", "This is an offline snapshot; it has no live stream and does not accept control commands.")
                    .endObject().toString());
            return;
        }
        // Push initial live state on connect so the UI does not need a separate round-trip.
        connection.sendText(stateJson(live));
    }

    public void detach(WsConnection connection) {
        List<WsConnection> list = watchers.get(connection.sessionId());
        if (list != null) {
            list.remove(connection);
            if (list.isEmpty()) {
                watchers.remove(connection.sessionId());
            }
        }
    }

    /**
     * Handles a text frame sent by a browser watcher.
     *
     * <p>Only {@code {"type":"command","cmd":"..."}} messages are accepted; anything else returns
     * an explicit error frame rather than failing silently.
     */
    public void onText(WsConnection connection, String text) {
        Map<String, Object> message;
        try {
            message = JsonParser.parseObject(text);
        } catch (RuntimeException e) {
            connection.sendText(error("Invalid JSON message: " + e.getMessage()));
            return;
        }
        String type = JsonParser.string(message, "type");
        if (!"command".equals(type)) {
            connection.sendText(error("Expected type=command, got " + type));
            return;
        }

        Session session = sessions.find(connection.sessionId());
        if (!(session instanceof LiveSession live)) {
            connection.sendText(error("Snapshot sessions do not support control commands."));
            return;
        }

        String name = JsonParser.string(message, "cmd");
        String arg = JsonParser.string(message, "arg");
        try {
            int cmd = LiveSession.requireCommandCode(name);
            long id = live.sendCommand(cmd, arg == null ? "" : arg);
            connection.sendText(new JsonWriter(128).beginObject()
                    .field("type", "commandSent")
                    .field("id", id)
                    .field("cmd", name)
                    .endObject().toString());
        } catch (HttpException e) {
            // Surface actionable server validation details (e.g. missing alloc=true startup option) to the UI.
            connection.sendText(error(e.getMessage()));
        }
    }

    // ---------------- Agent side ----------------

    @Override
    public void onConnected(LiveSession session) {
        broadcast(session.id(), stateJson(session));
    }

    @Override
    public void onDisconnected(LiveSession session, String reason) {
        broadcast(session.id(), new JsonWriter(256).beginObject()
                .field("type", "disconnected")
                .field("reason", reason)
                .field("text", "Agent disconnected. Collected data can still be queried and saved as a snapshot.")
                .endObject().toString());
    }

    @Override
    public void onFrame(LiveSession session, FrameCodec.Frame frame) {
        // Process command replies before checking for WebSocket watchers: synchronous HTTP endpoints
        // such as the MBeans browser await replies even when no WebSocket tab is open.
        if (frame.type() == WireProtocol.FRAME_COMMAND_REPLY) {
            LiveFrames.CommandReply reply = LiveFrames.CommandReply.decode(frame.payload());
            // Deliver to the synchronous waiter if one exists; otherwise broadcast to browser watchers.
            if (!session.completeReply(reply.id, reply.text)) {
                broadcast(session.id(), replyJson(reply));
            }
            return;
        }

        List<WsConnection> list = watchers.get(session.id());
        if (list == null || list.isEmpty()) {
            return;     // Skip JSON serialization when no browser watchers are attached.
        }
        switch (frame.type()) {
            case WireProtocol.FRAME_TELEMETRY:
                broadcast(session.id(), telemetryJson(frame));
                break;
            case WireProtocol.FRAME_LOG:
                broadcast(session.id(), logJson(frame));
                break;
            case WireProtocol.FRAME_HEARTBEAT:
                broadcast(session.id(), heartbeatJson(session, frame));
                break;
            default:
                // High-volume sample frames are inspected via materialized snapshot views.
                break;
        }
    }

    private static String telemetryJson(FrameCodec.Frame frame) {
        JsonWriter w = new JsonWriter(1 << 12);
        w.beginObject().field("type", "telemetry").name("points").beginArray();
        for (LiveFrames.TelemetryPoint p : LiveFrames.decodeTelemetry(frame.payload())) {
            // Encode each point as a compact [channel, timeNanos, value] 3-tuple to save bandwidth.
            w.beginArray().value(p.channel).value(p.timeNanos).value(p.value).endArray();
        }
        return w.endArray().endObject().toString();
    }

    private static String logJson(FrameCodec.Frame frame) {
        LiveFrames.LogLine line = LiveFrames.LogLine.decode(frame.payload());
        return new JsonWriter(256).beginObject()
                .field("type", "log")
                .field("level", line.levelName())
                .field("timeNanos", line.timeNanos)
                .field("text", line.text)
                .endObject().toString();
    }

    private static String replyJson(LiveFrames.CommandReply reply) {
        return new JsonWriter(256).beginObject()
                .field("type", "commandReply")
                .field("id", reply.id)
                .field("ok", reply.ok)
                .field("text", reply.text)
                .endObject().toString();
    }

    private static String heartbeatJson(LiveSession session, FrameCodec.Frame frame) {
        LiveFrames.Heartbeat hb = LiveFrames.Heartbeat.decode(frame.payload());
        return new JsonWriter(256).beginObject()
                .field("type", "stats")
                .field("timeNanos", hb.timeNanos)
                .field("cpuSamples", hb.cpuSamplesTotal)
                .field("allocSamples", hb.allocSamplesTotal)
                // Report agent-side and server-side drop counters separately because they have
                // distinct causes and remedies (agent send buffer vs. server ring buffer).
                .field("agentDropped", session.data().agentDropped())
                .field("serverDropped", session.data().serverDropped())
                .field("agentBufferPermyriad", hb.bufferFillPermyriad)
                .field("serverBufferPermyriad", session.data().peakFillPermyriad())
                .endObject().toString();
    }

    /** Serializes current live session status and control command availability for the UI. */
    public static String stateJson(LiveSession session) {
        JsonWriter w = new JsonWriter(1 << 11);
        w.beginObject()
                .field("type", "state")
                .field("kind", "live")
                .field("connected", session.isConnected())
                .field("durationNanos", session.data().durationNanos())
                .field("agentDropped", session.data().agentDropped())
                .field("serverDropped", session.data().serverDropped())
                .field("serverBufferPermyriad", session.data().peakFillPermyriad())
                .field("hasHeap", session.hasHeap())
                .field("receivingHeap", session.isReceivingHeap())
                .field("heapProgressPermyriad", session.heapProgressPermyriad());
        if (!session.isConnected()) {
            w.field("disconnectReason", session.disconnectReason());
        }
        w.name("commands").beginArray();
        for (String[] row : session.commandAvailability()) {
            w.beginObject()
                    .field("cmd", row[0])
                    .field("enabled", "true".equals(row[1]))
                    // Include an explanation whenever a control button is disabled.
                    .field("why", row[2])
                    .endObject();
        }
        w.endArray().endObject();
        return w.toString();
    }

    private void broadcast(String sessionId, String message) {
        List<WsConnection> list = watchers.get(sessionId);
        if (list == null) {
            return;
        }
        for (WsConnection connection : list) {
            try {
                if (connection.isOpen()) {
                    connection.sendText(message);
                }
            } catch (RuntimeException e) {
                // One broken watcher connection (typically a closed tab) must not disrupt others.
                Log.debug("Failed to push message to {}: {}", connection.id(), e.toString());
            }
        }
    }

    private static String error(String text) {
        return new JsonWriter(256).beginObject()
                .field("type", "error")
                .field("text", text)
                .endObject().toString();
    }
}
