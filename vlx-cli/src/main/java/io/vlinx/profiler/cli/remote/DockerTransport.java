package io.vlinx.profiler.cli.remote;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Container transport backed by {@code docker exec} (or {@code podman exec}).
 *
 * <p>Transfers files via {@code docker cp} and executes commands via {@code docker exec}. Both
 * subcommands are built into the container runtime on the host, so nothing needs to be installed
 * inside the container image (not even {@code tar}, since {@code docker cp} runs via the daemon).
 *
 * <p>Live sessions run a loopback relay helper on the target JVM and stream binary frames over
 * {@code exec} stdin/stdout without publishing container ports; the helper exits with the CLI.
 */
public final class DockerTransport implements RemoteTransport {

    private final String container;
    private final String command;

    /**
     * @param container container name or ID
     * @param command   container CLI binary ({@code docker} or {@code podman}, which share compatible flags)
     */
    public DockerTransport(String container, String command) {
        this.container = container;
        this.command = command;
    }

    @Override
    public String describe() {
        return command + " container " + container;
    }

    @Override
    public Result exec(List<String> argv) throws IOException, InterruptedException {
        List<String> full = new ArrayList<>(List.of(command, "exec", container));
        full.addAll(argv);
        return ProcessRunner.run(full, 120);
    }

    @Override
    public Process startInteractive(List<String> argv) throws IOException {
        List<String> full = new ArrayList<>(List.of(command, "exec", "-i", container));
        full.addAll(argv);
        return ProcessRunner.builder(full).start();
    }

    @Override
    public void copyIn(Path local, String remotePath) throws IOException, InterruptedException {
        Result result = ProcessRunner.run(
                List.of(command, "cp", local.toString(), container + ":" + remotePath), 300);
        if (!result.ok()) {
            throw new IOException("Failed to copy " + local.getFileName()
                    + " into container " + container + ": " + result.text());
        }
    }

    @Override
    public void copyOut(String remotePath, Path local) throws IOException, InterruptedException {
        Result result = ProcessRunner.run(
                List.of(command, "cp", container + ":" + remotePath, local.toString()), 600);
        if (!result.ok()) {
            throw new IOException("Failed to copy " + remotePath
                    + " from container " + container + ": " + result.text());
        }
    }

    @Override
    public AutoCloseable forwardRemoteToLocal(int remotePort, int localPort) {
        throw new UnsupportedOperationException(
                "Container networking is fixed at startup; port forwarding cannot be added afterwards. "
                        + "To run a live session from inside a container, make the host analysis server "
                        + "reachable from the container:\n"
                        + "  - Start the container with --network host; or\n"
                        + "  - Connect via host.docker.internal (available by default on Docker Desktop; "
                        + "on Linux add --add-host host.docker.internal:host-gateway).\n"
                        + "Otherwise, use offline recording instead: vprof attach --docker <container> --pull");
    }

    @Override
    public void close() {
        // Each docker CLI invocation is one-shot; there is no persistent connection to close.
    }
}
