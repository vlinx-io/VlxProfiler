package io.vlinx.profiler.cli.remote;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Transport channel for executing commands and transferring files on a remote target.
 *
 * <p>The three implementations use distinct underlying mechanisms — SSH to a remote host,
 * {@code docker exec} into a container, and {@code kubectl exec} into a Pod — while exposing the
 * same primitives needed by the upper layer: upload the agent, invoke attach, forward live-session
 * traffic back locally, and pull snapshots. With this shared interface, the attach workflow lives
 * in one place across all target types.
 *
 * <p><b>Requires nothing pre-installed on the target.</b> No {@code vlx} CLI, no extra packages,
 * and no container image modifications are needed. The native agent library and minimal attach
 * helper JAR are uploaded on demand and cleaned up afterward; attach runs via the target JVM's own
 * {@code java} binary resolved from {@code /proc/<pid>/exe}.
 */
public interface RemoteTransport extends AutoCloseable {

    /** Output and exit status of a single remote command execution. */
    final class Result {
        public final int exitCode;
        public final String stdout;
        public final String stderr;

        public Result(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }

        public boolean ok() {
            return exitCode == 0;
        }

        /** Returns trimmed stdout if non-empty, otherwise trimmed stderr (or an empty string if both are empty). */
        public String text() {
            String out = stdout.trim();
            return out.isEmpty() ? stderr.trim() : out;
        }
    }

    /** Human-readable target description for logs and diagnostics, e.g. {@code user@box} or {@code container web-1}. */
    String describe();

    /**
     * Executes a command on the target.
     *
     * <p>Commands are passed as an argument vector rather than a concatenated shell string so paths
     * containing spaces are preserved intact.
     */
    Result exec(List<String> command) throws IOException, InterruptedException;

    /** Uploads a local file to {@code remotePath} on the target. */
    void copyIn(Path local, String remotePath) throws IOException, InterruptedException;

    /** Downloads {@code remotePath} from the target to {@code local}. */
    void copyOut(String remotePath, Path local) throws IOException, InterruptedException;

    /**
     * Forwards a port from the target back to the local machine (reverse port forwarding).
     *
     * <p>Used by Live Sessions: the agent runs on the target and initiates an outbound TCP connection
     * to the profiler server running locally, so traffic to {@code localhost:remotePort} on the target
     * must be tunneled to {@code localhost:localPort} locally. On SSH this corresponds to {@code -R};
     * Kubernetes has no direct equivalent (see implementation notes).
     *
     * @return a handle that tears down the port forward when closed
     */
    AutoCloseable forwardRemoteToLocal(int remotePort, int localPort)
            throws IOException, InterruptedException;

    /** Starts a remote command with binary stdin/stdout and no TTY allocated. */
    default Process startInteractive(List<String> argv) throws IOException {
        throw new UnsupportedOperationException("This transport does not support interactive binary channels");
    }

    /** Default writable temporary directory on the target. */
    default String tempDir() {
        return "/tmp";
    }

    @Override
    void close() throws IOException;
}
