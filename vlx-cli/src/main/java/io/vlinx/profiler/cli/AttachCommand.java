package io.vlinx.profiler.cli;

import com.sun.tools.attach.VirtualMachine;

import io.vlinx.profiler.cli.remote.DockerTransport;
import io.vlinx.profiler.cli.remote.KubernetesTransport;
import io.vlinx.profiler.cli.remote.RemoteAttach;
import io.vlinx.profiler.cli.remote.RemoteTransport;
import io.vlinx.profiler.cli.remote.SshTransport;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Attaches the profiling agent to a running JVM locally, over SSH, inside a container,
 * or inside a Kubernetes Pod.
 *
 * <p>Dynamic attach has inherent HotSpot JVMTI constraints compared to startup attachment:
 * capabilities restricted to the {@code OnLoad} phase cannot be acquired retroactively,
 * already-loaded classes require retransformation to instrument, and methods JIT-compiled
 * before attach may lack complete inlining debug info.
 *
 * <p>Local attach also requires running as the same OS user as the target JVM and that
 * the target JVM was not started with {@code -XX:+DisableAttachMechanism}.
 *
 * <h2>Remote Hosts and Containers</h2>
 *
 * <p>When {@code --host}, {@code --docker}, {@code --podman}, or {@code --pod} is given,
 * this command stages the native agent library and a minimal attach helper onto the target
 * and invokes attach using <b>the target JVM's own {@code java} binary</b>. Nothing needs
 * to be pre-installed on the remote target; staged credentials and helpers are cleaned up
 * afterward. See {@link RemoteAttach} for details.
 */
final class AttachCommand {

    private AttachCommand() {
    }

    /** Options taking an argument; passed to positional parsing so option values are not mistaken for a PID. */
    private static final String[] VALUE_OPTIONS = {
            "--duration", "--interval", "--output", "--sampler",
            "--host", "--ssh-port", "--docker", "--podman", "--pod", "--namespace",
            "--container", "--kubectl", "--server", "--token", "--token-file", "--pull", "--pid",
            "--option", "--java-agent", "--java-option",
    };

    static void run(String[] args) throws Exception {
        extraOptions(args); // Reject invalid options before opening connections or attaching.
        Path javaAgent = javaAgent(args);
        String javaOptions = javaOptions(args, javaAgent != null);
        // PID can be passed positionally or via --pid; --pid reads cleaner with remote flags
        // such as `vlx attach --host user@box --pid 1234`.
        String pid = VlxCli.option(args, "--pid", null);
        if (pid == null) {
            pid = VlxCli.positional(args, VALUE_OPTIONS);
        }
        if (pid == null) {
            System.err.println("Target PID is required. Use jps or jcmd -l locally, "
                    + "or inspect inside the container (e.g. docker exec <container> jps).");
            System.exit(1);
        }

        String duration = VlxCli.option(args, "--duration", "30s");
        String sampler = VlxCli.option(args, "--sampler", AgentLibrary.defaultSampler());
        String interval = VlxCli.option(args, "--interval", "10ms");
        String server = VlxCli.option(args, "--server", null);
        String token = VlxCli.option(args, "--token", null);
        String tokenFile = VlxCli.option(args, "--token-file", null);
        if (tokenFile != null) {
            io.vlinx.profiler.protocol.TokenFiles.read(Path.of(tokenFile));
            token = "@" + Path.of(tokenFile).toAbsolutePath();
        }

        RemoteTransport transport = buildTransport(args);
        if (transport == null) {
            runLocal(args, pid, duration, sampler, interval, server, token, javaAgent, javaOptions);
            return;
        }
        try (transport) {
            runRemote(transport, args, pid, duration, sampler, interval, server, token, javaAgent, javaOptions);
        }
    }

    /** Selects the remote transport from CLI flags, or returns {@code null} for local attach. */
    private static RemoteTransport buildTransport(String[] args) throws Exception {
        String host = VlxCli.option(args, "--host", null);
        String docker = VlxCli.option(args, "--docker", null);
        String podman = VlxCli.option(args, "--podman", null);
        String pod = VlxCli.option(args, "--pod", null);

        int given = (host != null ? 1 : 0) + (docker != null ? 1 : 0)
                + (podman != null ? 1 : 0) + (pod != null ? 1 : 0);
        if (given == 0) {
            return null;
        }
        if (given > 1) {
            System.err.println("Only one of --host, --docker, --podman, or --pod may be specified.");
            System.exit(1);
        }
        if (host != null) {
            return new SshTransport(host, VlxCli.option(args, "--ssh-port", null));
        }
        if (docker != null) {
            return new DockerTransport(docker, "docker");
        }
        if (podman != null) {
            return new DockerTransport(podman, "podman");
        }
        return new KubernetesTransport(pod,
                VlxCli.option(args, "--namespace", null),
                VlxCli.option(args, "--container", null),
                VlxCli.option(args, "--kubectl", "kubectl"));
    }

    // ---------------- Local ----------------

    private static void runLocal(String[] args, String pid, String duration, String sampler,
                                 String interval, String server, String token, Path javaAgent,
                                 String javaOptions) throws Exception {
        Path agent = AgentLibrary.locate();
        if (agent == null) {
            AgentLibrary.printMissingLibrary(System.err);
            System.exit(1);
        }
        String output = VlxCli.option(args, "--output", "./vlx-" + pid + ".vlxsnap");
        String optionString = buildOptions(args,
                Path.of(output).toAbsolutePath().toString(),
                duration, sampler, interval, server, token);

        System.out.println("Attaching to process " + pid);
        System.out.println("agent    " + agent);
        System.out.println("options  " + io.vlinx.profiler.protocol.TokenFiles.redact(optionString));

        VirtualMachine vm = null;
        try {
            vm = VirtualMachine.attach(pid);
            vm.loadAgentPath(agent.toString(), optionString);
            if (javaAgent != null) {
                if (javaOptions == null) vm.loadAgent(javaAgent.toString());
                else vm.loadAgent(javaAgent.toString(), javaOptions);
            }
            System.out.println();
            if (server != null) {
                System.out.println("Attached. Process will connect to Live Session server " + server
                        + " and appear in the UI.");
            } else {
                System.out.println("Attached. Recording in progress; snapshot will be written automatically after "
                        + duration + ".");
            }
            System.out.println("Inspect results after recording:");
            System.out.println("  vprof info " + output);
            System.out.println("  vprof hotspots " + output);
        } catch (Exception e) {
            System.err.println();
            System.err.println("Attach failed: " + e.getMessage());
            System.err.println();
            AgentLibrary.printAttachHints(System.err);
            throw e;
        } finally {
            if (vm != null) {
                vm.detach();
            }
        }
    }

    // ---------------- Remote & Containers ----------------

    private static void runRemote(RemoteTransport transport, String[] args, String pid,
                                  String duration, String sampler, String interval,
                                  String server, String token, Path javaAgent, String javaOptions) throws Exception {
        String pullTo = VlxCli.option(args, "--pull", null);
        boolean wantsPull = pullTo != null || VlxCli.flag(args, "--pull");
        if (wantsPull && pullTo == null) {
            pullTo = "./vlx-" + pid + ".vlxsnap";
        }

        // Write the snapshot to a temporary path on the remote target before pulling it back.
        String remoteSnapshot = "/tmp/vlx-" + pid + "-" + System.currentTimeMillis() + ".vlxsnap";
        int livePort = server == null ? 0 : portOf(server);
        String liveHost = server == null ? "127.0.0.1" : server.replaceFirst(":[0-9]+$", "");
        if (server != null && transport instanceof io.vlinx.profiler.cli.remote.SshTransport
                && !List.of("localhost", "127.0.0.1").contains(liveHost))
            throw new IllegalArgumentException("SSH port forwarding requires the Live Session server to bind to a local loopback address");
        String optionString = buildOptions(args, remoteSnapshot, duration, sampler, interval,
                server == null ? null : "127.0.0.1:" + livePort, token);

        RemoteAttach.Request request = new RemoteAttach.Request();
        request.pid = pid;
        request.livePort = livePort;
        request.liveHost = liveHost;
        request.agentOptions = optionString;
        request.localAgentDir = agentDirectory();
        request.localJavaAgent = javaAgent;
        request.javaAgentOptions = javaOptions;

        boolean ok = RemoteAttach.run(transport, request, System.out, System.err);
        if (!ok) {
            System.exit(1);
        }

        if (server != null) {
            holdTunnel(transport, request, server);
            return;
        }

        if (!wantsPull) {
            System.out.println();
            System.out.println("Remote process will write snapshot after " + duration + ": " + remoteSnapshot);
            System.out.println("Pass --pull to wait for recording completion and copy the snapshot back locally.");
            return;
        }

        // Wait slightly past duration so snapshot flushing finishes before copying.
        long waitSeconds = parseDurationSeconds(duration) + 3;
        System.out.println();
        System.out.println("Waiting for recording to finish (~" + waitSeconds + " s)...");
        Thread.sleep(waitSeconds * 1000);

        Path local = Path.of(pullTo).toAbsolutePath();
        Files.createDirectories(local.getParent());
        System.out.println("Pulling  " + remoteSnapshot + " -> " + local);
        try {
            transport.copyOut(remoteSnapshot, local);
        } catch (Exception e) {
            System.err.println("Failed to pull snapshot: " + e.getMessage());
            System.err.println("The snapshot is likely still at " + remoteSnapshot + " on the remote target.");
            System.exit(1);
        }
        transport.exec(List.of("rm", "-f", remoteSnapshot));
        cleanupAfterPull(transport, request);

        System.out.println();
        System.out.println("Inspect results:");
        System.out.println("  vprof info " + local);
        System.out.println("  vprof hotspots " + local);
    }

    /** Keeps the Live Session tunnel open until Ctrl-C, stdin EOF, target exit, or relay failure while leaving the target JVM running. */
    private static void holdTunnel(RemoteTransport transport, RemoteAttach.Request request, String server)
            throws Exception {
        holdTunnel(transport, request, server, System.in, 5000);
    }

    static void holdTunnel(RemoteTransport transport, RemoteAttach.Request request, String server,
                           InputStream input, long pollMillis) throws Exception {
        if (request.pid == null || !request.pid.matches("[1-9][0-9]{0,18}"))
            throw new IllegalArgumentException("Target PID must be a positive integer");
        if (pollMillis <= 0) throw new IllegalArgumentException("Liveness poll interval must be positive");
        int port = portOf(server);
        AutoCloseable tunnel = request.liveTunnel;
        if (tunnel == null) throw new IllegalStateException("Live Session tunnel is not established");
        System.out.println();
        System.out.println("Tunnel established: remote 127.0.0.1:" + port + " -> local 127.0.0.1:" + port);
        System.out.println("Open the profiling server in a browser; this process will appear in the Live Session list.");
        System.out.println("Press Ctrl-C or close stdin to tear down the tunnel (the target JVM and agent keep running).");

        java.util.concurrent.CountDownLatch stop = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<IOException> inputFailure =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Exception> cleanupFailure =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean cleaned = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean targetExited = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable cleanup = () -> {
            if (!cleaned.compareAndSet(false, true)) return;
            // Close the tunnel and remove staged credential files independently so a tunnel close error never skips credential cleanup.
            try { tunnel.close(); }
            catch (Exception e) {
                cleanupFailure.compareAndSet(null, e);
                System.err.println("Failed to close Live Session tunnel: " + e.getMessage());
            }
            if (request.remoteWorkDir == null || request.remoteWorkDir.isBlank()) return;
            try {
                RemoteTransport.Result removed = transport.exec(List.of("rm", "-f", "--",
                        request.remoteWorkDir + "/vlx-attach.jar", request.remoteWorkDir + "/agent-token.txt"));
                if (!removed.ok()) throw new IOException(removed.text());
                if (targetExited.get()) {
                    RemoteTransport.Result directory = transport.exec(List.of("rm", "-rf", "--",
                            request.remoteWorkDir));
                    if (!directory.ok()) throw new IOException(directory.text());
                } else {
                    System.out.println("Retained " + request.remoteWorkDir + " (native agent library may still be mapped by the target JVM)");
                }
            } catch (Exception e) {
                cleanupFailure.compareAndSet(null, e);
                System.err.println("Failed to clean up Live Session temporary files: " + e.getMessage());
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            }
        };
        Thread shutdown = new Thread(() -> { cleanup.run(); stop.countDown(); }, "vlx-live-cleanup");
        Runtime.getRuntime().addShutdownHook(shutdown);
        Thread stdin = new Thread(() -> {
            try { while (input.read() != -1) { /* Drain stdin; input bytes are not interpreted as commands. */ } }
            catch (IOException e) { inputFailure.set(e); }
            finally { stop.countDown(); }
        }, "vlx-live-stdin");
        stdin.setDaemon(true);
        try {
            stdin.start();
            while (!stop.await(pollMillis, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (tunnel instanceof io.vlinx.profiler.cli.remote.ContainerRelay relay && !relay.isRunning()) {
                    if (relay.failure() != null) throw relay.failure();
                    System.out.println("Live Session tunnel ended.");
                    break;
                }
                // Pass PID as a positional shell argument; transport enforces command timeouts without matching process names.
                RemoteTransport.Result alive = transport.exec(List.of("sh", "-c",
                        "if kill -0 \"$1\" 2>/dev/null; then printf alive; else printf gone; fi",
                        "vlx-live-pid", request.pid));
                if (!alive.ok() || !alive.stderr.isBlank())
                    throw new IOException("Failed to inspect target process: " + alive.text());
                if (alive.stdout.trim().equals("gone")) {
                    targetExited.set(true);
                    System.out.println("Target process exited; closing Live Session tunnel.");
                    break;
                }
                if (!alive.stdout.trim().equals("alive"))
                    throw new IOException("Target process check did not return a valid status");
            }
            if (inputFailure.get() != null) throw inputFailure.get();
        } finally {
            // Do not close System.in; daemon reader thread will not block CLI exit.
            stop.countDown();
            boolean interrupted = Thread.interrupted();
            try { cleanup.run(); }
            finally {
                try { Runtime.getRuntime().removeShutdownHook(shutdown); }
                catch (IllegalStateException ignored) { /* JVM shutdown hooks are already running. */ }
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        if (cleanupFailure.get() != null) throw cleanupFailure.get();
    }

    /** Removes the staged directory after pulling a snapshot only when the target JVM is confirmed to have exited. */
    static void cleanupAfterPull(RemoteTransport transport, RemoteAttach.Request request)
            throws IOException, InterruptedException {
        if (request.remoteWorkDir == null || request.remoteWorkDir.isBlank()) return;
        if (request.pid == null || !request.pid.matches("[1-9][0-9]{0,18}"))
            throw new IllegalArgumentException("Target PID must be a positive integer");
        RemoteTransport.Result credentials = transport.exec(List.of("rm", "-f", "--",
                request.remoteWorkDir + "/vlx-attach.jar", request.remoteWorkDir + "/agent-token.txt"));
        if (!credentials.ok()) throw new IOException("Failed to remove remote credentials: " + credentials.text());
        RemoteTransport.Result alive = transport.exec(List.of("sh", "-c",
                "if kill -0 \"$1\" 2>/dev/null; then printf alive; else printf gone; fi",
                "vlx-pull-pid", request.pid));
        if (!alive.ok() || !alive.stderr.isBlank()
                || !List.of("alive", "gone").contains(alive.stdout.trim()))
            throw new IOException("Cannot confirm target process exit; retaining agent directory: " + request.remoteWorkDir);
        if (alive.stdout.trim().equals("gone")) {
            RemoteTransport.Result removed = transport.exec(List.of("rm", "-rf", "--", request.remoteWorkDir));
            if (!removed.ok()) throw new IOException("Failed to remove remote agent directory: " + removed.text());
        } else {
            System.out.println("Retained " + request.remoteWorkDir + " (target JVM may still use the native library and Java agent)");
        }
    }

    /** Extracts the port from {@code host:port}, defaulting to 19871 when omitted or invalid. */
    static int portOf(String server) {
        int colon = server.lastIndexOf(':');
        if (colon < 0 || colon + 1 >= server.length()) {
            return 19871;
        }
        try {
            int port = Integer.parseInt(server.substring(colon + 1).trim());
            return port > 0 && port < 65536 ? port : 19871;
        } catch (NumberFormatException e) {
            return 19871;
        }
    }

    /** Resolves the local directory containing native agent shared libraries. */
    private static Path agentDirectory() {
        String fromEnv = System.getenv("VLX_AGENT_DIR");
        if (fromEnv != null && Files.isDirectory(Path.of(fromEnv))) {
            return Path.of(fromEnv);
        }
        Path located = AgentLibrary.locate();
        if (located != null && located.getParent() != null) {
            return located.getParent();
        }
        return Path.of("dist");
    }

    /** Builds the comma-separated native agent option string shared by local and remote attach. */
    static String buildOptions(String[] args, String output, String duration,
                                       String sampler, String interval,
                                       String server, String token) {
        List<String> options = new ArrayList<>();
        options.add("output=" + output);
        // Omit duration when connecting to a Live Session server so continuous interactive sessions
        // do not stop unexpectedly.
        if (server == null) {
            options.add("duration=" + duration);
        }
        options.add("sampler=" + sampler);
        options.add("interval=" + interval);
        if (server != null) {
            options.add("server=" + server);
        }
        if (token != null) {
            options.add("token=" + token);
        }
        if (VlxCli.flag(args, "--alloc")) {
            options.add("alloc=true");
        }
        if (VlxCli.flag(args, "--monitors")) {
            options.add("monitors=true");
        }
        if (VlxCli.flag(args, "--heap")) {
            options.add("heap=true");
        }
        options.addAll(extraOptions(args));
        return String.join(",", options);
    }

    /** Preserves repeated --option entries in input order, matching enable; connection and token flags use dedicated options. */
    static List<String> extraOptions(String[] args) {
        return optionValues(args, "--option");
    }

    /** Builds options passed separately to loadAgent rather than the native option string; returns null when omitted. */
    static String javaOptions(String[] args, boolean hasJavaAgent) {
        List<String> values = optionValues(args, "--java-option");
        if (values.isEmpty()) return null;
        if (!hasJavaAgent) throw new IllegalArgumentException("--java-option requires --java-agent");
        return String.join(",", values);
    }

    private static List<String> optionValues(String[] args, String option) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].equals(option)) continue;
            if (++i == args.length || args[i].startsWith("--"))
                throw new IllegalArgumentException(option + " requires key=value");
            String value = args[i];
            int equals = value.indexOf('=');
            if (equals < 1 || !value.substring(0, equals).matches("[A-Za-z][A-Za-z0-9_.-]*")
                    || value.indexOf(',') >= 0 || value.indexOf('\r') >= 0
                    || value.indexOf('\n') >= 0 || value.indexOf('\0') >= 0)
                throw new IllegalArgumentException(option + " must be key=value without commas, newlines, or NUL characters");
            String key = value.substring(0, equals);
            if (List.of("token", "server", "host", "port").contains(key))
                throw new IllegalArgumentException("Use --server, --token, or --token-file for connection address and token");
            values.add(value);
        }
        return values;
    }

    static Path javaAgent(String[] args) {
        Path result = null;
        for (int i = 0; i < args.length; i++) {
            if (!args[i].equals("--java-agent")) continue;
            if (result != null) throw new IllegalArgumentException("--java-agent may only be specified once");
            if (++i == args.length || args[i].startsWith("--"))
                throw new IllegalArgumentException("--java-agent requires a local JAR path");
            result = Path.of(args[i]).toAbsolutePath().normalize();
            if (!Files.isRegularFile(result) || !Files.isReadable(result))
                throw new IllegalArgumentException("--java-agent must point to a readable local JAR file");
        }
        return result;
    }

    /** Parses duration strings such as {@code 30s}, {@code 2m}, or {@code 1h} into seconds, defaulting to 30s. */
    static long parseDurationSeconds(String text) {
        if (text == null || text.isBlank()) {
            return 30;
        }
        String trimmed = text.trim().toLowerCase();
        long multiplier = 1;
        if (trimmed.endsWith("ms")) {
            // Sub-second recording durations are impractical, but clamp to 1s rather than misparsing.
            try {
                return Math.max(1, Long.parseLong(trimmed.substring(0, trimmed.length() - 2)) / 1000);
            } catch (NumberFormatException e) {
                return 30;
            }
        }
        if (trimmed.endsWith("s")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        } else if (trimmed.endsWith("m")) {
            multiplier = 60;
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        } else if (trimmed.endsWith("h")) {
            multiplier = 3600;
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        try {
            return Math.max(1, Long.parseLong(trimmed.trim()) * multiplier);
        } catch (NumberFormatException e) {
            return 30;
        }
    }
}
