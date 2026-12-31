package io.vlinx.profiler.cli.remote;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Remote transport into a Kubernetes Pod via {@code kubectl exec}.
 *
 * <p>Uses {@code kubectl cp} to transfer files and {@code kubectl exec} to run commands.
 *
 * <p><b>{@code kubectl cp} requires {@code tar} inside the container.</b> This is inherent to
 * {@code kubectl}'s implementation (it streams a tar archive over {@code exec}) and cannot be
 * bypassed through {@code kubectl cp} flags. Minimal images (distroless, JRE-only Alpine) often
 * lack {@code tar}; in that case we fall back to {@code exec} with a TTY-free binary stdin/stdout
 * pipe, requiring neither {@code tar} nor {@code base64} in the image. Uploads stream over stdin
 * and downloads stream over stdout; both require only {@code sh} and {@code cat} while preserving
 * raw binary bytes.
 *
 * <p><b>Port forwarding runs in the opposite direction.</b> {@code kubectl port-forward} only
 * forwards local-to-Pod connections, whereas a live session requires Pod-to-local connections.
 * Kubernetes provides no built-in reverse port forward. For live sessions inside a Pod, the CLI
 * therefore runs a loopback helper via {@link ContainerRelay} that multiplexes traffic over a
 * binary {@code exec} channel without exposing any Pod port.
 */
public final class KubernetesTransport implements RemoteTransport {

    private final String pod;
    private final String namespace;
    private final String container;
    private final List<String> kubectl;
    private final List<Process> forwards = new ArrayList<>();

    public KubernetesTransport(String pod, String namespace, String container, String kubectl) {
        this(List.of(kubectl == null ? "kubectl" : kubectl), pod, namespace, container);
    }

    KubernetesTransport(List<String> kubectl, String pod, String namespace, String container) {
        this.pod = pod;
        this.namespace = namespace;
        this.container = container;
        this.kubectl = List.copyOf(kubectl);
    }

    @Override
    public String describe() {
        return "Pod " + (namespace == null ? "" : namespace + "/") + pod
                + (container == null ? "" : " (container " + container + ")");
    }

    private List<String> base() {
        List<String> argv = new ArrayList<>();
        argv.addAll(kubectl);
        if (namespace != null) {
            argv.add("-n");
            argv.add(namespace);
        }
        return argv;
    }

    @Override
    public Result exec(List<String> command) throws IOException, InterruptedException {
        List<String> argv = base();
        argv.add("exec");
        argv.add(pod);
        if (container != null) {
            argv.add("-c");
            argv.add(container);
        }
        argv.add("--");
        argv.addAll(command);
        return ProcessRunner.run(argv, 120);
    }

    @Override
    public Process startInteractive(List<String> command) throws IOException {
        List<String> argv = base();
        argv.add("exec"); argv.add("-i"); argv.add(pod);
        if (container != null) { argv.add("-c"); argv.add(container); }
        argv.add("--"); argv.addAll(command);
        return ProcessRunner.builder(argv).start();
    }

    /**
     * {@code kubectl cp} treats the first colon in an argument as the {@code pod:path} separator,
     * so a Windows drive letter ({@code D:\...}) is misparsed as a Pod name and fails with
     * {@code "one of src or dest must be a local file specification"}. Route such paths directly
     * through the {@code exec} channel.
     */
    private static boolean kubectlCpMisreads(Path local) {
        return local.toAbsolutePath().toString().indexOf(':') >= 0;
    }

    @Override
    public void copyIn(Path local, String remotePath) throws IOException, InterruptedException {
        if (kubectlCpMisreads(local)) {
            copyInViaExec(local, remotePath);
            return;
        }
        List<String> argv = base();
        argv.add("cp");
        argv.add(local.toString());
        argv.add((namespace == null ? "" : namespace + "/") + pod + ":" + remotePath);
        if (container != null) {
            argv.add("-c");
            argv.add(container);
        }
        Result result = ProcessRunner.run(argv, 300);
        if (result.ok()) {
            return;
        }
        // kubectl cp requires tar inside the container. Minimal images omit it and fail with
        // "tar: executable file not found"; fall back to the tar-free exec path.
        if (missingTar(result)) {
            copyInViaExec(local, remotePath);
            return;
        }
        throw new IOException("Failed to copy " + local.getFileName() + " to " + describe() + ": "
                + result.text());
    }

    /** TTY-free exec channel that preserves raw binary bytes without passing file contents in argv. */
    private void copyInViaExec(Path local, String remotePath)
            throws IOException, InterruptedException {
        String temporary = remotePath + ".vlx-upload-" + java.util.UUID.randomUUID();
        Process process = startInteractive(List.of("sh", "-c",
                "umask 077; tmp=$1; trap 'rm -f -- \"$tmp\"' EXIT; "
                        + "cat > \"$tmp\" && mv -f -- \"$tmp\" \"$2\"",
                "vlx-copy-in", temporary, remotePath));
        BinaryTransfer.transfer(process, local, null, 120);
    }

    @Override
    public void copyOut(String remotePath, Path local) throws IOException, InterruptedException {
        Path absolute = local.toAbsolutePath();
        Path temporary = Files.createTempFile(absolute.getParent(), ".vlx-download-", ".tmp");
        try {
            copyOutTo(remotePath, temporary);
            try {
                Files.move(temporary, absolute, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temporary); }
    }

    private void copyOutTo(String remotePath, Path local) throws IOException, InterruptedException {
        if (kubectlCpMisreads(local)) {
            Process process = startInteractive(List.of("sh", "-c", "cat -- \"$1\"",
                    "vlx-copy-out", remotePath));
            BinaryTransfer.transfer(process, null, local, 120);
            return;
        }
        List<String> argv = base();
        argv.add("cp");
        argv.add((namespace == null ? "" : namespace + "/") + pod + ":" + remotePath);
        argv.add(local.toString());
        if (container != null) {
            argv.add("-c");
            argv.add(container);
        }
        Result result = ProcessRunner.run(argv, 900);
        if (missingTar(result)) {
            Process process = startInteractive(List.of("sh", "-c", "cat -- \"$1\"",
                    "vlx-copy-out", remotePath));
            BinaryTransfer.transfer(process, null, local, 120);
            return;
        }
        if (!result.ok()) {
            throw new IOException("Failed to copy " + remotePath + " from " + describe() + ": "
                    + result.text());
        }
    }

    private static boolean missingTar(Result result) {
        if (result.ok()) return false;
        String diagnostic = result.stderr + "\n" + result.stdout;
        return diagnostic.contains("exec: \"tar\": executable file not found")
                || diagnostic.contains("tar: not found")
                || diagnostic.contains("tar: command not found")
                || diagnostic.contains("exec: \"tar\": stat tar: no such file or directory");
    }

    @Override
    public AutoCloseable forwardRemoteToLocal(int remotePort, int localPort) {
        throw new UnsupportedOperationException(
                "kubectl port-forward only supports the local-to-Pod direction, whereas a live session requires "
                        + "the reverse direction (the agent connects out to the profiler server), which Kubernetes does not provide. Two alternatives:\n"
                        + "  Run the profiler server inside the cluster so the agent connects to it by Service name;\n"
                        + "  Use offline recording: vprof attach --pod <name> --pull, "
                        + "which records inside the Pod and pulls the snapshot back locally.");
    }

    @Override
    public void close() {
        for (Process process : new ArrayList<>(forwards)) {
            process.destroy();
        }
        forwards.clear();
    }
}
