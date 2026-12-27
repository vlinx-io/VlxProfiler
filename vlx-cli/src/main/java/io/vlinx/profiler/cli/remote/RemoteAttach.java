package io.vlinx.profiler.cli.remote;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * Attaches the profiler agent to a JVM running on a remote host or inside a container.
 *
 * <p>The workflow runs in five stages, reporting clearly which stage failed, why, and how to fix it:
 *
 * <ol>
 *   <li>Probe the target environment ({@link TargetProbe})</li>
 *   <li>Select a matching native agent shared library for the target OS and architecture</li>
 *   <li>Upload the native agent library and a minimal attach helper JAR</li>
 *   <li>Execute the attach using <b>the target JVM's own {@code java} binary</b></li>
 *   <li>Clean up temporary helper files (and optionally pull back an offline snapshot)</li>
 * </ol>
 *
 * <p><b>Nothing needs to be pre-installed on the target.</b> Temporary helper files uploaded for
 * attaching are cleaned up once finished.
 */
public final class RemoteAttach {

    /** Inputs and state for a single remote attach operation. */
    public static final class Request {
        /**
         * Remote working directory created on the target for uploaded artifacts.
         *
         * <p>Populated by {@link #run} so the caller can clean up the entire directory once recording
         * finishes. {@link #run} cannot delete the native agent library immediately because the target
         * JVM still has it memory-mapped while running.
         */
        public String remoteWorkDir;
        public String pid;
        /** Native agent option string, e.g. {@code cpu=true,output=/tmp/x.vlxsnap}. */
        public String agentOptions;
        /** Local directory containing native agent libraries, matched by filename. */
        public Path localAgentDir;
        /** Optional Java agent JAR loaded after native bridge initialization and retained while the target runs. */
        public Path localJavaAgent;
        /** Optional standalone Java agent options; {@code null} reuses {@code agentOptions}, empty string uses Java agent defaults. */
        public String javaAgentOptions;
        /** Remote snapshot file path to pull back to {@link #pullTo} after recording, or {@code null} to skip pulling. */
        public String remoteSnapshotPath;
        public Path pullTo;
        /** Remote port to forward back locally for a live session, or {@code 0} when not forwarding. */
        public int livePort;
        public String liveHost = "127.0.0.1";
        public AutoCloseable liveTunnel;
    }

    private RemoteAttach() {
    }

    /**
     * Executes the remote attach workflow.
     *
     * @return {@code true} if the agent attached successfully; on failure, diagnostics have already been written to {@code err}
     */
    public static boolean run(RemoteTransport transport, Request request,
                              PrintStream out, PrintStream err)
            throws IOException, InterruptedException {
        out.println("Target  " + transport.describe());
        out.println("PID     " + request.pid);
        if (request.javaAgentOptions != null && request.localJavaAgent == null) {
            throw new IOException("Standalone Java agent options require specifying a local Java agent JAR");
        }
        if (request.localJavaAgent != null && !Files.isRegularFile(request.localJavaAgent)) {
            throw new IOException("Java agent file does not exist or is not a regular file: " + request.localJavaAgent);
        }

        TargetProbe.Info info = TargetProbe.probe(transport, request.pid);
        if (!describeProbe(info, request.pid, out, err)) {
            return false;
        }

        Path localAgent = pickAgent(request.localAgentDir, info);
        if (localAgent == null) {
            err.println();
            err.println("No local native agent library found for " + info.os + "/" + info.arch + ".");
            err.println("Remote target is " + info.os + " " + info.arch + ", while " + request.localAgentDir
                    + " only contains:");
            for (String name : listAgents(request.localAgentDir)) {
                err.println("  " + name);
            }
            err.println();
            err.println("Native agent libraries cannot be used across architectures. Run ./build.sh native on a matching "
                    + "machine and place the artifact in dist/, or point VLX_AGENT_DIR to its directory.");
            return false;
        }

        String work = info.workDir + "/vlx-" + request.pid + "-" + System.currentTimeMillis();
        request.remoteWorkDir = work;
        String remoteAgent = work + "/" + info.agentLibraryName();
        String remoteHelper = work + "/vlx-attach.jar";
        String remoteJavaAgent = work + "/vlx-agent.jar";
        boolean attached = false;

        RemoteTransport.Result mkdir = transport.exec(List.of("mkdir", "-p", work));
        if (!mkdir.ok()) {
            err.println("Failed to create working directory " + work + " on target: " + mkdir.text());
            return false;
        }

        Path helperJar = null;
        Path tokenFile = null;
        String remoteToken = work + "/agent-token.txt";
        try {
            RemoteTransport.Result permissions = transport.exec(List.of("chmod", "700", work));
            if (!permissions.ok()) throw new IOException("Failed to secure remote working directory");
            java.util.regex.Matcher match = java.util.regex.Pattern.compile("(?:^|,)token=([^,]*)")
                    .matcher(request.agentOptions);
            if (match.find()) {
                String token = match.group(1);
                if (token.startsWith("@")) token = io.vlinx.profiler.protocol.TokenFiles.read(Path.of(token.substring(1)));
                tokenFile = io.vlinx.profiler.protocol.TokenFiles.create(Path.of(System.getProperty("java.io.tmpdir")), token);
                transport.copyIn(tokenFile, remoteToken);
                RemoteTransport.Result secure = transport.exec(List.of("chmod", "600", remoteToken));
                if (!secure.ok()) throw new IOException("Failed to secure remote token file");
                request.agentOptions = request.agentOptions.substring(0, match.start(1))
                        + "@" + remoteToken + request.agentOptions.substring(match.end(1));
            }
            out.println("Upload  " + localAgent.getFileName() + " -> " + remoteAgent);
            transport.copyIn(localAgent, remoteAgent);
            transport.exec(List.of("chmod", "755", remoteAgent));
            if (request.localJavaAgent != null) {
                out.println("Upload  " + request.localJavaAgent.getFileName() + " -> " + remoteJavaAgent);
                transport.copyIn(request.localJavaAgent, remoteJavaAgent);
                RemoteTransport.Result secureJava = transport.exec(List.of("chmod", "600", remoteJavaAgent));
                if (!secureJava.ok()) throw new IOException("Failed to secure remote Java agent file");
            }

            helperJar = Files.createTempFile("vlx-attach", ".jar");
            buildHelperJar(helperJar);
            transport.copyIn(helperJar, remoteHelper);

            if (request.livePort > 0) {
                request.liveTunnel = transport instanceof DockerTransport || transport instanceof KubernetesTransport
                        ? new ContainerRelay(transport, info.javaBinary, remoteHelper,
                                request.livePort, request.liveHost, request.livePort, true)
                        : transport.forwardRemoteToLocal(request.livePort, request.livePort);
            }
            out.println("Options " + io.vlinx.profiler.protocol.TokenFiles.redact(request.agentOptions));
            out.println("Exec    " + info.javaBinary + " -cp vlx-attach.jar ...");

            List<String> attachCommand = new ArrayList<>(helperJava(info.javaBinary, remoteHelper));
            attachCommand.addAll(List.of(RemoteAttachMain.class.getName(),
                    request.pid, remoteAgent, request.agentOptions));
            if (request.localJavaAgent != null) {
                attachCommand.add(remoteJavaAgent);
                if (request.javaAgentOptions != null) attachCommand.add(request.javaAgentOptions);
            }
            RemoteTransport.Result attach = transport.exec(attachCommand);
            String line = firstMarkerLine(attach);
            if (line.startsWith("VLX-OK")) {
                out.println();
                String detail = line.substring("VLX-OK".length()).trim();
                out.println(detail.isEmpty() ? "Attached." : "Attached. " + detail);
                attached = true;
                return true;
            }
            err.println();
            err.println("Attach failed: " + (line.isEmpty() ? attach.text()
                    : line.substring(line.indexOf(' ') + 1)));
            err.println();
            if (line.contains("was not loaded") && "linux".equals(info.os)) {
                printMemoryHint(transport, err);
            }
            printAttachHints(info, err);
            return false;
        } finally {
            if (tokenFile != null) Files.deleteIfExists(tokenFile);
            transport.exec(List.of("rm", "-f", remoteToken));
            if (helperJar != null) {
                Files.deleteIfExists(helperJar);
            }
            // Delete the helper JAR once finished. Do not delete the native agent library yet — the target
            // JVM still has it mapped, and unlinking it early can crash class metadata unloading during GC.
            // Leave it in the working directory for final post-session cleanup.
            if (!attached || request.liveTunnel == null) {
                if (request.liveTunnel != null) {
                    try { request.liveTunnel.close(); } catch (Exception ignored) { }
                }
                transport.exec(List.of("rm", "-f", remoteHelper));
            }
        }
    }

    /** Reports probe findings and returns {@code false} if any prerequisite fails. */
    private static boolean describeProbe(TargetProbe.Info info, String pid,
                                         PrintStream out, PrintStream err) {
        if (info.os.isEmpty()) {
            err.println("Connected to target, but could not determine its operating system. "
                    + "Verify that uname is available on the target (ultra-minimal containers may omit it).");
            return false;
        }
        out.println("System  " + info.os + " " + info.arch);

        if (info.javaBinary.isEmpty()) {
            err.println();
            err.println("Could not locate the java executable for PID " + pid + ".");
            err.println("Verify that this PID exists on the target. Container PIDs differ from host PIDs - "
                    + "use the PID inside the container namespace (for example, via docker exec <container> jps).");
            return false;
        }
        out.println("JVM     " + info.javaBinary
                + (info.javaMajor > 0 ? " (Java " + info.javaMajor + ")" : ""));

        if (info.javaMajor > 0 && info.javaMajor < 11) {
            err.println();
            err.println("Target JVM is Java " + info.javaMajor + ", but the agent requires Java 11 or later.");
            err.println("Older JVMs lack JVMTI capabilities required by this profiler agent.");
            return false;
        }

        if (info.workDir.isEmpty()) {
            err.println();
            err.println("Could not find a directory on the target that is both writable and executable.");
            err.println("Tried /tmp, /var/tmp, and /dev/shm. A common cause is mounting temporary directories with "
                    + "noexec - files can be written, but loading a shared library fails with Permission denied.");
            err.println("Fix: mount an executable volume into the container, or attach at JVM startup via -agentpath.");
            return false;
        }
        out.println("WorkDir " + info.workDir + " (verified writable and executable)");

        if (!info.processUser.isEmpty() && !info.currentUser.isEmpty() && !info.sameUser()) {
            err.println();
            err.println("User mismatch: target process runs as " + info.processUser
                    + ", while the remote session runs as " + info.currentUser + ".");
            err.println("JVM attach requires matching user identities. Reconnect as " + info.processUser
                    + ", or specify the user explicitly (for example, docker exec -u).");
            return false;
        }
        return true;
    }

    /** Selects a native agent library matching the target OS and architecture, or {@code null} if none matches. */
    static Path pickAgent(Path dir, TargetProbe.Info info) {
        if (dir == null) {
            return null;
        }
        // Prefer the architecture-suffixed filename first when artifacts for multiple architectures share one directory.
        String base = info.agentLibraryName();
        String withArch = base.replace(".", "-" + info.arch + ".");
        for (String name : new String[]{withArch, base}) {
            Path candidate = dir.resolve(name);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static List<String> listAgents(Path dir) {
        List<String> names = new ArrayList<>();
        if (dir == null || !Files.isDirectory(dir)) {
            names.add("(directory does not exist)");
            return names;
        }
        try (var stream = Files.list(dir)) {
            stream.map(p -> p.getFileName().toString())
                    .filter(n -> n.contains("vlxagent"))
                    .sorted()
                    .forEach(names::add);
        } catch (IOException ignored) {
            // Ignore listing errors; the caller's message already explains the missing library.
        }
        if (names.isEmpty()) {
            names.add("(none)");
        }
        return names;
    }

    /** Extracts the first status line starting with {@code VLX-OK} or {@code VLX-FAIL}, or an empty string if absent. */
    private static String firstMarkerLine(RemoteTransport.Result result) {
        for (String line : (result.stdout + "\n" + result.stderr).split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("VLX-OK") || trimmed.startsWith("VLX-FAIL")) {
                return trimmed;
            }
        }
        return "";
    }

    /**
     * Command prefix for launching a helper JVM on the target (shared by the attach helper and
     * container live-session relay).
     *
     * <p>The helper runs inside the same container as the profiled JVM and shares its cgroup memory
     * limit. With default ergonomic flags, a JVM reserves up to a quarter of the container limit for
     * heap plus C2 compiler threads (~40-50 MiB RSS). When the container is already near its limit
     * (for example, 242 MiB used out of 256 MiB), the target JVM's subsequent {@code dlopen} of the
     * native agent fails and HotSpot only reports {@code "was not loaded"}. Because the helper only
     * performs a single attach or relays a few streams, a small heap, Serial GC, and Tier 1 (C1)
     * compilation are sufficient. Unrecognized flags are ignored so older JDKs still start cleanly.
     */
    static List<String> helperJava(String javaBinary, String helperJar) {
        return List.of(javaBinary, "-XX:+IgnoreUnrecognizedVMOptions", "-Xms8m", "-Xmx32m", "-Xss512k",
                "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:CICompilerCount=1",
                "-XX:ReservedCodeCacheSize=16m", "-XX:MaxMetaspaceSize=64m", "-cp", helperJar);
    }

    /**
     * Checks cgroup memory usage when native library loading fails: near the limit, {@code dlopen}
     * can fail to allocate memory while HotSpot omits the underlying reason. Tries cgroup v2 then v1,
     * staying silent if unavailable.
     */
    private static void printMemoryHint(RemoteTransport transport, PrintStream err) {
        try {
            RemoteTransport.Result memory = transport.exec(List.of("sh", "-c",
                    "cat /sys/fs/cgroup/memory.current /sys/fs/cgroup/memory.max 2>/dev/null"
                            + " || cat /sys/fs/cgroup/memory/memory.usage_in_bytes"
                            + " /sys/fs/cgroup/memory/memory.limit_in_bytes 2>/dev/null"));
            String[] values = memory.stdout.trim().split("\\s+");
            if (values.length != 2 || !values[0].matches("\\d+") || !values[1].matches("\\d+")) return;
            long used = Long.parseLong(values[0]);
            long limit = Long.parseLong(values[1]);
            if (limit <= 0 || limit > (1L << 50) || used * 100 < limit * 85) return;
            err.printf("Target container memory usage is %d MiB / %d MiB limit (nearly full): loading the native "
                    + "agent requires additional memory; increase the container memory limit and retry.%n%n",
                    used >> 20, limit >> 20);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    private static void printAttachHints(TargetProbe.Info info, PrintStream err) {
        err.println("Common causes:");
        err.println("  The PID is incorrect or the target process has already exited");
        err.println("  The target JVM was started with -XX:+DisableAttachMechanism");
        err.println("  The target JVM was started with -XX:-EnableDynamicAgentLoading");
        if ("linux".equals(info.os)) {
            err.println("  The containerized JVM overrides -Djava.io.tmpdir, placing the attach socket "
                    + "outside the default directory");
        }
    }

    /** Packages the remote attach and relay helper classes into a standalone JAR. */
    static void buildHelperJar(Path jar) throws IOException {
        Manifest manifest = new Manifest();
        Attributes main = manifest.getMainAttributes();
        main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        main.put(Attributes.Name.MAIN_CLASS, RemoteAttachMain.class.getName());

        try (OutputStream file = Files.newOutputStream(jar);
             JarOutputStream out = new JarOutputStream(file, manifest)) {
            for (Class<?> klass : List.of(RemoteAttachMain.class, RemoteRelayMain.class)) {
                String entry = klass.getName().replace('.', '/') + ".class";
                try (var in = RemoteAttach.class.getClassLoader().getResourceAsStream(entry)) {
                    if (in == null) throw new IOException("Missing helper class resource: " + entry);
                    out.putNextEntry(new JarEntry(entry));
                    out.write(in.readAllBytes());
                    out.closeEntry();
                }
            }
        }
    }
}
