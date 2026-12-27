package io.vlinx.profiler.gate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Locates the two profiler agent artifacts: the native shared library and the Java agent JAR.
 *
 * <p>Build plugins run inside a user project while the agent is built from a separate repository,
 * with no automatic link between the two. Search locations must therefore be explicit, and when
 * lookup fails the caller needs the exact list of directories that were checked.
 *
 * <p>The CLI's {@code AgentLibrary} performs a similar lookup, but it is package-private and only
 * checks one level down. Build plugins run from {@code ~/.m2} (or the Gradle cache), where no
 * sibling {@code dist/} directory exists; in practice {@code dist/} sits in a profiler checkout a
 * few directories above the user project, requiring a different search order here.
 */
public final class AgentFiles {

    /** Platform-specific filenames for the native agent shared library. */
    private static final String[] LIBRARY_NAMES = {
            "libvlxagent.dylib", "libvlxagent.so", "vlxagent.dll"};

    /** Maximum parent levels to walk upward from the project directory when looking for {@code dist/}. */
    private static final int MAX_PARENTS = 6;

    private AgentFiles() {
    }

    /**
     * Locates the native agent shared library.
     *
     * <p>Checks, in order: an explicit file path, {@code VLX_AGENT_PATH}, an explicit dist
     * directory, {@code VLX_AGENT_HOME}, and {@code dist/} directories walking upward from
     * {@code projectDir}.
     *
     * @param explicitFile explicit library file configured in the build, or {@code null}
     * @param explicitHome explicit dist directory configured in the build, or {@code null}
     * @param projectDir   project directory from which to walk upward
     * @return the resolved file path, or {@code null} if not found anywhere
     */
    public static Path findLibrary(Path explicitFile, Path explicitHome, Path projectDir) {
        if (explicitFile != null) {
            return Files.isRegularFile(explicitFile) ? explicitFile.toAbsolutePath() : null;
        }
        String fromEnv = System.getenv("VLX_AGENT_PATH");
        if (fromEnv != null && !fromEnv.isEmpty() && Files.isRegularFile(Path.of(fromEnv))) {
            return Path.of(fromEnv).toAbsolutePath();
        }
        for (Path dir : searchDirs(explicitHome, projectDir)) {
            for (String name : LIBRARY_NAMES) {
                Path candidate = dir.resolve(name);
                if (Files.isRegularFile(candidate)) {
                    return candidate.toAbsolutePath();
                }
            }
        }
        return null;
    }

    /**
     * Locates the Java agent JAR ({@code vlx-agent.jar}). Required for instrumentation mode and
     * probes, but not needed for pure sampling.
     */
    public static Path findJavaAgent(Path explicitFile, Path explicitHome, Path projectDir) {
        if (explicitFile != null) {
            return Files.isRegularFile(explicitFile) ? explicitFile.toAbsolutePath() : null;
        }
        String fromEnv = System.getenv("VLX_AGENT_JAR");
        if (fromEnv != null && !fromEnv.isEmpty() && Files.isRegularFile(Path.of(fromEnv))) {
            return Path.of(fromEnv).toAbsolutePath();
        }
        for (Path dir : searchDirs(explicitHome, projectDir)) {
            Path candidate = dir.resolve("vlx-agent.jar");
            if (Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath();
            }
        }
        return null;
    }

    /** Directories checked during lookup, preserved in order so error messages can tell users where to place the files. */
    public static List<Path> searchDirs(Path explicitHome, Path projectDir) {
        List<Path> dirs = new ArrayList<>();
        if (explicitHome != null) {
            dirs.add(explicitHome);
        }
        String home = System.getenv("VLX_AGENT_HOME");
        if (home != null && !home.isEmpty()) {
            dirs.add(Path.of(home));
        }
        Path dir = projectDir == null ? Path.of(".").toAbsolutePath() : projectDir.toAbsolutePath();
        for (int i = 0; i <= MAX_PARENTS && dir != null; i++, dir = dir.getParent()) {
            dirs.add(dir.resolve("dist"));
        }
        return dirs;
    }

    /**
     * Returns the platform-appropriate default sampler.
     *
     * <p>Windows has no POSIX signals; hardcoding {@code signal} causes the agent to refuse to load,
     * surfacing only a generic attach failure to the user.
     */
    public static String defaultSampler() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
                ? "jvmti" : "signal";
    }
}
