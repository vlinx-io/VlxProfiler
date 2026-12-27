package io.vlinx.profiler.idea;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Loads Hot Spots from a snapshot into the tool window.
 *
 * <p>Runs on a background thread: reading a snapshot spawns a Java process to compute Hot Spots,
 * which can take several seconds and would freeze the IDE if executed on the EDT.
 */
public final class VlxSnapshotOpener {

    /** Maximum time to wait for the snapshot file to finish flushing to disk. */
    private static final long WAIT_MS = 20_000;
    private static final long POLL_MS = 200;

    private VlxSnapshotOpener() {
    }

    /**
     * Waits until the snapshot file is completely written before opening it.
     *
     * <p>The agent writes the snapshot at JVM shutdown, and the process termination callback may
     * fire slightly before the file finishes flushing. We check for two consecutive identical
     * non-zero file sizes; checking only for file existence risks reading a partially written file
     * and reporting a misleading "invalid snapshot format" error.
     */
    public static void openWhenReady(@NotNull Project project, @NotNull Path snapshot,
                                     @NotNull String title) {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        long lastSize = -1;
        while (System.currentTimeMillis() < deadline) {
            long size = sizeOf(snapshot);
            if (size > 0 && size == lastSize) {
                open(project, snapshot, title);
                return;
            }
            lastSize = size;
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        VlxNotifications.warn(project, "Timed out after " + (WAIT_MS / 1000)
                + "s waiting for snapshot file: " + snapshot
                + ". The process may have been forcibly terminated before the agent could flush the snapshot.");
    }

    /** Opens an existing snapshot directly. */
    public static void open(@NotNull Project project, @NotNull Path snapshot,
                            @NotNull String title) {
        List<HotSpotRow> rows;
        try {
            rows = VlxCliRunner.hotspots(project, snapshot,
                    VlxSettings.of(project).settings().hotspotLimit);
        } catch (Exception e) {
            String message = "Failed to load Hot Spots: " + e.getMessage();
            VlxNotifications.error(project, message);
            withPanel(project, panel -> panel.showError(message));
            return;
        }
        withPanel(project, panel -> panel.show(snapshot, title, rows));
        if (VlxSettings.of(project).settings().openInBrowser) {
            VlxServerLauncher.openInBrowser(project, snapshot);
        }
    }

    /** Runs an action against the Hot Spots panel, activating the tool window first if needed. */
    private static void withPanel(Project project, java.util.function.Consumer<VlxHotspotsPanel> job) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (project.isDisposed()) {
                return;
            }
            ToolWindow window = ToolWindowManager.getInstance(project)
                    .getToolWindow(VlxToolWindowFactory.ID);
            if (window == null) {
                VlxNotifications.error(project, "Tool window \"" + VlxToolWindowFactory.ID + "\" was not found.");
                return;
            }
            window.activate(() -> {
                VlxHotspotsPanel panel = VlxPanelHolder.of(project).panel();
                if (panel != null) {
                    job.accept(panel);
                }
            }, true, true);
        });
    }

    private static long sizeOf(Path path) {
        try {
            return Files.isRegularFile(path) ? Files.size(path) : -1;
        } catch (Exception e) {
            return -1;
        }
    }
}
