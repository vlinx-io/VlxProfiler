package io.vlinx.profiler.cli.remote;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for local remote-attach helpers that do not require a live remote target:
 * Java 11 bytecode compatibility, POSIX shell argument quoting, Java version parsing,
 * native agent library selection, duration/port parsing, and helper JAR packaging.
 */
class RemoteAttachUnitTest {

    @TempDir
    Path dir;

    @Test
    void bothRemoteHelpersCompileToJava11Bytecode() throws IOException {
        Path jar = dir.resolve("helper.jar");
        RemoteAttach.buildHelperJar(jar);
        try (java.util.jar.JarFile file = new java.util.jar.JarFile(jar.toFile())) {
            for (String name : List.of("RemoteAttachMain", "RemoteRelayMain")) {
                var entry = file.getJarEntry("io/vlinx/profiler/cli/remote/" + name + ".class");
                assertNotNull(entry);
                try (var input = new java.io.DataInputStream(file.getInputStream(entry))) {
                    input.readInt(); input.readUnsignedShort();
                    assertEquals(55, input.readUnsignedShort(), name + " must be compatible with Java 11 (class file version 55)");
                }
            }
        }
    }

    // ---------------- SSH remote shell quoting ----------------

    @Test
    void quotesEachSshArgumentIndividually() {
        // ssh joins trailing arguments with spaces and passes them to the remote login shell.
        // Without explicit quoting, sh -c "command -v java" becomes sh -c command -v java remotely.
        assertEquals("'sh' '-c' 'command -v java'",
                SshTransport.quoteForRemoteShell(List.of("sh", "-c", "command -v java")));
    }

    @Test
    void preservesPathsContainingSpaces() {
        assertEquals("'cp' '/tmp/a b/x.so' '/opt/my app/x.so'",
                SshTransport.quoteForRemoteShell(
                        List.of("cp", "/tmp/a b/x.so", "/opt/my app/x.so")));
    }

    @Test
    void escapesEmbeddedSingleQuotesForPosixShell() {
        // Inside POSIX single quotes, no character is interpreted except single quote itself.
        assertEquals("'echo' ''\\''hi'\\'''",
                SshTransport.quoteForRemoteShell(List.of("echo", "'hi'")));
    }

    // ---------------- Java version parsing ----------------

    @Test
    void parsesModernAndLegacyJavaVersionStrings() {
        assertEquals(21, TargetProbe.parseMajor(
                "openjdk version \"21.0.10\" 2026-01-20 LTS"));
        assertEquals(17, TargetProbe.parseMajor("openjdk version \"17.0.9\" 2023-10-17"));
        assertEquals(11, TargetProbe.parseMajor("openjdk version \"11\" 2018-09-25"));
        // Legacy 1.8.0_xxx format puts the major version in the second numeric segment.
        assertEquals(8, TargetProbe.parseMajor("java version \"1.8.0_392\""));
        assertEquals(-1, TargetProbe.parseMajor("not a version string"));
        assertEquals(-1, TargetProbe.parseMajor(""));
    }

    // ---------------- Native agent library selection ----------------

    @Test
    void selectsAgentLibraryMatchingTargetOsAndArch() throws IOException {
        Files.createFile(dir.resolve("libvlxagent.so"));
        Files.createFile(dir.resolve("libvlxagent.dylib"));

        TargetProbe.Info linux = new TargetProbe.Info();
        linux.os = "linux";
        linux.arch = "x86_64";
        assertEquals("libvlxagent.so", RemoteAttach.pickAgent(dir, linux).getFileName().toString());

        TargetProbe.Info mac = new TargetProbe.Info();
        mac.os = "darwin";
        mac.arch = "aarch64";
        assertEquals("libvlxagent.dylib", RemoteAttach.pickAgent(dir, mac).getFileName().toString());
    }

    @Test
    void prefersArchSuffixedAgentLibraryOverGenericName() throws IOException {
        Files.createFile(dir.resolve("libvlxagent.so"));
        Files.createFile(dir.resolve("libvlxagent-aarch64.so"));

        TargetProbe.Info info = new TargetProbe.Info();
        info.os = "linux";
        info.arch = "aarch64";
        assertEquals("libvlxagent-aarch64.so",
                RemoteAttach.pickAgent(dir, info).getFileName().toString(),
                "Prefer the explicit architecture-suffixed artifact when multiple architectures share one directory");
    }

    @Test
    void returnsNullInsteadOfWrongPlatformLibraryWhenNoMatchExists() throws IOException {
        Files.createFile(dir.resolve("libvlxagent.dylib"));
        TargetProbe.Info linux = new TargetProbe.Info();
        linux.os = "linux";
        linux.arch = "x86_64";
        assertNull(RemoteAttach.pickAgent(dir, linux),
                "Native libraries cannot be used across platforms; falling back to the wrong binary produces opaque dlopen errors");
    }

    // ---------------- Recording duration & server port parsing ----------------

    @Test
    void parsesDurationStringsWithUnitsAndFallback() {
        assertEquals(30, AttachCommandAccess.parseDurationSeconds("30s"));
        assertEquals(120, AttachCommandAccess.parseDurationSeconds("2m"));
        assertEquals(3600, AttachCommandAccess.parseDurationSeconds("1h"));
        assertEquals(45, AttachCommandAccess.parseDurationSeconds("45"));
        assertEquals(30, AttachCommandAccess.parseDurationSeconds("invalid"),
                "Unrecognized durations fall back to 30s rather than 0s so snapshot pull does not race ahead of recording");
        assertEquals(30, AttachCommandAccess.parseDurationSeconds(null));
    }

    @Test
    void extractsPortFromServerAddressWithDefaultFallback() {
        assertEquals(19871, AttachCommandAccess.portOf("127.0.0.1:19871"));
        assertEquals(29871, AttachCommandAccess.portOf("box.internal:29871"));
        assertEquals(19871, AttachCommandAccess.portOf("127.0.0.1"), "Use default port when omitted");
        assertEquals(19871, AttachCommandAccess.portOf("127.0.0.1:invalid"));
        assertEquals(19871, AttachCommandAccess.portOf("127.0.0.1:99999"), "Fall back to default port when out of range");
    }

    // ---------------- Attach helper JAR packaging ----------------

    @Test
    void buildsAttachHelperJarWithMainClassAndBytecode() throws IOException {
        Path jar = dir.resolve("vlx-attach.jar");
        RemoteAttach.buildHelperJar(jar);
        assertTrue(Files.size(jar) > 0);

        try (java.util.jar.JarFile file = new java.util.jar.JarFile(jar.toFile())) {
            assertEquals(RemoteAttachMain.class.getName(),
                    file.getManifest().getMainAttributes().getValue("Main-Class"));
            assertNotNull(file.getEntry(
                    RemoteAttachMain.class.getName().replace('.', '/') + ".class"),
                    "Helper class bytecode must be packaged inside the JAR");
        }
    }
}
