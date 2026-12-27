package io.vlinx.profiler.maven;

import io.vlinx.profiler.gate.AgentFiles;
import io.vlinx.profiler.gate.CaptureSpec;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

/**
 * Attaches the profiler agent to the forked test JVM so it writes a snapshot when tests complete.
 *
 * <p>Follows the same mechanism as {@code jacoco-maven-plugin}: this goal computes the required
 * JVM arguments and exports them into a Maven project property ({@code argLine} by default,
 * which Maven Surefire reads automatically), while Surefire itself launches the test JVM.
 *
 * <p>No {@code duration=} option is passed to the agent, so profiling runs until the test JVM
 * exits and flushes the snapshot on shutdown, matching the full duration of the test run.
 *
 * <p>Known limitation: only {@code forkCount=1} is supported. When {@code forkCount > 1},
 * Surefire forks multiple JVMs concurrently writing to the same snapshot path, causing later
 * processes to overwrite earlier ones so the verdict reflects only a single forked JVM.
 * Capturing and merging per-fork snapshots is not yet implemented.
 */
@Mojo(name = "prepare-agent", defaultPhase = LifecyclePhase.INITIALIZE, threadSafe = true)
public class PrepareAgentMojo extends AbstractVlxMojo {

    /** Full path to the native profiler agent library. Auto-detected when omitted; see {@link #agentHome} for the search order. */
    @Parameter(property = "vlx.agentPath")
    private File agentPath;

    /**
     * Directory containing profiler agent artifacts (the {@code dist/} directory).
     *
     * <p>When neither {@code agentPath} nor {@code agentHome} is set, resolution searches in order:
     * {@code VLX_AGENT_PATH} environment variable, {@code VLX_AGENT_HOME} environment variable,
     * and {@code dist/} directories walking up from the project base directory.
     */
    @Parameter(property = "vlx.agentHome")
    private File agentHome;

    /** Path to {@code vlx-agent.jar} for Java bytecode transformation. Required for instrumentation mode and probes; not needed for pure sampling. */
    @Parameter(property = "vlx.javaAgentJar")
    private File javaAgentJar;

    /**
     * Profiling mode: {@code sample} or {@code instrument}.
     *
     * <p>{@code sample} periodically samples thread call stacks with bounded overhead independent
     * of call frequency, though invocation counts are statistical estimates. {@code instrument}
     * records exact entry/exit timestamps and invocation counts for every matching method (including
     * short-lived methods) at the cost of tens of nanoseconds per call, so {@code instrumentFilter}
     * is mandatory to restrict instrumentation to application packages.
     */
    @Parameter(property = "vlx.mode", defaultValue = "sample")
    private String mode;

    /**
     * Method filter scope for instrumentation (for example, {@code profiled:com.example}).
     * See {@code docs/instrument-mode.md} for filter syntax. Required when {@code mode} is {@code instrument}.
     */
    @Parameter(property = "vlx.instrumentFilter")
    private String instrumentFilter;

    /** CPU sampler engine: {@code signal} or {@code jvmti}. Defaults to the platform default ({@code jvmti} on Windows). */
    @Parameter(property = "vlx.sampler")
    private String sampler;

    /** Sampling interval. */
    @Parameter(property = "vlx.interval", defaultValue = "10ms")
    private String interval;

    /** Whether to enable allocation recording. */
    @Parameter(property = "vlx.alloc", defaultValue = "false")
    private boolean alloc;

    /** Whether to enable monitor/lock contention recording. */
    @Parameter(property = "vlx.locks", defaultValue = "false")
    private boolean locks;

    /** Whether to record periodic JVM telemetries. Must be enabled when evaluating telemetry gate rules. */
    @Parameter(property = "vlx.telemetry", defaultValue = "false")
    private boolean telemetry;

    /** Whether to capture a heap snapshot on shutdown. */
    @Parameter(property = "vlx.heap", defaultValue = "false")
    private boolean heap;

    /** Colon-separated list of probes to enable (for example, {@code jdbc:http}). None are enabled when omitted. */
    @Parameter(property = "vlx.probes")
    private String probes;

    /** Internal log level for the profiler agent. Defaults to {@code warn} to avoid cluttering test output. */
    @Parameter(property = "vlx.agentLogLevel", defaultValue = "warn")
    private String agentLogLevel;

    /** Raw additional comma-separated agent options appended directly to the agent argument string. */
    @Parameter(property = "vlx.extraAgentOptions")
    private String extraAgentOptions;

    /**
     * Name of the Maven project property that receives the generated JVM arguments.
     *
     * <p>Defaults to {@code argLine}, which Maven Surefire consumes automatically without extra
     * configuration. If {@code argLine} is already defined in {@code <properties>}, the profiler
     * arguments are appended to the existing value rather than overwriting it. Set a custom
     * property name here if you prefer to reference it manually.
     */
    @Parameter(property = "vlx.propertyName", defaultValue = "argLine")
    private String propertyName;

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            getLog().info("vlx: skipping agent attachment (vlx.skip=true)");
            return;
        }

        Path projectDir = project.getBasedir().toPath();
        Path library = AgentFiles.findLibrary(toPath(agentPath), toPath(agentHome), projectDir);
        if (library == null) {
            throw new MojoExecutionException(missingLibraryMessage(projectDir));
        }

        CaptureSpec spec = new CaptureSpec()
                .agentLibrary(library)
                .output(snapshotFile.toPath())
                .mode(mode)
                .instrumentFilter(instrumentFilter)
                .sampler(sampler)
                .interval(interval)
                .alloc(alloc)
                .locks(locks)
                .telemetry(telemetry)
                .heap(heap)
                .probes(probes)
                .agentLogLevel(agentLogLevel)
                .extraAgentOptions(extraAgentOptions);

        if (spec.needsJavaAgent()) {
            Path jar = AgentFiles.findJavaAgent(toPath(javaAgentJar), toPath(agentHome), projectDir);
            if (jar == null) {
                throw new MojoExecutionException(
                        (CaptureSpec.MODE_INSTRUMENT.equals(spec.mode()) ? "Instrumentation mode requires" : "Probes require")
                                + " vlx-agent.jar for Java bytecode transformation, but it was not found. "
                                + "It resides in the same dist/ directory as the native agent library, "
                                + "or can be specified explicitly via javaAgentJar.");
            }
            spec.javaAgentJar(jar);
        }

        snapshotFile.getParentFile().mkdirs();

        List<String> args;
        try {
            args = spec.jvmArguments();
        } catch (RuntimeException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }

        String added = String.join(" ", args);
        String existing = project.getProperties().getProperty(propertyName);
        String value = existing == null || existing.isBlank() ? added : existing + " " + added;
        project.getProperties().setProperty(propertyName, value);

        getLog().info("vlx: agent attached; snapshot will be written to " + snapshotFile + " when tests finish");
        getLog().info("vlx: " + propertyName + " = " + value);
    }

    private String missingLibraryMessage(Path projectDir) {
        StringBuilder sb = new StringBuilder("Native profiler agent library not found. Searched directories:\n");
        for (Path dir : AgentFiles.searchDirs(toPath(agentHome), projectDir)) {
            sb.append("  ").append(dir).append('\n');
        }
        sb.append("Configure agentPath to point to the library file, or set agentHome to the dist directory containing it; ")
                .append("environment variables VLX_AGENT_PATH and VLX_AGENT_HOME are also supported.");
        return sb.toString();
    }

    private static Path toPath(File file) {
        return file == null ? null : file.toPath();
    }
}
