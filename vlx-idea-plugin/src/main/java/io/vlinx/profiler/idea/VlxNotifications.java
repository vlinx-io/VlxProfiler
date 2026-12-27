package io.vlinx.profiler.idea;

import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

/** Balloon notifications shown in the IDE. The group ID is registered in plugin.xml. */
public final class VlxNotifications {

    private static final String GROUP = "vlx Profiler";

    private VlxNotifications() {
    }

    public static void info(@NotNull Project project, @NotNull String message) {
        show(project, message, NotificationType.INFORMATION);
    }

    public static void warn(@NotNull Project project, @NotNull String message) {
        show(project, message, NotificationType.WARNING);
    }

    public static void error(@NotNull Project project, @NotNull String message) {
        show(project, message, NotificationType.ERROR);
    }

    private static void show(Project project, String message, NotificationType type) {
        NotificationGroupManager.getInstance()
                .getNotificationGroup(GROUP)
                .createNotification("vlx Profiler", message, type)
                .notify(project);
    }
}
