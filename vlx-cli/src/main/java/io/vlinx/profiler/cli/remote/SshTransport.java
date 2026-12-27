package io.vlinx.profiler.cli.remote;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Remote transport to another host over SSH.
 *
 * <p>Delegates to the system {@code ssh} and {@code scp} binaries rather than reimplementing the
 * SSH protocol in Java. Real-world SSH authentication involves keys, {@code ssh-agent}, jump hosts
 * ({@code ProxyJump}), {@code known_hosts}, and custom enterprise settings already configured in
 * {@code ~/.ssh/config}; using the native OpenSSH client honors all of them seamlessly.
 *
 * <p><b>Connection multiplexing.</b> A single remote attach runs multiple commands (probing the
 * target, uploading artifacts, invoking attach, pulling snapshots). Using {@code ControlMaster}
 * multiplexes all steps over one persistent SSH connection instead of repeating handshakes.
 */
public final class SshTransport implements RemoteTransport {

    private final String target;
    private final String port;
    private final Path controlPath;
    private final List<Process> forwards = new ArrayList<>();
    private boolean masterStarted;

    /**
     * @param target {@code user@host} or {@code host}
     * @param port   SSH port, or {@code null} to use port 22 / {@code ~/.ssh/config} defaults
     */
    public SshTransport(String target, String port) throws IOException {
        this.target = target;
        this.port = port;
        Path dir = Path.of(System.getProperty("user.home"), ".vlx", "ssh");
        java.nio.file.Files.createDirectories(dir);
        // Include target and current PID in the control socket path so concurrent vlx processes do not collide.
        this.controlPath = dir.resolve("cm-" + target.replaceAll("[^A-Za-z0-9_.-]", "_")
                + "-" + ProcessHandle.current().pid());
    }

    @Override
    public String describe() {
        return target;
    }

    /** Common OpenSSH arguments shared across commands. */
    private List<String> sshBase() {
        List<String> base = new ArrayList<>();
        base.add("ssh");
        // Batch mode: fail immediately if interactive password input is required rather than hanging unseen.
        base.add("-o");
        base.add("BatchMode=yes");
        base.add("-o");
        base.add("ControlMaster=auto");
        base.add("-o");
        base.add("ControlPath=" + controlPath);
        base.add("-o");
        base.add("ControlPersist=60");
        if (port != null) {
            base.add("-p");
            base.add(port);
        }
        return base;
    }

    /**
     * Executes a command on the remote host.
     *
     * <p><b>Every argument must be quoted explicitly.</b> Unlike {@code docker exec}, which passes
     * the argument vector straight to {@code execve}, {@code ssh} joins trailing arguments with spaces
     * and passes the combined string to the remote login shell for parsing. Without quoting,
     * {@code exec(["sh", "-c", "command -v java"])} arrives as {@code sh -c command -v java}, causing
     * {@code sh -c} to run {@code command} with no arguments and silently return empty output.
     */
    @Override
    public Result exec(List<String> command) throws IOException, InterruptedException {
        List<String> argv = sshBase();
        argv.add(target);
        argv.add("--");
        argv.add(quoteForRemoteShell(command));
        masterStarted = true;
        return ProcessRunner.run(argv, 120);
    }

    /**
     * Quotes an argument vector into a single string that a POSIX shell parses back verbatim.
     *
     * <p>Wraps each argument in single quotes and escapes embedded single quotes as {@code '\''}.
     * Single-quoted strings in POSIX shells interpret no special characters other than {@code '} itself.
     */
    static String quoteForRemoteShell(List<String> command) {
        StringBuilder out = new StringBuilder();
        for (String arg : command) {
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append('\'').append(arg.replace("'", "'\\''")).append('\'');
        }
        return out.toString();
    }

    @Override
    public void copyIn(Path local, String remotePath) throws IOException, InterruptedException {
        List<String> argv = new ArrayList<>(List.of("scp", "-o", "BatchMode=yes",
                "-o", "ControlPath=" + controlPath));
        if (port != null) {
            // scp uses uppercase -P for port (unlike ssh -p).
            argv.add("-P");
            argv.add(port);
        }
        argv.add(local.toString());
        argv.add(target + ":" + remotePath);
        Result result = ProcessRunner.run(argv, 300);
        if (!result.ok()) {
            throw new IOException("Failed to copy " + local.getFileName() + " to " + target + ": "
                    + result.text());
        }
    }

    @Override
    public void copyOut(String remotePath, Path local) throws IOException, InterruptedException {
        List<String> argv = new ArrayList<>(List.of("scp", "-o", "BatchMode=yes",
                "-o", "ControlPath=" + controlPath));
        if (port != null) {
            argv.add("-P");
            argv.add(port);
        }
        argv.add(target + ":" + remotePath);
        argv.add(local.toString());
        Result result = ProcessRunner.run(argv, 600);
        if (!result.ok()) {
            throw new IOException("Failed to copy " + remotePath + " from " + target + ": " + result.text());
        }
    }

    /**
     * Forwards a remote port back to the local machine using SSH reverse forwarding ({@code -R}).
     *
     * <p>The remote JVM connects to its local {@code 127.0.0.1:remotePort}, and SSH tunnels that
     * connection back to {@code 127.0.0.1:localPort} where the local profiler server listens.
     */
    @Override
    public AutoCloseable forwardRemoteToLocal(int remotePort, int localPort) throws IOException {
        List<String> argv = sshBase();
        argv.add("-N");     // Forward ports only; do not execute a remote command
        argv.add("-R");
        argv.add("127.0.0.1:" + remotePort + ":127.0.0.1:" + localPort);
        argv.add(target);
        Process process = ProcessRunner.start(argv);
        forwards.add(process);
        masterStarted = true;
        return () -> {
            process.destroy();
            forwards.remove(process);
        };
    }

    @Override
    public void close() throws IOException {
        for (Process process : new ArrayList<>(forwards)) {
            process.destroy();
        }
        forwards.clear();
        if (!masterStarted) {
            return;
        }
        // Explicitly close the ControlMaster socket so idle background ssh master processes do not linger.
        try {
            List<String> argv = sshBase();
            argv.add("-O");
            argv.add("exit");
            argv.add(target);
            ProcessRunner.run(argv, 15);
        } catch (IOException | InterruptedException ignored) {
            if (Thread.interrupted()) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
