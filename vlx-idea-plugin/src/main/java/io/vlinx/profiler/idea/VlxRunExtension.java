package io.vlinx.profiler.idea;

import com.intellij.execution.ExecutionException;
import com.intellij.execution.RunConfigurationExtension;
import com.intellij.execution.configurations.JavaParameters;
import com.intellij.execution.configurations.RunConfigurationBase;
import com.intellij.execution.configurations.RunnerSettings;
import com.intellij.execution.process.ProcessEvent;
import com.intellij.execution.process.ProcessHandler;
import com.intellij.execution.process.ProcessListener;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import io.vlinx.profiler.gate.CaptureSpec;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Attaches the vlx profiler agent to Java run configurations and loads the snapshot on process exit.
 *
 * <p>Uses the {@code runConfigurationExtension} extension point instead of mutating saved run
 * configurations so machine-specific {@code -agentpath} values are never written to
 * {@code .idea/runConfigurations} or committed to version control.
 */
public final class VlxRunExtension extends RunConfigurationExtension {

    /**
     * Snapshot output path assigned for the current launch.
     *
     * <p>Passed via user data to the process termination listener so both phases use the exact
     * same path rather than recomputing it independently.
     */
    private static final Key<String> SNAPSHOT_PATH = Key.create("vlx.snapshot.path");

    @Override
    public boolean isApplicableFor(@NotNull RunConfigurationBase<?> configuration) {
        return true;
    }

    // Raw RunConfigurationBase parameter matches the platform superclass signature; using
    // RunConfigurationBase<?> causes a post-erasure name clash with the parent method.
    @SuppressWarnings("rawtypes")
    @Override
    public boolean isEnabledFor(@NotNull RunConfigurationBase configuration,
                                @Nullable RunnerSettings runnerSettings) {
        return VlxSettings.of(configuration.getProject()).isArmed();
    }

    @Override
    public <T extends RunConfigurationBase<?>> void updateJavaParameters(
            @NotNull T configuration, @NotNull JavaParameters params,
            RunnerSettings runnerSettings) throws ExecutionException {
        Project project = configuration.getProject();
        VlxSettings service = VlxSettings.of(project);
        if (!service.isArmed()) {
            return;
        }
        VlxSettings.State state = service.settings();

        Path library = VlxPaths.agentLibrary(project);
        if (library == null) {
            // Fail fast instead of launching without the agent so the user does not mistake an
            // unprofiled run for a profiling capture.
            throw new ExecutionException(VlxPaths.missingMessage(project, "agent native library"));
        }

        Path snapshot = VlxPaths.snapshotFor(project, configuration.getName());
        try {
            Files.createDirectories(snapshot.getParent());
        } catch (Exception e) {
            throw new ExecutionException("Failed to create snapshot directory " + snapshot.getParent() + ": " + e.getMessage());
        }

        CaptureSpec spec = new CaptureSpec()
                .agentLibrary(library)
                .output(snapshot)
                .mode(CaptureSpec.MODE_SAMPLE)
                .interval(state.interval)
                .alloc(state.alloc)
                .locks(state.locks)
                .telemetry(state.telemetry)
                .heap(state.heap)
                .agentLogLevel("warn");

        // Use agentOptionString() rather than jvmArguments(): the latter quotes paths containing
        // spaces for Maven Surefire's whitespace-split argLine, whereas IntelliJ passes each VM
        // parameter as a discrete argv element where literal quotes become part of the path.
        params.getVMParametersList().add(
                "-agentpath:" + library.toAbsolutePath() + "=" + spec.agentOptionString());
        if (spec.needsJavaAgent()) {
            Path jar = VlxPaths.javaAgentJar(project);
            if (jar == null) {
                throw new ExecutionException(VlxPaths.missingMessage(project, "vlx-agent.jar"));
            }
            params.getVMParametersList().add(
                    "-javaagent:" + jar.toAbsolutePath() + "=" + spec.javaAgentOptionString());
        }
        if (state.headless) {
            params.getVMParametersList().addProperty("java.awt.headless", "true");
        }

        configuration.putUserData(SNAPSHOT_PATH, snapshot.toString());
    }

    @Override
    protected void attachToProcess(@NotNull RunConfigurationBase<?> configuration,
                                   @NotNull ProcessHandler handler,
                                   @Nullable RunnerSettings runnerSettings) {
        String path = configuration.getUserData(SNAPSHOT_PATH);
        if (path == null) {
            return;
        }
        Project project = configuration.getProject();
        VlxSettings service = VlxSettings.of(project);
        // Consume the one-shot flag now so subsequent normal runs do not attach the agent.
        service.consumeArmed();
        configuration.putUserData(SNAPSHOT_PATH, null);
        if (!service.settings().openAfterRun) {
            return;
        }

        Path snapshot = Path.of(path);
        String title = configuration.getName();
        handler.addProcessListener(new ProcessListener() {
            @Override
            public void processTerminated(@NotNull ProcessEvent event) {
                // The agent flushes the snapshot during JVM VMDeath, which may finish slightly
                // after this callback fires. Wait briefly for the file to appear and report clearly if not.
                ApplicationManager.getApplication().executeOnPooledThread(
                        () -> VlxSnapshotOpener.openWhenReady(project, snapshot, title));
            }
        });
    }
}
