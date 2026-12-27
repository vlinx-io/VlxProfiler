package io.vlinx.profiler.cli.remote;

/**
 * Standalone helper executed on the target machine or container to attach the agent (compiled for Java 11).
 *
 * <p>Packaged into a small helper JAR, uploaded to the target, and executed using <b>the target
 * JVM's own {@code java} binary</b> (resolved via {@code /proc/<pid>/exe}). Running with the
 * target's own Java binary avoids requiring extra tools on the target and prevents version or
 * attach-protocol mismatches when multiple JDKs exist in the same image.
 *
 * <p><b>Why not {@code jcmd JVMTI.agent_load}?</b> {@code jcmd} splits comma-separated option
 * strings during argument parsing, so the agent receives only the first key-value pair. Verified
 * on Windows, this is built into {@code jcmd}'s parser rather than a quoting issue.
 *
 * <p>Output is always emitted as a single status line prefixed with {@code VLX-OK ...} or
 * {@code VLX-FAIL ...} so the caller does not rely on exit codes that {@code ssh} or
 * {@code docker exec} might mask with their own transport status.
 */
public final class RemoteAttachMain {

    private RemoteAttachMain() {
    }

    public static void main(String[] args) {
        if (args.length < 3 || args.length > 5) {
            System.out.println("VLX-FAIL Usage: <pid> <native-agent-path> <agent-options> [java-agent-jar] [java-agent-options]");
            System.exit(2);
            return;
        }
        String pid = args[0];
        String agentPath = args[1];
        String options = args[2];

        Object vm = null;
        try {
            // Reflectively invoke com.sun.tools.attach. Direct imports would fail with an opaque
            // NoClassDefFoundError during class loading on JRE-only images lacking the jdk.attach module.
            Class<?> vmClass = Class.forName("com.sun.tools.attach.VirtualMachine");
            vm = vmClass.getMethod("attach", String.class).invoke(null, pid);
            vmClass.getMethod("loadAgentPath", String.class, String.class)
                    .invoke(vm, agentPath, options);
            if (args.length > 3) {
                // The Java-side collector depends on the native bridge, so load it after native initialization.
                String javaOptions = args.length > 4 ? args[4] : options;
                vmClass.getMethod("loadAgent", String.class, String.class).invoke(vm, args[3], javaOptions);
            }
            System.out.println("VLX-OK Attached to PID " + pid);
        } catch (ClassNotFoundException e) {
            System.out.println("VLX-FAIL Target Java runtime lacks the Attach API (missing jdk.attach module). "
                    + "This is likely a JRE-only minimal image, whereas dynamic attach requires a JDK. "
                    + "Use a JDK image or attach at JVM startup with -agentpath");
            System.exit(3);
        } catch (Throwable t) {
            Throwable cause = t.getCause() == null ? t : t.getCause();
            // Collapse multi-line messages onto one line: HotSpot puts the underlying dlopen error on the
            // second line (after "... was not loaded."), and the caller reads only the VLX-FAIL marker line.
            String message = String.valueOf(cause.getMessage()).strip().replaceAll("\\s*\\R\\s*", " | ");
            System.out.println("VLX-FAIL " + cause.getClass().getSimpleName() + ": " + message);
            System.exit(1);
        } finally {
            if (vm != null) {
                try {
                    vm.getClass().getMethod("detach").invoke(vm);
                } catch (Throwable ignored) {
                    // Agent loading already succeeded; ignore detach errors.
                }
            }
        }
    }
}
