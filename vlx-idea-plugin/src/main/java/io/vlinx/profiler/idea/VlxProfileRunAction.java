package io.vlinx.profiler.idea;

import com.intellij.execution.RunManager;
import com.intellij.execution.RunnerAndConfigurationSettings;
import com.intellij.execution.executors.DefaultRunExecutor;
import com.intellij.execution.runners.ExecutionEnvironmentBuilder;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

/**
 * "Profile Once with vlx": attaches the profiler agent to the currently selected run configuration,
 * executes it once, and displays Hot Spots when it completes.
 *
 * <p>This action arms the one-shot flag and launches the selected run configuration normally;
 * {@link VlxRunExtension} injects the agent VM parameters at JVM startup and loads the resulting
 * snapshot when the process exits.
 */
public final class VlxProfileRunAction extends AnAction implements DumbAware {

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        Project project = e.getData(CommonDataKeys.PROJECT);
        boolean ready = project != null
                && RunManager.getInstance(project).getSelectedConfiguration() != null;
        e.getPresentation().setEnabled(ready);
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getData(CommonDataKeys.PROJECT);
        if (project == null) {
            return;
        }
        RunnerAndConfigurationSettings settings =
                RunManager.getInstance(project).getSelectedConfiguration();
        if (settings == null) {
            VlxNotifications.warn(project, "Select a run configuration in the toolbar first.");
            return;
        }
        if (VlxPaths.agentLibrary(project) == null) {
            VlxNotifications.error(project, VlxPaths.missingMessage(project, "agent native library"));
            return;
        }

        VlxSettings.of(project).armOnce();
        try {
            ExecutionEnvironmentBuilder
                    .create(DefaultRunExecutor.getRunExecutorInstance(), settings)
                    .buildAndExecute();
        } catch (Exception ex) {
            // Disarm on launch failure so the flag does not accidentally apply to the next normal run.
            VlxSettings.of(project).consumeArmed();
            VlxNotifications.error(project, "Failed to launch run configuration: " + ex.getMessage());
        }
    }
}
