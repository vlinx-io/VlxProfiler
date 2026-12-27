package io.vlinx.profiler.idea;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptor;
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;

/** "Open vlx Snapshot...": select an existing snapshot on disk and load its Hot Spots. */
public final class VlxOpenSnapshotAction extends AnAction implements DumbAware {

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getData(CommonDataKeys.PROJECT);
        if (project == null) {
            return;
        }
        FileChooserDescriptor descriptor = FileChooserDescriptorFactory
                .singleFile()
                .withExtensionFilter("vlxsnap")
                .withTitle("Select a vlx Snapshot");
        VirtualFile chosen = FileChooser.chooseFile(descriptor, project, null);
        if (chosen == null) {
            return;
        }
        Path snapshot = Path.of(chosen.getPath());
        ApplicationManager.getApplication().executeOnPooledThread(
                () -> VlxSnapshotOpener.open(project, snapshot, chosen.getName()));
    }
}
