package io.vlinx.profiler.cli;

import com.sun.tools.attach.VirtualMachine;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Capture an HPROF heap dump without loading the vlx native agent into the target JVM.
 *
 * <p>Uses the built-in HotSpot diagnostic MBean ({@code com.sun.management:type=HotSpotDiagnostic}
 * {@code dumpHeap}), producing the exact same standard HPROF file as {@code jmap} or {@code jcmd}.
 * Convert the resulting dump with {@code vlx convert} to inspect it as a snapshot.
 *
 * <p><b>Why avoid loading the agent</b>: once a native agent is loaded into a production JVM, it
 * remains loaded for the lifetime of the process. When you only want to inspect current heap
 * occupancy, invoking the built-in diagnostic MBean leaves nothing behind in the target process.
 *
 * <p><b>Runtime cost</b>: by default only live objects are dumped, which triggers a Full GC first
 * and can pause large heaps for several seconds; the HPROF file size scales with live heap bytes.
 *
 * <p>Connects via {@link VirtualMachine#startLocalManagementAgent()}, which starts the JVM's own
 * local management connector bound strictly to loopback.
 */
final class DumpCommand {

    private DumpCommand() {
    }

    /** Standard HotSpot diagnostic MBean name present on all HotSpot-derived JVMs. */
    private static final String DIAGNOSTIC_MBEAN = "com.sun.management:type=HotSpotDiagnostic";

    static void run(String[] args) throws Exception {
        if (VlxCli.flag(args, "-h") || VlxCli.flag(args, "--help")) {
            printUsage();
            return;
        }
        String pid = VlxCli.positional(args, "-o", "--output");
        if (pid == null) {
            System.err.println("Missing target PID. Run jps or jcmd -l to list running JVMs.");
            printUsage();
            System.exit(1);
        }

        String output = VlxCli.option(args, "-o", VlxCli.option(args, "--output",
                "./heap-" + pid + ".hprof"));
        // Resolve to an absolute path: the target JVM writes the file itself, and its working
        // directory is usually different from the caller's shell directory.
        Path file = Path.of(output).toAbsolutePath().normalize();
        if (Files.exists(file)) {
            System.err.println("Output file already exists: " + file);
            System.err.println("The JVM dumpHeap MBean will not overwrite an existing file; "
                    + "choose another path or remove it first.");
            System.exit(1);
        }
        Path parent = file.getParent();
        if (parent != null && !Files.isDirectory(parent)) {
            System.err.println("Directory does not exist: " + parent);
            System.exit(1);
        }
        boolean liveOnly = !VlxCli.flag(args, "--all");

        System.out.println("Connecting to process " + pid);
        System.out.println("Scope     " + (liveOnly ? "live objects only (triggers a Full GC before dumping)"
                : "all heap objects, including uncollected garbage"));
        System.out.println("Output    " + file);

        VirtualMachine vm = null;
        try {
            vm = VirtualMachine.attach(pid);
            String url = vm.startLocalManagementAgent();
            long begin = System.nanoTime();
            try (JMXConnector connector = JMXConnectorFactory.connect(new JMXServiceURL(url))) {
                MBeanServerConnection mbeans = connector.getMBeanServerConnection();
                mbeans.invoke(new ObjectName(DIAGNOSTIC_MBEAN), "dumpHeap",
                        new Object[]{file.toString(), liveOnly},
                        new String[]{"java.lang.String", "boolean"});
            }
            long millis = (System.nanoTime() - begin) / 1_000_000;
            long size = Files.exists(file) ? Files.size(file) : 0;
            System.out.println();
            System.out.println("Heap dump completed in " + millis + " ms, "
                    + VlxCli.humanBytes(size));
            System.out.println("Next steps:");
            System.out.println("  vprof convert " + file);
            System.out.println("  vprof heap " + stripExtension(file) + ".vlxsnap");
        } catch (Exception e) {
            System.err.println();
            System.err.println("Heap dump failed: " + describe(e));
            System.err.println();
            AgentLibrary.printAttachHints(System.err);
            System.err.println("  Target JVM disables dynamic agent/management loading "
                    + "(e.g. -XX:-EnableDynamicAgentLoading)");
            throw e;
        } finally {
            if (vm != null) {
                vm.detach();
            }
        }
    }

    private static String stripExtension(Path file) {
        String name = file.toString();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String describe(Throwable e) {
        // JMX wraps remote exceptions twice; printing the outer exception only yields
        // "javax.management.MBeanException" without the actual failure cause.
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return message == null || message.isBlank()
                ? root.getClass().getName() : root.getClass().getSimpleName() + ": " + message;
    }

    private static void printUsage() {
        System.out.println("""
                Capture an HPROF heap dump without loading the vlx native agent.

                Usage: vprof dump <pid> [options]

                Options
                  -o, --output <path>   Output HPROF file path (default: ./heap-<pid>.hprof)
                  --all                 Include uncollected garbage objects (default: live objects only)

                Produces a standard HPROF dump identical to jmap or jcmd.
                Convert it with 'vprof convert' to analyze it with heap, export, or compare.

                By default only live objects are dumped, which triggers a Full GC first and may pause
                large heaps for several seconds. Pass --all to skip the Full GC at the cost of
                including unreachable objects awaiting collection.

                Examples
                  vprof dump 12345
                  vprof dump 12345 -o /data/heap.hprof --all
                """);
    }
}
