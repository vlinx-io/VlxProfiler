package io.vlinx.profiler.cli.remote;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Probes the remote target environment: OS, CPU architecture, JVM binary path, Java version,
 * writable/executable working directory, and user identity.
 *
 * <p><b>Every property is measured directly rather than assumed.</b> Running on macOS ARM64
 * locally says nothing about the remote host; containerized JVMs often live outside
 * {@code /usr/bin/java}; and hardened production images frequently mount {@code /tmp} with
 * {@code noexec}, preventing {@code dlopen} from loading shared libraries there. Guessing wrong
 * produces opaque attach failures.
 */
public final class TargetProbe {

    /** Probed properties of the target host/container and JVM process. */
    public static final class Info {
        /** {@code linux}, {@code darwin}, or the normalized lowercase OS name if unrecognized. */
        public String os = "";
        /** {@code x86_64}, {@code aarch64}, or the normalized lowercase architecture name. */
        public String arch = "";
        /** Path to the target JVM's own {@code java} executable. */
        public String javaBinary = "";
        /** Major Java version of the target JVM, or {@code -1} if unknown. */
        public int javaMajor = -1;
        /** Temporary directory confirmed to allow both writing and executing files. */
        public String workDir = "";
        /** User account owning the target JVM process (attach requires matching identities). */
        public String processUser = "";
        /** User account of our remote transport session on the target. */
        public String currentUser = "";

        /** Expected native agent shared library filename for this target OS. */
        public String agentLibraryName() {
            return "darwin".equals(os) ? "libvlxagent.dylib" : "libvlxagent.so";
        }

        public boolean sameUser() {
            return !processUser.isEmpty() && processUser.equals(currentUser);
        }
    }

    private TargetProbe() {
    }

    /**
     * Probes the target environment. Properties that cannot be determined are left empty for the
     * caller to diagnose.
     *
     * @param pid target JVM process ID in the target's PID namespace
     */
    public static Info probe(RemoteTransport transport, String pid)
            throws IOException, InterruptedException {
        if (pid == null || !pid.matches("[1-9][0-9]{0,18}"))
            throw new IllegalArgumentException("Target PID must be a positive integer");
        Info info = new Info();

        RemoteTransport.Result uname = transport.exec(List.of("uname", "-sm"));
        if (!uname.ok()) throw new IOException("Failed to probe " + transport.describe()
                + ": " + (uname.stderr.isBlank() ? uname.stdout : uname.stderr).trim());
        if (uname.ok()) {
            String[] parts = uname.text().trim().split("\\s+");
            if (parts.length >= 1) {
                info.os = normalizeOs(parts[0]);
            }
            if (parts.length >= 2) {
                info.arch = normalizeArch(parts[1]);
            }
        }

        if ("linux".equals(info.os)) {
            RemoteTransport.Result alive = transport.exec(List.of("sh", "-c",
                    "test -d /proc/\"$1\"", "vlx-target-probe", pid));
            if (!alive.ok()) return info;
        }
        info.javaBinary = findJavaBinary(transport, pid);

        if (!info.javaBinary.isEmpty()) {
            RemoteTransport.Result version = transport.exec(
                    List.of(info.javaBinary, "-version"));
            // java -version writes to stderr rather than stdout.
            info.javaMajor = parseMajor(version.stderr + version.stdout);
        }

        info.workDir = pickWorkDir(transport);

        RemoteTransport.Result owner = transport.exec(
                List.of("sh", "-c", "stat -c %U /proc/" + pid + " 2>/dev/null"
                        + " || ps -o user= -p " + pid + " 2>/dev/null"));
        if (owner.ok()) {
            info.processUser = owner.text().trim();
        }
        RemoteTransport.Result me = transport.exec(List.of("sh", "-c", "id -un 2>/dev/null || id -u"));
        if (me.ok()) {
            info.currentUser = me.text().trim();
        }
        return info;
    }

    /**
     * Resolves the {@code java} executable running the target JVM process.
     *
     * <p>Tries four methods from most to least reliable:
     *
     * <ol>
     *   <li>{@code /proc/<pid>/exe} (Linux): points directly to the running process binary,
     *       unaffected by {@code PATH} or multiple installed JDKs.</li>
     *   <li>{@code lsof -p <pid>} (macOS): inspects the process {@code txt} executable entry.</li>
     *   <li>{@code $JAVA_HOME/bin/java}.</li>
     *   <li>{@code command -v java} via {@code PATH}: least reliable when an image contains multiple
     *       JDKs, as attaching from a mismatched JDK version can fail with an unrelated error.</li>
     * </ol>
     *
     * <p>Returns an empty string if none succeed so the caller can report a clear error.
     */
    private static String findJavaBinary(RemoteTransport transport, String pid)
            throws IOException, InterruptedException {
        RemoteTransport.Result exe = transport.exec(
                List.of("sh", "-c", "readlink -f /proc/" + pid + "/exe 2>/dev/null"));
        if (exe.ok() && !exe.text().isBlank() && exe.text().trim().startsWith("/")) {
            return exe.text().trim();
        }

        // macOS has no /proc; extract the java executable path from lsof output.
        RemoteTransport.Result lsof = transport.exec(List.of("sh", "-c",
                "lsof -p " + pid + " -Fn 2>/dev/null | grep -m1 '^n/.*/java$' | cut -c2-"));
        if (lsof.ok() && !lsof.text().isBlank() && lsof.text().trim().startsWith("/")) {
            return lsof.text().trim();
        }

        RemoteTransport.Result javaHome = transport.exec(List.of("sh", "-c",
                "[ -x \"$JAVA_HOME/bin/java\" ] && echo \"$JAVA_HOME/bin/java\""));
        if (javaHome.ok() && !javaHome.text().isBlank()) {
            return javaHome.text().trim();
        }

        RemoteTransport.Result which = transport.exec(List.of("sh", "-c", "command -v java"));
        if (which.ok() && !which.text().isBlank() && which.text().trim().startsWith("/")) {
            return which.text().trim();
        }
        return "";
    }

    /**
     * Finds a directory on the target that permits both file writes and execution.
     *
     * <p>Execution permission is required because the native agent is a shared library loaded via
     * {@code dlopen}; directories mounted with {@code noexec} fail with {@code Permission denied},
     * which looks like a file-mode issue rather than a mount flag. Hardened production hosts often
     * mount {@code /tmp} with {@code noexec}, so we verify execution empirically.
     */
    private static String pickWorkDir(RemoteTransport transport)
            throws IOException, InterruptedException {
        String[] candidates = {"/tmp", "/var/tmp", "/dev/shm", "."};
        for (String dir : candidates) {
            String probe = dir + "/vlx-probe-" + System.nanoTime();
            // Create and run a tiny executable script; test -w alone misses noexec mounts.
            RemoteTransport.Result result = transport.exec(List.of("sh", "-c",
                    "printf '#!/bin/sh\\nexit 0\\n' > " + probe
                            + " && chmod +x " + probe
                            + " && " + probe
                            + "; code=$?; rm -f " + probe + "; exit $code"));
            if (result.ok()) {
                return dir;
            }
        }
        return "";
    }

    private static String normalizeOs(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.contains("linux")) return "linux";
        if (lower.contains("darwin")) return "darwin";
        return lower;
    }

    private static String normalizeArch(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.equals("x86_64") || lower.equals("amd64")) return "x86_64";
        if (lower.equals("aarch64") || lower.equals("arm64")) return "aarch64";
        return lower;
    }

    /** Parses the major Java version from {@code java -version} output, or {@code -1} if unrecognized. */
    static int parseMajor(String versionOutput) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("version \"(\\d+)(?:\\.(\\d+))?")
                .matcher(versionOutput);
        if (!m.find()) {
            return -1;
        }
        int first = Integer.parseInt(m.group(1));
        // Legacy 1.8.0_xxx version strings encode the major version in the second segment.
        if (first == 1 && m.group(2) != null) {
            return Integer.parseInt(m.group(2));
        }
        return first;
    }
}
