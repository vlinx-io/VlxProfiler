package io.vlinx.profiler.gradle;

import io.vlinx.profiler.gate.AgentFiles;
import io.vlinx.profiler.gate.CaptureSpec;
import org.gradle.api.GradleException;
import org.gradle.process.CommandLineArgumentProvider;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

/**
 * Supplies profiler agent JVM arguments to test tasks.
 *
 * <p>Using {@code test.jvmArgs(...)} directly would evaluate arguments during the configuration
 * phase, before the {@code vlxProfiler { }} block may have been evaluated (Gradle executes
 * configuration blocks in declaration order). {@link CommandLineArgumentProvider} defers argument
 * resolution until right before the test JVM launches, when all extension properties are settled.
 */
final class VlxAgentArgumentProvider implements CommandLineArgumentProvider {

    private final VlxProfilerExtension extension;
    private final File projectDir;
    private final File snapshot;

    VlxAgentArgumentProvider(VlxProfilerExtension extension, File projectDir, File snapshot) {
        this.extension = extension;
        this.projectDir = projectDir;
        this.snapshot = snapshot;
    }

    @Override
    public Iterable<String> asArguments() {
        if (!extension.isEnabled()) {
            return List.of();
        }
        Path projectPath = projectDir.toPath();
        Path library = AgentFiles.findLibrary(toPath(extension.getAgentPath()),
                toPath(extension.getAgentHome()), projectPath);
        if (library == null) {
            StringBuilder sb = new StringBuilder("Native profiler agent library not found. Searched directories:\n");
            for (Path dir : AgentFiles.searchDirs(toPath(extension.getAgentHome()), projectPath)) {
                sb.append("  ").append(dir).append('\n');
            }
            sb.append("Configure agentPath in the vlxProfiler block to point to the library file, ")
                    .append("or set agentHome to the dist directory containing it; ")
                    .append("environment variables VLX_AGENT_PATH and VLX_AGENT_HOME are also supported.");
            throw new GradleException(sb.toString());
        }

        CaptureSpec spec = new CaptureSpec()
                .agentLibrary(library)
                .output(snapshot.toPath())
                .mode(extension.getMode())
                .instrumentFilter(extension.getInstrumentFilter())
                .sampler(extension.getSampler())
                .interval(extension.getInterval())
                .alloc(extension.isAlloc())
                .locks(extension.isLocks())
                .telemetry(extension.isTelemetry())
                .heap(extension.isHeap())
                .probes(extension.getProbes())
                .agentLogLevel(extension.getAgentLogLevel())
                .extraAgentOptions(extension.getExtraAgentOptions());

        if (spec.needsJavaAgent()) {
            Path jar = AgentFiles.findJavaAgent(toPath(extension.getJavaAgentJar()),
                    toPath(extension.getAgentHome()), projectPath);
            if (jar == null) {
                throw new GradleException(
                        (CaptureSpec.MODE_INSTRUMENT.equals(spec.mode()) ? "Instrumentation mode requires" : "Probes require")
                                + " vlx-agent.jar for Java bytecode transformation, but it was not found. "
                                + "It resides in the same dist/ directory as the native agent library, "
                                + "or can be specified explicitly via javaAgentJar.");
            }
            spec.javaAgentJar(jar);
        }

        File parent = snapshot.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        try {
            return spec.jvmArguments();
        } catch (RuntimeException e) {
            throw new GradleException(e.getMessage(), e);
        }
    }

    private static Path toPath(File file) {
        return file == null ? null : file.toPath();
    }
}
