package io.vlinx.profiler.cli.remote;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KubernetesCopyTest {
    @TempDir Path dir;

    private static List<String> child(String mode) {
        return List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), FakeKubectl.class.getName(), mode);
    }

    private KubernetesTransport transport(String mode) {
        return new KubernetesTransport(child(mode), "test-pod", "test-ns", "non-default");
    }

    /** Real child process simulating remote Linux exec so local tests do not depend on a Unix shell. */
    public static final class FakeKubectl {
        public static void main(String[] args) throws Exception {
            String mode = args[0];
            if (mode.equals("diagnostic")) {
                System.err.write(new byte[256 * 1024]);
                System.out.write(new byte[]{0, (byte) 255, 'A'});
                return;
            }
            if (mode.equals("blocked")) { Thread.sleep(20000); return; }
            List<String> command = new ArrayList<>(List.of(args).subList(1, args.length));
            if (!command.get(0).equals("-n") || !command.get(1).equals("test-ns"))
                throw new AssertionError("namespace not passed");
            command = command.subList(2, command.size());
            if (command.get(0).equals("cp")) {
                if (!command.get(command.size() - 2).equals("-c")
                        || !command.get(command.size() - 1).equals("non-default"))
                    throw new AssertionError("container not passed");
                System.err.println(mode.equals("denied") ? "forbidden: cannot exec tar"
                        : "exec: \"tar\": executable file not found in $PATH");
                System.exit(1);
            }
            if (!command.get(0).equals("exec")) throw new AssertionError("missing exec");
            if (mode.equals("denied")) {
                // Without exec permission, exec itself is rejected too. On Windows, local paths with drive letters go straight to exec and hit this branch first.
                System.err.println("Error from server (Forbidden): pods \"test-pod\" is forbidden: cannot create pods/exec");
                System.exit(1);
            }
            command = command.subList(1, command.size());
            if (command.get(0).equals("-i")) command = command.subList(1, command.size());
            if (!command.get(0).equals("test-pod") || !command.get(1).equals("-c")
                    || !command.get(2).equals("non-default") || !command.get(3).equals("--"))
                throw new AssertionError("Pod/container/command separator not passed");
            List<String> remote = command.subList(4, command.size());
            if (!remote.get(0).equals("sh") || !remote.get(1).equals("-c"))
                throw new AssertionError("expected remote shell");
            if (remote.get(3).equals("vlx-copy-in")) {
                Path temporary = Path.of(remote.get(4)), destination = Path.of(remote.get(5));
                try {
                    try (var out = Files.newOutputStream(temporary)) { System.in.transferTo(out); }
                    Files.move(temporary, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(temporary); }
            } else if (remote.get(3).equals("vlx-copy-out")) {
                try (var input = Files.newInputStream(Path.of(remote.get(4)))) { input.transferTo(System.out); }
            } else throw new AssertionError("unknown copy operation");
        }
    }

    @Test void tarlessBidirectionalCopyPreservesBinaryEmptyFilesAndSpecialPaths() throws Exception {
        byte[] binary = new byte[65536];
        for (int i = 0; i < binary.length; i++) binary[i] = (byte) i;
        KubernetesTransport transport = transport("missing");
        for (byte[] payload : new byte[][]{binary, new byte[0]}) {
            Path source = dir.resolve("source"), destination = dir.resolve("download");
            String remote = dir.resolve("remote space ' quote ; $ file").toString();
            Files.write(source, payload);
            transport.copyIn(source, remote);
            transport.copyOut(remote, destination);
            assertArrayEquals(payload, Files.readAllBytes(destination));
        }
        try (var paths = Files.list(dir)) {
            assertTrue(paths.noneMatch(p -> p.getFileName().toString().contains(".vlx-upload-")));
        }
    }

    @Test void failedTransferPreservesExistingDownloadAndDeletesTempFile() throws Exception {
        Path destination = dir.resolve("download");
        Files.writeString(destination, "original");
        assertThrows(IOException.class, () -> transport("missing")
                .copyOut(dir.resolve("absent").toString(), destination));
        assertEquals("original", Files.readString(destination));
        try (var paths = Files.list(dir)) {
            assertTrue(paths.noneMatch(p -> p.getFileName().toString().startsWith(".vlx-download-")));
        }
    }

    @Test void deniedExecPermissionIsNotBypassedByTarMentionInError() throws Exception {
        Path source = dir.resolve("source"), remote = dir.resolve("remote");
        Files.writeString(source, "data");
        IOException error = assertThrows(IOException.class,
                () -> transport("denied").copyIn(source, remote.toString()));
        assertTrue(error.getMessage().contains("forbidden"));
        assertFalse(Files.exists(remote));
    }

    @Test void largeDiagnosticStderrDoesNotBlockBinaryStdout() throws Exception {
        Process process = new ProcessBuilder(child("diagnostic")).start();
        Path destination = dir.resolve("binary");
        BinaryTransfer.transfer(process, null, destination, 5);
        assertArrayEquals(new byte[]{0, (byte) 255, 'A'}, Files.readAllBytes(destination));
    }

    @Test void overallTimeoutCoversBlockedStdinAndTerminatesProcess() throws Exception {
        Path source = dir.resolve("large");
        Files.write(source, new byte[1024 * 1024]);
        Process process = new ProcessBuilder(child("blocked")).start();
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                assertThrows(IOException.class, () -> BinaryTransfer.transfer(process, source, null, 1)));
        assertFalse(process.isAlive());
    }
}
