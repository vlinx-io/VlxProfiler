package io.vlinx.profiler.idea;

import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Holds a reference to the project's Hot Spots tool window panel.
 *
 * <p>The tool window panel is lazily created by the IDE when first expanded, whereas post-run
 * snapshot loading executes elsewhere. This project service bridges the two components.
 */
@Service(Service.Level.PROJECT)
public final class VlxPanelHolder {

    private volatile @Nullable VlxHotspotsPanel panel;

    public static VlxPanelHolder of(@NotNull Project project) {
        return project.getService(VlxPanelHolder.class);
    }

    void set(@NotNull VlxHotspotsPanel value) {
        this.panel = value;
    }

    public @Nullable VlxHotspotsPanel panel() {
        return panel;
    }
}
