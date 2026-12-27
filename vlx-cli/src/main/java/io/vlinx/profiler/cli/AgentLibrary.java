package io.vlinx.profiler.cli;

import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Locates the native agent shared library and prints diagnostic hints when attachment fails.
 *
 * <p>Shared by {@code attach} and {@code enable} so search paths and troubleshooting hints
 * stay consistent across commands.
 */
final class AgentLibrary {

    private AgentLibrary() {
    }

    /**
     * Locates the native agent shared library, or returns {@code null} if not found.
     *
     * <p>Searches in order: {@code VLX_AGENT_PATH}, {@code dist/} relative to the CLI JAR,
     * and {@code dist/} under the current working directory across platform library suffixes.
     */
    static Path locate() {
        String fromEnv = System.getenv("VLX_AGENT_PATH");
        if (fromEnv != null && Files.isRegularFile(Path.of(fromEnv))) {
            return Path.of(fromEnv);
        }

        String[] names = {"libvlxagent.dylib", "libvlxagent.so", "vlxagent.dll"};
        List<Path> roots = new ArrayList<>();

        try {
            Path jar = Path.of(AgentLibrary.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI());
            Path base = Files.isDirectory(jar) ? jar : jar.getParent();
            if (base != null) {
                roots.add(base);
                roots.add(base.resolve("dist"));
                if (base.getParent() != null) {
                    roots.add(base.getParent().resolve("dist"));
                }
            }
        } catch (URISyntaxException | RuntimeException ignored) {
            // Fall back to the current working directory if the JAR location cannot be resolved.
        }
        roots.add(Path.of("dist"));
        roots.add(Path.of("."));

        for (Path root : roots) {
            for (String name : names) {
                Path candidate = root.resolve(name);
                if (Files.isRegularFile(candidate)) {
                    return candidate.toAbsolutePath();
                }
            }
        }
        return null;
    }

    /** Prints guidance on where the native agent library is expected. */
    static void printMissingLibrary(PrintStream err) {
        err.println("Cannot find native agent shared library.");
        err.println("Expected under dist/ by default, or specify its path via VLX_AGENT_PATH.");
    }

    /** Prints common causes when dynamic attach fails. */
    static void printAttachHints(PrintStream err) {
        err.println("Common causes:");
        err.println("  Invalid PID, or the target process has already exited");
        err.println("  Current user does not match the owner of the target process");
        err.println("  Target JVM was started with -XX:+DisableAttachMechanism");
        err.println("  Target JVM was started with -XX:+PerfDisableSharedMem");
    }

    /** Returns the platform default CPU sampler: JVMTI on Windows (no POSIX signals), signal elsewhere. */
    static String defaultSampler() {
        return System.getProperty("os.name", "").toLowerCase().startsWith("windows")
                ? "jvmti" : "signal";
    }
}
