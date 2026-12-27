package io.vlinx.profiler.server.session;

import io.vlinx.profiler.server.Log;
import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.snapshot.SnapshotFormatException;
import io.vlinx.profiler.snapshot.SnapshotReader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Registry of active sessions: opens snapshots, looks up sessions by ID, and releases memory
 * mappings on close.
 *
 * <p>Session IDs use compact strings like {@code s1}, {@code s2} because they appear directly in
 * frontend routes ({@code /s/s1/cpu/tree}); UUIDs would clutter URLs, and as a local profiling
 * server, session IDs do not need to be unguessable.
 */
public final class SessionManager implements AutoCloseable {

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final AtomicInteger sequence = new AtomicInteger();

    /**
     * Opens a snapshot file.
     *
     * <p>Missing paths, non-regular files, and invalid snapshot formats are reported as HTTP 400
     * errors with plain user-facing messages that the frontend can display directly.
     */
    public Session open(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw HttpException.badRequest("Snapshot path must not be empty");
        }
        Path file;
        try {
            file = Path.of(rawPath.trim()).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw HttpException.badRequest("Invalid snapshot path: " + rawPath);
        }
        if (!Files.exists(file)) {
            throw HttpException.badRequest("Snapshot file does not exist: " + file);
        }
        if (!Files.isRegularFile(file)) {
            throw HttpException.badRequest("Path is not a regular file: " + file);
        }

        // Reuse an existing session if the exact same file is already open to avoid mapping the
        // same heap graph twice.
        //
        // However, never reuse a session if the file on disk has changed. Re-recording over the
        // same output path after a code change is a standard workflow; matching by path alone
        // silently returns stale analysis numbers without any error (for example, reporting 0
        // probe events when the newly overwritten file contains 532).
        //
        // Matching uses both file size and last-modified timestamp: if the file was modified,
        // at least one of the two will differ.
        for (Session existing : List.copyOf(sessions.values())) {
            // Exclude live sessions: a live session's path points to an exported snapshot artifact
            // rather than its data source. Returning a live session for an "open snapshot" request
            // would hand the user a mutating live session when they asked for a static file.
            if (existing.isLive() || existing.path() == null
                    || !existing.path().equals(file)) {
                continue;
            }
            if (existing.matchesFileOnDisk()) {
                Log.info("Snapshot {} is already open; reusing session {}", file, existing.id());
                return existing;
            }
            Log.info("Snapshot {} changed on disk; closing stale session {} and reopening", file, existing.id());
            close(existing.id());
        }

        SnapshotReader reader;
        try {
            reader = SnapshotReader.open(file);
        } catch (SnapshotFormatException e) {
            throw HttpException.badRequest("Not a valid vlx snapshot file: " + e.getMessage());
        } catch (IOException e) {
            throw HttpException.badRequest("Failed to open snapshot file: " + e.getMessage());
        }

        String id = nextId();
        Session session = new Session(id, "snapshot", file, reader);
        sessions.put(id, session);
        Log.info("Session {} opened snapshot {}", id, file);
        return session;
    }

    /**
     * Registers a pre-constructed session and returns it. Live sessions are created by incoming
     * agent connections rather than through {@link #open}.
     *
     * <p>IDs come from {@link #nextId()}, sharing a single sequence with snapshot sessions so
     * both kinds appear unambiguously in the unified session list.
     */
    public <T extends Session> T register(T session) {
        sessions.put(session.id(), session);
        Log.info("Session {} registered (kind={})", session.id(), session.kind());
        return session;
    }

    /** Allocates the next session ID. */
    public String nextId() {
        return "s" + sequence.incrementAndGet();
    }

    /** Looks up a session by ID, throwing HTTP 404 if not found. */
    public Session require(String id) {
        Session session = sessions.get(id);
        if (session == null) {
            throw HttpException.notFound("Session not found: " + id);
        }
        return session;
    }

    public Session find(String id) {
        return sessions.get(id);
    }

    /** Returns all sessions sorted ascending by numeric ID suffix for stable UI ordering. */
    public List<Session> list() {
        List<Session> all = new ArrayList<>(sessions.values());
        all.sort((a, b) -> Integer.compare(idNumber(a.id()), idNumber(b.id())));
        return all;
    }

    private static int idNumber(String id) {
        try {
            return Integer.parseInt(id.substring(1));
        } catch (RuntimeException e) {
            return Integer.MAX_VALUE;
        }
    }

    public void close(String id) {
        Session session = sessions.remove(id);
        if (session == null) {
            throw HttpException.notFound("Session not found: " + id);
        }
        session.close();
        Log.info("Session {} closed and memory mappings released", id);
    }

    @Override
    public void close() {
        Collection<Session> all = new ArrayList<>(sessions.values());
        sessions.clear();
        for (Session session : all) {
            session.close();
        }
    }
}
