package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.LiveFrames;
import io.vlinx.profiler.protocol.WireProtocol;
import io.vlinx.profiler.server.Log;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.snapshot.SnapshotReader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A live profiling session connected to an attached agent.
 *
 * <h2>Running existing offline views on live streams</h2>
 *
 * <p>Incoming frames accumulate in {@link LiveAccumulator} ring buffers. When a view is queried,
 * accumulated buffers are materialized into a temporary snapshot file and opened with
 * {@code SnapshotReader}, allowing Call Tree, Hot Spots, Telemetries, and all other views to run
 * unchanged against live data.
 *
 * <p>Materialization is throttled: <b>a new temporary snapshot is written only when data is dirty
 * and at least {@link #MIN_REFRESH_MILLIS} has elapsed since the previous refresh.</b> Burst UI
 * requests share the same materialized file, while sub-second telemetry updates stream directly
 * over WebSocket.
 *
 * <h2>Disconnect semantics</h2>
 *
 * <p>The session <b>remains open</b> when the agent disconnects. Collected data stays queryable
 * and can still be saved to a permanent snapshot file, preserving data captured right up to a
 * target JVM exit or crash.
 */
public final class LiveSession extends Session {

    /** Minimum interval in milliseconds between consecutive snapshot materializations. */
    private static final long MIN_REFRESH_MILLIS = 1_500;

    private final LiveAccumulator data = new LiveAccumulator();
    /** Temporary directory for materialized live snapshots, deleted when the session closes. */
    private final Path workDir;
    private final AtomicLong commandSequence = new AtomicLong();
    /**
     * In-flight commands awaiting a synchronous reply.
     *
     * <p>Most commands are fire-and-forget with replies broadcast to browser watchers, whereas
     * synchronous request/response endpoints such as MBeans attribute queries await their matching
     * reply here.
     */
    private final Map<Long, CompletableFuture<String>> pending = new ConcurrentHashMap<>();

    /** Outbound command channel to the agent; cleared upon disconnect. */
    private volatile CommandSink commands;
    private volatile boolean connected = true;
    private volatile long disconnectedAtMillis;
    private volatile String disconnectReason = "";

    private long lastRefreshMillis;
    private Path lastMaterialized;
    /** Monotonic counter naming materialized files so previous memory-mapped files are never overwritten in place. */
    private long materializeSequence;

    /** Sends a control command frame to the connected agent. */
    public interface CommandSink {
        void send(LiveFrames.Command command) throws IOException;
    }

    /** Disk-backed staging area for chunked heap transfers, cleaned up on session close. */
    private final LiveHeapStaging heapStaging;

    public LiveSession(String id, Path workDir, LiveFrames.Hello hello, CommandSink commands) {
        super(id, "live", null, null);
        this.workDir = workDir;
        this.commands = commands;
        this.heapStaging = new LiveHeapStaging(workDir, id);
        this.data.heapStaging(heapStaging);
        this.data.hello(hello);
    }

    /** Returns whether a heap dump transfer is currently in progress. */
    public boolean isReceivingHeap() {
        return heapStaging.isReceiving();
    }

    public int heapProgressPermyriad() {
        return heapStaging.progressPermyriad();
    }

    public boolean hasHeap() {
        return heapStaging.committed() != null;
    }

    /**
     * Returns the on-disk file backing the latest materialized snapshot.
     *
     * <p>Dominator tree caches place sidecar files next to storageFile(), whereas {@code path()}
     * on an unsaved live session is null until explicitly saved.
     */
    @Override
    public Path storageFile() {
        ensureFresh();
        synchronized (lock()) {
            return lastMaterialized != null ? lastMaterialized : super.storageFile();
        }
    }

    public LiveAccumulator data() {
        return data;
    }

    public boolean isConnected() {
        return connected;
    }

    public long disconnectedAtMillis() {
        return disconnectedAtMillis;
    }

    public String disconnectReason() {
        return disconnectReason;
    }

    /** Marks the agent connection as disconnected while keeping collected session data queryable. */
    public void markDisconnected(String reason) {
        this.connected = false;
        this.commands = null;
        this.disconnectedAtMillis = System.currentTimeMillis();
        this.disconnectReason = reason == null ? "" : reason;
        // Fail any pending synchronous command futures immediately rather than leaving callers waiting for timeout.
        for (Map.Entry<Long, CompletableFuture<String>> entry : pending.entrySet()) {
            entry.getValue().completeExceptionally(
                    new IOException("Agent disconnected while waiting for command reply: " + this.disconnectReason));
        }
        pending.clear();
        Log.info("Session {} agent disconnected: {}. Collected data remains available for querying.", id(), this.disconnectReason);
    }

    /**
     * Ensures materialized data is fresh before returning the snapshot reader.
     *
     * <p>Safe when nested inside {@code super.cached(...)} because {@code synchronized (lock())}
     * is re-entrant.
     */
    @Override
    public SnapshotReader reader() {
        ensureFresh();
        return super.reader();
    }

    /**
     * Ensures initial materialization before reading metadata, since freshly connected sessions
     * listed before any view query would otherwise have no reader installed yet.
     */
    @Override
    public io.vlinx.profiler.snapshot.SnapshotMeta meta() {
        ensureFresh();
        return super.meta();
    }

    @Override
    public <T> T cached(String key, Computation<T> computation) {
        ensureFresh();
        return super.cached(key, computation);
    }

    @Override
    public <T extends AutoCloseable> T cachedCloseable(String key, Computation<T> computation) {
        ensureFresh();
        return super.cachedCloseable(key, computation);
    }

    /**
     * Materializes a fresh snapshot if data has changed and the refresh interval has elapsed,
     * or unconditionally on first access when no reader exists yet.
     */
    private void ensureFresh() {
        synchronized (lock()) {
            if (isClosed()) {
                return;
            }
            boolean first = super.reader() == null;
            long now = System.currentTimeMillis();
            if (!first && (!data.isDirty() || now - lastRefreshMillis < MIN_REFRESH_MILLIS)) {
                return;
            }
            refresh(now);
        }
    }

    /** Forces an immediate snapshot materialization regardless of {@link #MIN_REFRESH_MILLIS}. */
    public void refreshNow() {
        synchronized (lock()) {
            if (!isClosed()) {
                refresh(System.currentTimeMillis());
            }
        }
    }

    private void refresh(long now) {
        Path file = workDir.resolve("live-" + id() + "-" + (++materializeSequence) + ".vlxsnap");
        Path previous = lastMaterialized;
        try {
            Files.createDirectories(workDir);
            long samples = data.materialize(file);
            SnapshotReader reader = SnapshotReader.open(file);
            installReader(reader);
            lastRefreshMillis = now;
            lastMaterialized = file;
            Log.debug("Session {} materialized live snapshot: {} CPU samples", id(), samples);
        } catch (IOException | RuntimeException e) {
            // Fall back to the previous materialized snapshot if available; fail only if none exists yet.
            deleteQuietly(file);
            if (super.reader() == null) {
                throw new HttpException(500, "Live session has not materialized readable data yet: "
                        + e.getMessage());
            }
            Log.error("Session " + id() + " failed to materialize live snapshot; keeping previous snapshot", e);
            return;
        }
        // Previous reader was closed by installReader, so its temporary file can be deleted safely.
        if (previous != null) {
            deleteQuietly(previous);
        }
    }

    /**
     * Saves the current accumulated live data to a persistent user-specified snapshot path.
     */
    public Path saveSnapshot(Path target) throws IOException {
        synchronized (lock()) {
            Files.createDirectories(target.toAbsolutePath().getParent());
            data.materialize(target);
            path(target);
            return target;
        }
    }

    /**
     * Sends an asynchronous control command to the agent.
     *
     * @return monotonic command ID used to correlate replies
     * @throws HttpException if disconnected or if the required recording capability was not enabled at startup
     */
    public long sendCommand(int cmd, String arg) {
        CommandSink sink = commands;
        if (sink == null || !connected) {
            throw new HttpException(409, "The agent for this session has disconnected; control commands cannot be sent. "
                    + "Collected data can still be queried and saved as a snapshot.");
        }
        if (cmd >= 24 && cmd <= 35 && data.cpuRecording(27+(cmd-24)/4) == null)
            throw new HttpException(409, "Agent does not provide this recording capability; check for a matching build and recording configuration.");
        int required = LiveFrames.requiredRecording(cmd);
        if (required != 0 && (data.enabledRecordings() & required) == 0) {
            // Agent runtime toggles only control hooks installed at startup; tell the user which startup option to add.
            throw new HttpException(409, recordingName(required) + " was not enabled when starting the agent"
                    + " and cannot be enabled at runtime. Add "
                    + recordingOption(required) + " to the startup options and re-attach the agent.");
        }
        long id = commandSequence.incrementAndGet();
        try {
            sink.send(LiveFrames.Command.of(id, cmd, arg));
        } catch (IOException e) {
            markDisconnected("Connection lost while sending command: " + e.getMessage());
            throw new HttpException(502, "Failed to send command because the connection just dropped: " + e.getMessage());
        }
        return id;
    }

    /**
     * Sends a control command and awaits its reply up to {@code timeoutMillis}.
     *
     * <p>Used by synchronous request/response views such as MBeans inspection. Always enforces a
     * bounded timeout so a target JVM paused at a safepoint or slow MBean getter cannot hang HTTP
     * worker threads indefinitely.
     *
     * @return reply payload text from the agent
     * @throws HttpException on timeout, disconnect, or unsupported command capability
     */
    public String sendCommandAwait(int cmd, String arg, long timeoutMillis) {
        if(!canRun(cmd))throw new HttpException(409,whyNot(cmd));
        CompletableFuture<String> future = new CompletableFuture<>();
        long id=commandSequence.incrementAndGet();pending.put(id,future);
        try {
            CommandSink sink = commands;
            if (sink == null || !connected) {
                throw new HttpException(409, "The agent for this session has disconnected; command cannot be sent.");
            }
            sink.send(LiveFrames.Command.of(id, cmd, arg));
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch(IOException e) {
            markDisconnected("Connection lost while sending command: " + e.getMessage());
            throw new HttpException(502,"Failed to send command because the connection just dropped: " + e.getMessage());
        } catch (TimeoutException e) {
            throw new HttpException(504, "Timed out after " + timeoutMillis
                    + " ms waiting for a reply from the target process. It may be busy or the MBean attribute getter may be slow.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HttpException(500, "Interrupted while waiting for command reply.");
        } catch (java.util.concurrent.ExecutionException e) {
            throw new HttpException(502, "Failed to receive command reply: " + e.getMessage());
        } finally {
            pending.remove(id);
        }
    }

    /**
     * Completes a pending synchronous command future if one is waiting for {@code id}.
     *
     * @return true if a synchronous caller was awaiting this reply; false if it should be broadcast to WebSocket watchers
     */
    public boolean completeReply(long id, String text) {
        CompletableFuture<String> future = pending.remove(id);
        if (future == null) {
            return false;
        }
        future.complete(text);
        return true;
    }

    /** Returns whether {@code cmd} can currently be executed in this session. */
    public boolean canRun(int cmd) {
        if (!connected || cmd == WireProtocol.CMD_SET_SAMPLING_INTERVAL) {
            return false;
        }
        if (cmd >= 24 && cmd <= 35 && data.cpuRecording(27+(cmd-24)/4) == null) return false;
        int required = LiveFrames.requiredRecording(cmd);
        return required == 0 || (data.enabledRecordings() & required) != 0;
    }

    /** Returns the human-readable reason why {@code cmd} is disabled, or an empty string if enabled. */
    public String whyNot(int cmd) {
        if (!connected) {
            return "Agent disconnected";
        }
        if (cmd >= 24 && cmd <= 35 && data.cpuRecording(27+(cmd-24)/4) == null)
            return "Agent does not support this capability or capability data has not been received yet";
        if (cmd == WireProtocol.CMD_SET_SAMPLING_INTERVAL)
            return "Sampling interval can only be configured via the interval option on attach";
        int required = LiveFrames.requiredRecording(cmd);
        if (required != 0 && (data.enabledRecordings() & required) == 0) {
            return recordingName(required) + " was not enabled at startup and cannot be enabled at runtime";
        }
        return "";
    }

    private static String recordingName(int recordingBit) {
        switch (recordingBit) {
            case LiveFrames.RECORD_CPU: return "CPU sampling";
            case LiveFrames.RECORD_ALLOC: return "Allocation sampling";
            case LiveFrames.RECORD_MONITORS: return "Monitor contention";
            case LiveFrames.RECORD_PROBES: return "Probes";
            case LiveFrames.RECORD_TELEMETRY: return "Telemetry";
            default: return "This recording";
        }
    }

    private static String recordingOption(int recordingBit) {
        switch (recordingBit) {
            case LiveFrames.RECORD_CPU: return "cpu=true";
            case LiveFrames.RECORD_ALLOC: return "alloc=true";
            case LiveFrames.RECORD_MONITORS: return "monitors=true";
            case LiveFrames.RECORD_PROBES: return "probes=true";
            case LiveFrames.RECORD_TELEMETRY: return "telemetry=true";
            default: return "the corresponding option";
        }
    }

    @Override
    public void close() {
        markDisconnected("Session closed");
        super.close();
        // Delete temporary materialized snapshot files when the live session closes.
        if (lastMaterialized != null) {
            deleteQuietly(lastMaterialized);
        }
        // Clean up disk-staged heap files as well.
        heapStaging.close();
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            Log.debug("Failed to delete temporary snapshot {}: {}", file, e.toString());
        }
    }

    /** Resolves a command short name to its wire code, throwing HTTP 400 if unrecognized. */
    public static int requireCommandCode(String name) {
        int cmd = LiveFrames.commandCode(name);
        if (cmd < 0) {
            throw HttpException.badRequest("Unknown command: " + name);
        }
        return cmd;
    }

    /** Lists all control commands with their enabled flag and disabled reason for UI rendering. */
    public java.util.List<String[]> commandAvailability() {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        for (int cmd = WireProtocol.CMD_START_CPU_SAMPLING;
             cmd <= WireProtocol.CMD_CONFIGURE_PROBE_DETAILS; cmd++) {
            out.add(new String[]{
                    LiveFrames.commandName(cmd),
                    canRun(cmd) ? "true" : "false",
                    whyNot(cmd),
            });
        }
        return out;
    }
}
