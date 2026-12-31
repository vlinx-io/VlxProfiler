package io.vlinx.profiler.cli;

import com.sun.tools.attach.VirtualMachine;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * Sends a one-shot control command to a running profiled JVM (start recording, stop recording,
 * or save a snapshot).
 *
 * <h2>How Commands Are Delivered</h2>
 *
 * <p>The in-process agent opens no listening port and polls no external config files to avoid
 * exposing an extra attack surface on production JVMs. Instead, commands are delivered via
 * JVMTI dynamic attach by loading a tiny one-shot {@code ControlAgent} that executes once,
 * writes its result file, and returns.
 *
 * <h2>Where Allowed Actions Come From</h2>
 *
 * <p><b>Allowed actions are fixed when the agent is configured, not supplied ad hoc by this
 * command.</b> Each configured {@code methodCall} Trigger defines a named command and its
 * action (start recording, stop recording, save snapshot, or capture heap dump). This command
 * simply fires one of those pre-registered triggers immediately.
 *
 * <p>Restricting actions to pre-configured triggers prevents arbitrary file-write paths from
 * being injected externally at runtime.
 *
 * <pre>
 *   vlx enable 12345 --trigger 'name=save;on=methodCall;method=vlx.control.save;do=saveSnapshot(/data/a.vlxsnap)'
 *   vlx control 12345 list      # list available trigger commands
 *   vlx control 12345 save      # fire the "save" trigger
 * </pre>
 */
final class ControlCommand {

    private ControlCommand() {
    }

    /** Classes bundled into the injected control JAR; update if either class is renamed. */
    private static final String[] CLASS_ENTRIES = {
            "io/vlinx/profiler/cli/control/ControlAgent.class",
            "io/vlinx/profiler/agent/trigger/MethodTriggerNative.class",
    };

    private static final String AGENT_CLASS = "io.vlinx.profiler.cli.control.ControlAgent";

    static void run(String[] args) throws Exception {
        if (args.length == 0 || VlxCli.flag(args, "-h") || VlxCli.flag(args, "--help")) {
            printUsage();
            System.exit(args.length == 0 ? 1 : 0);
        }
        List<String> words = positionals(args);
        if (words.isEmpty()) {
            System.err.println("Target PID is required. Use jps or jcmd -l to list running JVMs.");
            printUsage();
            System.exit(1);
        }
        String pid = words.get(0);
        String index = VlxCli.option(args, "--index", null);
        String action = words.size() > 1 ? words.get(1) : (index == null ? "list" : null);
        boolean listing = "list".equals(action);

        StringBuilder agentArgs = new StringBuilder(128);
        Path work = Files.createTempDirectory(controlDirectory(), "pid" + pid + "-");
        Path jar = work.resolve("vlx-control-agent.jar");
        Path result = work.resolve("result.txt");
        try {
            buildAgentJar(jar);
            agentArgs.append("result=").append(result);
            if (!listing) {
                agentArgs.append(";op=fire");
                if (index != null) {
                    agentArgs.append(";index=").append(index);
                } else {
                    agentArgs.append(";name=").append(action);
                }
            }
            agentArgs.append(";from=").append(ProcessHandle.current().pid());

            VirtualMachine vm = null;
            try {
                vm = VirtualMachine.attach(pid);
                vm.loadAgent(jar.toString(), agentArgs.toString());
            } catch (Exception e) {
                System.err.println("Failed to attach to process " + pid + ": " + e.getMessage());
                System.err.println();
                AgentLibrary.printAttachHints(System.err);
                System.err.println("  Target JVM was started with -XX:-EnableDynamicAgentLoading");
                System.exit(1);
            } finally {
                if (vm != null) {
                    vm.detach();
                }
            }

            if (!Files.isReadable(result)) {
                System.err.println("Control agent loaded, but the target process produced no response. "
                        + "Check the target JVM logs for details.");
                System.exit(1);
            }
            int code = report(Files.readString(result, StandardCharsets.UTF_8), pid, listing,
                    System.out, System.err);
            if (code != 0) {
                System.exit(code);
            }
        } finally {
            deleteQuietly(result);
            deleteQuietly(jar);
            deleteQuietly(work);
        }
    }

    /**
     * Formats the key-value result file written by {@code ControlAgent} for CLI output.
     *
     * <p>The result file uses plain {@code <tag> <value>} lines so formatting concerns stay in
     * the CLI rather than inside code injected into the target JVM.
     */
    static int report(String text, String pid, boolean listing, PrintStream out, PrintStream err) {
        boolean ok = false;
        String message = null;
        String fired = null;
        List<String> triggers = new ArrayList<>();
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("status ")) {
                ok = "ok".equals(trimmed.substring(7).trim());
            } else if (trimmed.startsWith("message ")) {
                message = trimmed.substring(8).trim();
            } else if (trimmed.startsWith("trigger ")) {
                triggers.add(trimmed.substring(8).trim());
            } else if (trimmed.startsWith("fired ")) {
                fired = trimmed.substring(6).trim();
            }
        }

        if (!ok) {
            err.println(message == null ? "Control command failed" : message);
            if (!triggers.isEmpty()) {
                err.println();
                printTriggers(triggers, pid, err);
            }
            return 1;
        }
        if (listing) {
            if (triggers.isEmpty()) {
                out.println("No external control triggers are configured in process " + pid + ".");
                return 0;
            }
            out.println("Available control commands in process " + pid + ":");
            out.println();
            printTriggers(triggers, pid, out);
            return 0;
        }
        String name = fired == null ? "" : fired;
        int space = name.indexOf(' ');
        String method = space > 0 ? name.substring(space + 1) : name;
        out.println("Process " + pid + " fired trigger: " + method);
        out.println("Check the target JVM logs for details on the executed trigger action.");
        return 0;
    }

    private static void printTriggers(List<String> triggers, String pid, PrintStream out) {
        out.printf("  %-6s%-18s%s%n", "Index", "Command", "Target Method");
        String first = null;
        for (String trigger : triggers) {
            int space = trigger.indexOf(' ');
            String index = space > 0 ? trigger.substring(0, space) : trigger;
            String method = space > 0 ? trigger.substring(space + 1) : "";
            String shortName = shortName(method);
            if (first == null) {
                first = shortName;
            }
            out.printf("  %-6s%-18s%s%n", index, shortName, method);
        }
        if (first != null && !first.isEmpty()) {
            out.println();
            out.println("Run: vprof control " + pid + " " + first);
        }
    }

    private static String shortName(String method) {
        int dot = method.lastIndexOf('.');
        return dot >= 0 ? method.substring(dot + 1) : method;
    }

    // ---------------- Injected Control JAR ----------------

    /**
     * Assembles a minimal two-class agent JAR on the fly from resources already packaged
     * inside {@code vlx-cli}, avoiding a separate companion JAR file that could go missing
     * in deployments.
     */
    private static void buildAgentJar(Path jar) throws IOException {
        Manifest manifest = new Manifest();
        Attributes main = manifest.getMainAttributes();
        main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        main.putValue("Agent-Class", AGENT_CLASS);
        main.putValue("Can-Redefine-Classes", "false");
        main.putValue("Can-Retransform-Classes", "false");

        try (OutputStream file = Files.newOutputStream(jar);
             JarOutputStream out = new JarOutputStream(file, manifest)) {
            for (String entry : CLASS_ENTRIES) {
                byte[] bytes = readClass(entry);
                out.putNextEntry(new JarEntry(entry));
                out.write(bytes);
                out.closeEntry();
            }
        }
    }

    private static byte[] readClass(String resource) throws IOException {
        ClassLoader loader = ControlCommand.class.getClassLoader();
        try (InputStream in = loader == null
                ? ClassLoader.getSystemResourceAsStream(resource)
                : loader.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("Missing required resource " + resource
                        + " in vlx-cli JAR for control injection");
            }
            return in.readAllBytes();
        }
    }

    /**
     * Returns the directory used for the temporary control JAR and result file.
     *
     * <p>Uses {@code ~/.vlx/control} rather than the system temp directory because the target
     * JVM may use an isolated {@code java.io.tmpdir} or a {@code noexec} {@code /tmp} mount,
     * whereas both processes share the user's home directory under same-user attach rules.
     */
    private static Path controlDirectory() throws IOException {
        Path dir = Path.of(System.getProperty("user.home"), ".vlx", "control");
        Files.createDirectories(dir);
        return dir;
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Each invocation creates a fresh per-run directory, so leftover files cannot affect future runs.
        }
    }

    private static List<String> positionals(String[] args) {
        List<String> words = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if ("--index".equals(args[i])) {
                i++;
                continue;
            }
            if (!args[i].startsWith("-")) {
                words.add(args[i]);
            }
        }
        return words;
    }

    private static void printUsage() {
        System.out.println("""
                Send a control command to a running profiled JVM (start, stop, or save snapshot).

                Usage: vprof control <pid> [command] [options]

                Commands
                  list            List available control triggers in the target process (default)
                  <name>          Fire the trigger matching <name>

                Options
                  --index <n>     Fire a trigger by its numeric index from `list`

                How Control Commands Are Configured
                  Each `methodCall` trigger configured when attaching the agent defines a command
                  whose short name is the target method name and whose action is startRecording,
                  stopRecording, saveSnapshot, or heapDump:

                  vprof enable 12345 \\
                      --trigger 'name=save;on=methodCall;method=vlx.control.save;do=saveSnapshot(<path>)' \\
                      --trigger 'name=stop;on=methodCall;method=vlx.control.stop;do=stopRecording'
                  vprof control 12345 list
                  vprof control 12345 save

                Delivery Mechanism
                  Uses JVMTI dynamic attach to run a one-shot helper inside the target JVM without
                  opening any network port.

                  Note: JDK 21+ logs a dynamic agent loading warning unless -XX:+EnableDynamicAgentLoading
                  is set; attach will fail if -XX:-EnableDynamicAgentLoading is enabled on the target JVM.

                Examples
                  vprof control 12345
                  vprof control 12345 save
                  vprof control 12345 --index 1
                """);
    }
}
