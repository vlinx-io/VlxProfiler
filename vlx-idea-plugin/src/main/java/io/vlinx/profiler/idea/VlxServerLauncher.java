package io.vlinx.profiler.idea;

import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.execution.process.OSProcessHandler;
import com.intellij.execution.process.ProcessHandler;
import com.intellij.ide.BrowserUtil;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Starts {@code vlx-server} and opens a snapshot in the browser.
 *
 * <p>Full analysis views (Call Tree, Flame Graph, Heap Walker, etc.) are served by
 * {@code vlx-server}; the plugin simply launches the local server and opens the browser URL.
 */
@Service(Service.Level.PROJECT)
public final class VlxServerLauncher {

    /** Maximum wait time in milliseconds for the server request to complete. */
    private static final long READY_TIMEOUT_MS = 20_000;

    private @Nullable ProcessHandler running;
    private int runningPort = -1;

    private static VlxServerLauncher of(@NotNull Project project) {
        return project.getService(VlxServerLauncher.class);
    }

    /**
     * Opens a snapshot in the browser, reusing an already running server instance if available.
     *
     * <p>Safe to call from any thread; server startup and HTTP calls run on a background thread.
     */
    public static void openInBrowser(@NotNull Project project, @NotNull Path snapshot) {
        ApplicationManager.getApplication().executeOnPooledThread(
                () -> of(project).launch(project, snapshot));
    }

    private synchronized void launch(Project project, Path snapshot) {
        int port = VlxSettings.of(project).settings().serverPort;
        String base = "http://127.0.0.1:" + port;

        // Reuse an already running server by opening a new session via HTTP so existing browser
        // tabs viewing other snapshots stay intact.
        if (running != null && !running.isProcessTerminated() && runningPort == port) {
            openSession(project, base, snapshot);
            return;
        }

        Path serverJar = VlxPaths.serverJar(project);
        if (serverJar == null) {
            VlxNotifications.error(project, VlxPaths.missingMessage(project, "vlx-server.jar"));
            return;
        }

        GeneralCommandLine command = new GeneralCommandLine();
        command.setExePath(VlxPaths.ideJava().toString());
        command.addParameters(List.of(
                "-jar", serverJar.toString(),
                // Bind to loopback only: snapshots contain full stack traces, SQL queries, and heap
                // contents that must not be exposed on the network by default.
                "--host", "127.0.0.1",
                "--port", String.valueOf(port),
                // The server opens the snapshot in the default browser once ready.
                "--open", snapshot.toAbsolutePath().toString()));
        command.setCharset(StandardCharsets.UTF_8);

        try {
            OSProcessHandler handler = new OSProcessHandler(command);
            handler.startNotify();
            running = handler;
            runningPort = port;
            VlxNotifications.info(project,
                    "Started vlx-server on 127.0.0.1:" + port + ". All snapshot views are available in the browser.");
        } catch (Exception e) {
            running = null;
            runningPort = -1;
            VlxNotifications.error(project, "Failed to start vlx-server: " + e.getMessage());
        }
    }

    /** Requests a new session on the running server and navigates the browser to it. */
    private void openSession(Project project, String base, Path snapshot) {
        String body = "{\"path\":\"" + escapeJson(snapshot.toAbsolutePath().toString()) + "\"}";
        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/api/sessions/open"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMillis(READY_TIMEOUT_MS))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response =
                    client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String id = response.statusCode() == 200 ? extractId(response.body()) : null;
            if (id == null) {
                VlxNotifications.error(project,
                        "vlx-server at " + base + " could not open the snapshot: " + response.body());
                return;
            }
            BrowserUtil.browse(base + "/s/" + id);
        } catch (InterruptedException e) {
            // Preserve the interrupt status so callers know this thread was interrupted.
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            VlxNotifications.error(project, "Failed to connect to " + base + ": " + e.getMessage());
        }
    }

    /**
     * Extracts the {@code id} value from a {@code {"id":"xxx", ...}} JSON response.
     *
     * <p>Avoids pulling in a JSON library for a single field by locating the first quoted string
     * following the {@code "id"} key.
     */
    static @Nullable String extractId(String json) {
        int key = json.indexOf("\"id\"");
        if (key < 0) {
            return null;
        }
        int open = json.indexOf('"', json.indexOf(':', key) + 1);
        if (open < 0) {
            return null;
        }
        int close = json.indexOf('"', open + 1);
        return close < 0 ? null : json.substring(open + 1, close);
    }

    /** Escapes backslashes and double quotes for JSON string serialization (important for Windows paths). */
    static String escapeJson(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
