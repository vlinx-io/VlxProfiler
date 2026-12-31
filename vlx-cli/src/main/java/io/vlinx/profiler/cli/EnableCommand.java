package io.vlinx.profiler.cli;

import com.sun.tools.attach.VirtualMachine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Attach the native agent to a running JVM and leave it recording continuously without waiting.
 *
 * <p>Differs from {@code attach} in one way: {@code attach} records for a fixed duration, stops
 * automatically, and writes the snapshot immediately, whereas {@code enable} keeps recording until
 * JVM exit. Snapshots can be saved earlier via configured triggers or {@code vlx control}.
 *
 * <p>Intended for intermittent production stalls where attaching after the fact for 30 seconds
 * misses the event: attach the agent ahead of time and let a trigger or external control save
 * the snapshot when the anomaly occurs.
 *
 * <p>Uses dynamic JVMTI attach with the same OS/JVM constraints as {@link AttachCommand}.
 */
final class EnableCommand {

    private EnableCommand() {
    }

    static void run(String[] args) throws Exception {
        if (VlxCli.flag(args, "-h") || VlxCli.flag(args, "--help")) {
            printUsage();
            return;
        }
        String pid = VlxCli.positional(args, "--delay", "--interval", "--log", "--output", "--sampler",
                "--trigger", "--option");
        if (pid == null) {
            System.err.println("Missing target PID. Run jps or jcmd -l to list running JVMs.");
            printUsage();
            System.exit(1);
        }

        Path agent = AgentLibrary.locate();
        if (agent == null) {
            AgentLibrary.printMissingLibrary(System.err);
            System.exit(1);
        }

        String bad = commaInside(args);
        if (bad != null) {
            System.err.println("Option value contains a comma: " + bad);
            System.err.println("Agent options are comma-delimited, so embedded commas split the argument. "
                    + "Use semicolons as field separators inside trigger definitions.");
            System.exit(1);
        }

        String output = VlxCli.option(args, "--output", "./vlx-" + pid + ".vlxsnap");
        Path outputPath = Path.of(output).toAbsolutePath();

        List<String> options = new ArrayList<>();
        // Omitting duration tells the agent to record until JVM exit, distinguishing enable from attach.
        options.add("output=" + outputPath);
        options.add("sampler=" + VlxCli.option(args, "--sampler", AgentLibrary.defaultSampler()));
        options.add("interval=" + VlxCli.option(args, "--interval", "10ms"));
        String delay = VlxCli.option(args, "--delay", null);
        if (delay != null) {
            options.add("delay=" + delay);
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
        options.add("log=" + VlxCli.option(args, "--log", "info"));
        for (String trigger : repeated(args, "--trigger")) {
            options.add("trigger=" + trigger);
        }
        for (String extra : repeated(args, "--option")) {
            options.add(extra);
        }

        String optionString = String.join(",", options);
        int triggerCount = repeated(args, "--trigger").size();

        System.out.println("Attaching to process " + pid);
        System.out.println("Agent     " + agent);
        System.out.println("Options   " + optionString);

        VirtualMachine vm = null;
        try {
            vm = VirtualMachine.attach(pid);
            vm.loadAgentPath(agent.toString(), optionString);
            System.out.println();
            System.out.println("Attached. Recording continuously until process exit; exit snapshot path:");
            System.out.println("  " + outputPath);
            System.out.println();
            if (triggerCount > 0) {
                System.out.println("Configured " + triggerCount + " trigger(s). Inspect controllable triggers with:");
                System.out.println("  vprof control " + pid + " list");
            } else {
                System.out.println("No triggers configured, so the snapshot will only be written on process exit.");
                System.out.println("To save snapshots while the JVM is running, configure a save trigger "
                        + "(see vprof enable --help).");
            }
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

    /** Collect all values supplied for a repeatable option. */
    private static List<String> repeated(String[] args, String name) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals(name)) {
                values.add(args[i + 1]);
            }
        }
        return values;
    }

    /**
     * Check whether any {@code --trigger} or {@code --option} value contains a comma.
     *
     * <p>Because the JVMTI agent option string is comma-delimited, an accidental comma inside a
     * trigger definition splits it into two malformed agent arguments and produces a confusing
     * "unknown option" error inside the target JVM.
     */
    private static String commaInside(String[] args) {
        List<String> values = new ArrayList<>(repeated(args, "--trigger"));
        values.addAll(repeated(args, "--option"));
        for (String value : values) {
            if (value.indexOf(',') >= 0) {
                return value;
            }
        }
        return null;
    }

    private static void printUsage() {
        System.out.println("""
                Attach the profiling agent to a running JVM and record until process exit.

                Usage: vprof enable <pid> [options]

                Options
                  --output <path>       Snapshot path on exit (default: ./vlx-<pid>.vlxsnap)
                  --sampler <kind>      signal or jvmti (default: platform default)
                  --interval <duration> Sampling interval (default: 10ms)
                  --delay <duration>    Wait before starting recording after attach
                  --alloc               Also record allocation samples
                  --monitors            Also record monitor contention events
                  --heap                Capture a heap snapshot on process exit
                  --trigger <spec>      Add a trigger rule (repeatable; syntax below)
                  --option <key=value>  Pass a raw option directly to the agent (repeatable)
                  --log <level>         Agent log level (default: info)

                Trigger syntax
                  Separate fields with semicolons and multiple actions with '|'. Do not use commas
                  because the agent option string itself is comma-delimited:
                  name=heap-high;on=heapUsage>80%;interval=2s;limit=1;do=heapDump

                Difference from attach
                  attach records for a fixed duration, stops, and writes the snapshot immediately;
                  enable records continuously and writes the snapshot on process exit (or on trigger).

                Once loaded, a JVMTI agent cannot be unloaded. Re-attaching to the same JVM resets
                its time base and collectors, starting an independent recording segment.

                Examples
                  vprof enable 12345 --alloc --monitors
                  vprof enable 12345 --trigger 'name=save;on=methodCall;method=vlx.control.save;do=saveSnapshot(<path>)'
                """);
    }
}
