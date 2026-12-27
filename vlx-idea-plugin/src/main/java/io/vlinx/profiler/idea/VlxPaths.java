package io.vlinx.profiler.idea;

import com.intellij.openapi.project.Project;
import io.vlinx.profiler.gate.AgentFiles;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Resolves vlx artifacts: native agent library, CLI JAR, and server JAR.
 *
 * <p>Native library and Java agent lookup delegates to {@link AgentFiles} in {@code vlx-gate},
 * matching the exact search order used by the Maven and Gradle plugins so discovery behavior is
 * consistent across build tools and the IDE.
 *
 * <p>The CLI and server JARs are resolved here using the same search directories because build
 * plugins do not need them and {@link AgentFiles} does not list them; they live alongside the
 * native library in the {@code dist/} directory.
 */
public final class VlxPaths {

    private VlxPaths() {
    }

    /** Project root directory, falling back to the current working directory if unavailable. */
    public static Path projectDir(@NotNull Project project) {
        String base = project.getBasePath();
        return base == null ? Path.of(".").toAbsolutePath() : Path.of(base);
    }

    /** User-configured dist directory from settings, or {@code null} if blank. */
    public static @Nullable Path configuredHome(@NotNull Project project) {
        String dir = VlxSettings.of(project).settings().distDir;
        return dir == null || dir.isBlank() ? null : Path.of(dir.trim());
    }

    /** Native agent library, or {@code null} if not found. */
    public static @Nullable Path agentLibrary(@NotNull Project project) {
        return AgentFiles.findLibrary(null, configuredHome(project), projectDir(project));
    }

    /** Java agent JAR ({@code vlx-agent.jar}); not needed in sampling-only mode. */
    public static @Nullable Path javaAgentJar(@NotNull Project project) {
        return AgentFiles.findJavaAgent(null, configuredHome(project), projectDir(project));
    }

    /** CLI JAR used for Hot Spots, snapshot overview, and diagnostics. */
    public static @Nullable Path cliJar(@NotNull Project project) {
        return findInDist(project, "vlx-cli.jar");
    }

    /** Server JAR used when opening a snapshot in the browser UI. */
    public static @Nullable Path serverJar(@NotNull Project project) {
        return findInDist(project, "vlx-server.jar");
    }

    private static @Nullable Path findInDist(@NotNull Project project, @NotNull String name) {
        for (Path dir : searchDirs(project)) {
            Path candidate = dir.resolve(name);
            if (Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath();
            }
        }
        return null;
    }

    /** Directories searched during resolution, reported in error messages for troubleshooting. */
    public static List<Path> searchDirs(@NotNull Project project) {
        return new ArrayList<>(AgentFiles.searchDirs(configuredHome(project), projectDir(project)));
    }

    /** User-facing error message listing searched directories when a required artifact is missing. */
    public static String missingMessage(@NotNull Project project, @NotNull String what) {
        StringBuilder sb = new StringBuilder("Could not find ").append(what).append(". Searched:\n");
        for (Path dir : searchDirs(project)) {
            sb.append("  ").append(dir).append('\n');
        }
        sb.append("Configure the dist directory under Settings | Tools | vlx Profiler, ")
                .append("or set the VLX_AGENT_HOME environment variable.");
        return sb.toString();
    }

    /**
     * Output path for a profiling snapshot.
     *
     * <p>Stored under {@code .vlx/} in the project directory and named after the run configuration
     * so multiple configurations in the same project do not overwrite each other.
     */
    public static Path snapshotFor(@NotNull Project project, @NotNull String configurationName) {
        return projectDir(project).resolve(".vlx").resolve(sanitize(configurationName) + ".vlxsnap");
    }

    /** Sanitizes an arbitrary run configuration name into a safe filename stem. */
    static String sanitize(@NotNull String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean safe = Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.';
            sb.append(safe ? c : '_');
        }
        String cleaned = sb.toString();
        return cleaned.isBlank() ? "run" : cleaned;
    }

    /**
     * Returns the {@code java} executable used to run {@code vlx-cli.jar} and {@code vlx-server.jar}.
     *
     * <p>Uses the IDE's own JBR rather than the project SDK because the project may target an
     * older JDK (e.g. JDK 8), whereas the vlx JARs require JDK 21.
     */
    public static Path ideJava() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path exe = bin.resolve("java");
        return Files.isRegularFile(exe) ? exe : bin.resolve("java.exe");
    }
}
