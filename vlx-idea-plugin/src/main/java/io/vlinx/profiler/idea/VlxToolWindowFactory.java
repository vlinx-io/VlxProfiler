package io.vlinx.profiler.idea;

import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import org.jetbrains.annotations.NotNull;

/** Bottom tool window displaying the "vlx Hot Spots" panel. */
public final class VlxToolWindowFactory implements ToolWindowFactory, DumbAware {

    /** Must match the toolWindow id in plugin.xml so other components can locate it. */
    public static final String ID = "vlx Hot Spots";

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        VlxHotspotsPanel panel = new VlxHotspotsPanel(project);
        VlxPanelHolder.of(project).set(panel);
        Content content = ContentFactory.getInstance().createContent(panel.component(), "", false);
        toolWindow.getContentManager().addContent(content);
    }
}
