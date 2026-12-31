package io.vlinx.profiler.cli;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * CLI entry point.
 *
 * <p>The CLI is a first-class workflow alongside the Web UI. Production troubleshooting often
 * happens over an SSH terminal where opening a browser or copying large snapshot files is
 * impractical, and CI regression pipelines rely on scriptable commands with deterministic,
 * machine-readable output.
 */
public final class VlxCli {

    private VlxCli() {
    }


    /**
     * Wraps {@code stdout} and {@code stderr} in UTF-8 {@link PrintStream}s.
     *
     * <p>On Windows, the JVM defaults {@code System.out} to {@code stdout.encoding} (often a
     * legacy ANSI code page such as Cp1252), which irreversibly replaces non-ASCII characters
     * with {@code '?'}. Even when piping {@code vlx export} without {@code -o}, transcoding
     * through a legacy code page would corrupt UTF-8 symbols on {@code stdout}.
     *
     * <p>On macOS and Linux, {@code stdout.encoding} is already UTF-8, making this a no-op.
     * On Windows consoles not switched to code page 65001, redirected output remains valid UTF-8
     * rather than losing bytes to {@code '?'} substitution.
     */
    private static void useUtf8Console() {
        try {
            System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true,
                    StandardCharsets.UTF_8));
            System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true,
                    StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // Fall back to the default streams rather than aborting CLI startup.
        }
    }

    public static void main(String[] args) {
        useUtf8Console();
        if (args.length == 0 || isHelp(args[0])) {
            printUsage();
            System.exit(args.length == 0 ? 1 : 0);
        }

        String command = args[0];
        String[] rest = Arrays.copyOfRange(args, 1, args.length);

        try {
            switch (command) {
                case "info":
                    InfoCommand.run(rest);
                    break;
                case "hotspots":
                    HotSpotsCommand.run(rest);
                    break;
                case "instrument":
                    InstrumentCommand.run(rest);
                    break;
                case "call-tracer":
                    CallTracerCommand.run(rest);
                    break;
                case "complexity":
                    ComplexityCommand.run(rest);
                    break;
                case "probe-details":
                    ProbeDetailsCommand.run(rest);
                    break;
                case "trace":
                    TraceCommand.run(rest);
                    break;
                case "vthreads":
                    VirtualThreadsCommand.run(rest);
                    break;
                case "heap":
                    HeapCommand.run(rest);
                    break;
                case "flame":
                    FlameCommand.run(rest);
                    break;
                case "compare":
                    CompareCommand.run(rest);
                    break;
                case "attach":
                    AttachCommand.run(rest);
                    break;
                case "enable":
                    EnableCommand.run(rest);
                    break;
                case "control":
                    ControlCommand.run(rest);
                    break;
                case "dump":
                    DumpCommand.run(rest);
                    break;
                case "analyze":
                    AnalyzeCommand.run(rest);
                    break;
                case "diagnose":
                    DiagnoseCommand.run(rest);
                    break;
                case "export":
                    ExportCommand.run(rest);
                    break;
                case "convert":
                    ConvertCommand.run(rest);
                    break;
                default:
                    System.err.println("Unknown command: " + command);
                    printUsage();
                    System.exit(1);
            }
        } catch (Exception e) {
            System.err.println("Execution failed: " + e.getMessage());
            if (System.getenv("VLX_DEBUG") != null) {
                e.printStackTrace(System.err);
            }
            System.exit(1);
        }
    }

    private static boolean isHelp(String arg) {
        return "-h".equals(arg) || "--help".equals(arg) || "help".equals(arg);
    }

    private static void printUsage() {
        System.out.println("""
                vprof - VlxProfiler JVM Profiler CLI

                Usage: vprof <command> [arguments]

                Inspect Snapshots
                  info <snapshot>               Overview of recorded sections and event counts
                  hotspots <snapshot> [-n num]  CPU Hot Spots sorted by self time
                  heap <snapshot> [-n num]      Top memory consumers in the heap
                  instrument <snapshot> [-n num] Exact method invocation table from instrumentation mode
                  instrument <snapshot> --tune  Recommend high-overhead classes to exclude from instrumentation
                  call-tracer <snapshot> [opts] Per-invocation Call Tracer events, status, and JSON export
                  complexity <snapshot> --json  Empirical Complexity Analysis fit, samples, and quality metrics
                  probe-details <snapshot> [opts] Query and analyze gRPC call lifecycles and class-loading details
                  trace <snapshot> [-n num]     Request Tracing overview for a snapshot
                  trace <snapshot> --id <id>    Show every local span of a single trace
                  trace <snapA> <snapB>         Correlate traces shared across two communicating processes
                  vthreads <snapshot> [-n num]  Virtual threads: mounted/unmounted durations, mount counts,
                                                and CPU samples (--sort cpu|mounted|unmounted|mounts;
                                                mount durations require vthreadmount=true during capture)
                  flame <snapshot> [-o file]    Export Flame Graph in folded-stack format
                  analyze <snapshot>            Precompute and persist the heap Dominator Tree index

                Automated Diagnosis
                  diagnose <snapshot> [--heap]  Detect monitor contention, GC pressure, N+1 queries, and
                                                thread-pool starvation; add --heap for Leak Suspects and
                                                heap Inspections, each with explicit criteria and evidence

                Scriptable Export
                  export <snapshot> --view <view>  Export a view directly without starting a server or UI

                Export Views
                  biggest-objects               Biggest objects by Retained Size                 CSV
                  class-histogram               Class histogram by Shallow Size                  CSV
                  hotspots                      CPU Hot Spots by self time                       CSV
                  call-tree                     Flattened Call Tree with parent row IDs          CSV
                  monitors                      Monitor contention aggregated by monitor class   CSV
                  flame                         Flame Graph                                      SVG / collapsed

                  Every CSV view also supports XML (for CI baseline comparisons) and standalone
                  single-file HTML (with zero external dependencies).

                Export Options
                  -o <file>                     Output file path (defaults to stdout for piping)
                  --format <fmt>                csv, xml, html, svg, or collapsed (default depends on view)
                  -n <num>                      Maximum rows to export (default 200; 0 for all)
                  --width <px>                  SVG canvas width (default 1200)
                  --min-width <pct>             Minimum frame width percentage in SVG (default 0.1)
                  Exit codes: 0 success, 1 usage, 2 unreadable snapshot, 3 no view data, 4 write failure

                Compare Snapshots
                  compare <before> <after> [opts]  Compare before/after snapshots to spot regressions

                Compare Options
                  --view <view>                 hotspots (default), alloc-hotspots, objects,
                                                calltree, alloc-tree, probe-hotspots,
                                                probe-tree, telemetry
                  -n <num>                      Maximum rows to display (default 20)
                  --min <threshold>             Minimum delta to expand Call Tree branches (default 1ms)
                  --probe <name>                Filter probe-hotspots to one probe (e.g. jdbc)
                  --split <endpoint>            Filter probe-hotspots to calls under one entry endpoint
                  --measure <metric>            Telemetry summary metric per series:
                                                last (default), max, min, avg, first
                  The telemetry view accepts three or more snapshots across a series of runs.
                  probe-hotspots compares invocation counts and time per normalized SQL/target;
                  probe-tree compares two levels: entry endpoints and downstream probe targets.

                Convert External Recordings
                  convert <file> [opts]         Convert HPROF, OpenJ9 PHD, or JFR files to .vlxsnap
                                                .hprof (jmap / jcmd) -> heap snapshot
                                                .phd (OpenJ9 -Xdump:heap) -> heap snapshot
                                                .jfr (-XX:StartFlightRecording) -> CPU, alloc, GC, telemetries

                Convert Options
                  -o <path>                     Output path (defaults to same directory/stem with .vlxsnap)
                  --oop-size <4|8>              HPROF object pointer size in bytes (auto-detected by default)
                  --no-class-refs               HPROF/PHD: omit synthetic instance-to-class reference edges
                  --no-orphan-roots             PHD: use only class objects as roots instead of promoting
                                                unreferenced objects (PHD does not record explicit GC roots)
                  --sample-period-ms <ms>       JFR fallback sampling period when absent from recording metadata
                  --list-dropped                JFR: list all unsupported event types instead of top counts only

                Live & Dynamic Attach
                  attach <pid> [opts]           Attach agent to a running JVM and record for a fixed duration
                  attach --option <k=v>         Repeatable native agent options (e.g. mode, instrfilter)
                         --java-agent <jar>     Load Java probe agent after native attach (uploaded if remote)
                         --java-option <k=v>    Repeatable Java agent options (requires --java-agent)
                  enable <pid> [opts]           Attach agent to record continuously until JVM exit
                  control <pid> [cmd]           Send trigger commands to an attached JVM (list, start, stop, save)
                  dump <pid> [opts]             Trigger a heap dump without attaching the profiling agent

                Attach Options
                  --duration <dur>              Recording duration, e.g. 30s, 2m (default 30s)
                  --output <path>               Output snapshot path (default ./vlx-<pid>.vlxsnap)
                  --sampler <signal|jvmti>      CPU sampler (default: jvmti on Windows, signal elsewhere)
                  --interval <dur>              Sampling interval (default 10ms)
                  --alloc                       Enable allocation recording
                  --monitors                    Enable monitor contention recording
                  --heap                        Capture a heap snapshot when recording finishes
                  --server <host:port>          Stream a Live Session to an analysis server instead of saving a file
                  --token-file <path>           Token file path printed by the analysis server on startup

                Remote & Container Attach (choose at most one; defaults to local machine)
                  --host <user@host>            Attach over SSH
                  --ssh-port <port>             Custom SSH port (defaults to SSH config)
                  --docker <container>          Attach via docker exec
                  --podman <container>          Attach via podman exec
                  --pod <name>                  Attach via kubectl exec
                  --namespace <ns>              Kubernetes namespace for --pod
                  --container <name>            Target container name inside a multi-container Pod
                  --pull [path]                 Wait for recording completion and pull the snapshot locally

                PIDs are always in the target namespace (for containers, run 'docker exec <container> jps'
                rather than using host PIDs).

                Nothing needs to be pre-installed on the target: the native agent library and a tiny
                attach helper are uploaded on demand and cleaned up afterwards using the target JVM's java.

                Run 'vprof <command> --help' for detailed command help.

                Examples
                  vprof convert heap.hprof
                  vprof convert heap.20260903.phd -o app.vlxsnap
                  vprof convert recording.jfr -o app.vlxsnap
                  vprof attach 12345 --duration 1m --alloc --heap
                  vprof attach 1234 --host deploy@box --duration 2m --pull
                  vprof attach 1 --docker web-1 --pull ./web.vlxsnap
                  vprof attach 1 --pod orders-7f9 --namespace prod --pull
                  vprof attach 1234 --host deploy@box --server 127.0.0.1:19871 --token-file <token-file>
                  vprof enable 12345 --alloc
                  vprof control 12345 list
                  vprof dump 12345 -o heap.hprof
                  vprof analyze ./vlx-12345.vlxsnap
                  vprof diagnose ./vlx-12345.vlxsnap
                  vprof diagnose ./vlx-12345.vlxsnap --heap
                  vprof hotspots ./vlx-12345.vlxsnap -n 20
                  vprof flame ./vlx-12345.vlxsnap -o flame.txt
                  vprof compare before.vlxsnap after.vlxsnap --view hotspots
                  vprof compare v1.vlxsnap v2.vlxsnap v3.vlxsnap --view telemetry
                  vprof compare before.vlxsnap after.vlxsnap --view probe-hotspots --probe jdbc
                  vprof export ./vlx-12345.vlxsnap --view biggest-objects -o objects.csv
                  vprof export ./vlx-12345.vlxsnap --view flame -o flame.svg
                  vprof export ./vlx-12345.vlxsnap --view hotspots --format html -o hotspots.html
                """);
    }

    /** Returns the value following {@code name} in {@code args}, or {@code defaultValue} if absent. */
    static String option(String[] args, String name, String defaultValue) {
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals(name)) {
                return args[i + 1];
            }
        }
        return defaultValue;
    }

    /** Returns {@code true} if boolean flag {@code name} is present in {@code args}. */
    static boolean flag(String[] args, String name) {
        for (String arg : args) {
            if (arg.equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the first non-option positional argument (typically a file path or PID).
     *
     * <p><b>All value-taking options must be listed in {@code valueOptions}</b>; otherwise an
     * invocation like {@code vlx convert -o out.vlxsnap in.jfr} would mistake {@code out.vlxsnap}
     * for the positional input file.
     *
     * @param valueOptions option flags that consume a following argument, e.g. {@code "-o"}, {@code "-n"}
     */
    static String positional(String[] args, String... valueOptions) {
        java.util.Set<String> takesValue = new java.util.HashSet<>(
                java.util.Arrays.asList(valueOptions));
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("-")) {
                // Skip the value consumed by this option so it is not mistaken for a positional arg
                if (takesValue.contains(arg)) {
                    i++;
                }
                continue;
            }
            return arg;
        }
        return null;
    }

    /** Formats a byte count using human-readable binary units. */
    static String humanBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format("%.1f MB", bytes / (1024.0 * 1024));
        }
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    /** Formats a nanosecond duration using human-readable time units. */
    static String humanNanos(long nanos) {
        if (nanos < 1000) {
            return nanos + " ns";
        }
        if (nanos < 1000_000) {
            return String.format("%.1f µs", nanos / 1000.0);
        }
        if (nanos < 1000_000_000L) {
            return String.format("%.1f ms", nanos / 1000_000.0);
        }
        return String.format("%.2f s", nanos / 1000_000_000.0);
    }
}
