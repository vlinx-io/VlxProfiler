package io.vlinx.profiler.cli.remote;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests for the remote attach workflow using a scripted transport double.
 *
 * <p>Verifies not only the happy path, but also that every common environmental failure produces a
 * clear, actionable diagnostic message: architecture mismatch, unsupported Java version,
 * {@code noexec} temporary directories, user identity mismatch, and missing container PIDs.
 */
class RemoteAttachFlowTest {

    @TempDir
    Path dir;

    /** Scripted remote transport test double returning canned responses. */
    private static final class ScriptedTransport implements RemoteTransport {
        final List<List<String>> executed = new ArrayList<>();
        final List<String> copiedIn = new ArrayList<>();
        String uname = "Linux x86_64";
        String javaBinary = "/opt/java/bin/java";
        String javaVersion = "openjdk version \"21.0.10\" 2026-01-20 LTS";
        boolean workDirWritable = true;
        String processUser = "app";
        String currentUser = "app";
        String attachResult = "VLX-OK Attached to PID 1234";
        String probeError = "";
        boolean processExists = true;

        @Override
        public String describe() {
            return "mock-target";
        }

        @Override
        public Result exec(List<String> command) {
            executed.add(command);
            String joined = String.join(" ", command);
            if (joined.startsWith("uname")) {
                if (!probeError.isEmpty()) return new Result(1, "", probeError);
                return new Result(0, uname, "");
            }
            if (joined.contains("vlx-target-probe"))
                return new Result(processExists ? 0 : 1, "", "");
            if (joined.contains("/exe")) {
                return new Result(0, javaBinary, "");
            }
            if (joined.contains("-version")) {
                return new Result(0, "", javaVersion);
            }
            if (joined.contains("vlx-probe-")) {
                return workDirWritable ? new Result(0, "", "") : new Result(1, "", "noexec");
            }
            if (joined.contains("stat -c %U")) {
                return new Result(0, processUser, "");
            }
            if (joined.contains("id -un")) {
                return new Result(0, currentUser, "");
            }
            if (joined.contains("RemoteAttachMain")) {
                return new Result(0, attachResult, "");
            }
            return new Result(0, "", "");
        }

        @Override
        public void copyIn(Path local, String remotePath) {
            copiedIn.add(local.getFileName().toString());
        }

        @Override
        public void copyOut(String remotePath, Path local) {
        }

        @Override
        public AutoCloseable forwardRemoteToLocal(int remotePort, int localPort) {
            return () -> {
            };
        }

        @Override
        public void close() {
        }
    }

    private RemoteAttach.Request request() throws IOException {
        Files.createFile(dir.resolve("libvlxagent.so"));
        RemoteAttach.Request request = new RemoteAttach.Request();
        request.pid = "1234";
        request.agentOptions = "cpu=true,output=/tmp/x.vlxsnap";
        request.localAgentDir = dir;
        return request;
    }

    private static final class Captured {
        final boolean ok;
        final String out;
        final String err;

        Captured(boolean ok, String out, String err) {
            this.ok = ok;
            this.out = out;
            this.err = err;
        }
    }

    private Captured run(ScriptedTransport transport, RemoteAttach.Request request)
            throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        boolean ok = RemoteAttach.run(transport, request,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Captured(ok, out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void happyPathPrintsEveryStage() throws Exception {
        Captured result = run(new ScriptedTransport(), request());
        assertTrue(result.ok, result.err);
        // Report each stage so users can tell where a failed attach stopped.
        assertTrue(result.out.contains("System  linux x86_64"), result.out);
        assertTrue(result.out.contains("Java 21"), result.out);
        assertTrue(result.out.contains("verified writable and executable"), result.out);
        assertTrue(result.out.contains("Upload"), result.out);
        assertTrue(result.out.contains("Attached."), result.out);
    }

    @Test
    void uploadsOnlyNativeLibraryAndAttachHelperJar() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        run(transport, request());
        assertTrue(transport.copiedIn.contains("libvlxagent.so"),
                "Actually uploaded: " + transport.copiedIn);
        assertTrue(transport.copiedIn.stream().anyMatch(n -> n.endsWith(".jar")),
                "Attach helper JAR should also be uploaded; actually uploaded: " + transport.copiedIn);
        assertEquals(2, transport.copiedIn.size(),
                "Only these two artifacts should be uploaded when no Java agent is requested");
    }

    @Test
    void optionalJavaAgentIsUploadedLoadedSeparatelyAndRetainedWhileAlive() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        RemoteAttach.Request request = request();
        request.localJavaAgent = Files.write(dir.resolve("java agent.jar"), new byte[]{1, 2, 3});
        assertTrue(run(transport, request).ok);
        assertEquals(3, transport.copiedIn.size());
        List<String> attach = transport.executed.stream()
                .filter(cmd -> cmd.contains(RemoteAttachMain.class.getName())).findFirst().orElseThrow();
        assertEquals(request.remoteWorkDir + "/vlx-agent.jar", attach.get(attach.size() - 1));
        assertTrue(transport.executed.contains(List.of("chmod", "600", request.remoteWorkDir + "/vlx-agent.jar")));
        assertFalse(transport.executed.stream().anyMatch(cmd -> cmd.contains("rm")
                && cmd.contains(request.remoteWorkDir + "/vlx-agent.jar")));
    }

    @Test
    void standaloneJavaAgentOptionsArePassedWithoutAlteringNativeOptions() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        RemoteAttach.Request request = request();
        request.localJavaAgent = Files.write(dir.resolve("java agent.jar"), new byte[]{1, 2, 3});
        request.javaAgentOptions = "probes=grpc:grpcclient,trace=false,traceinject=off";
        String nativeOptions = request.agentOptions;
        assertTrue(run(transport, request).ok);
        List<String> attach = transport.executed.stream()
                .filter(cmd -> cmd.contains(RemoteAttachMain.class.getName())).findFirst().orElseThrow();
        int entry = attach.indexOf(RemoteAttachMain.class.getName());
        assertEquals(nativeOptions, attach.get(entry + 3));
        assertEquals(request.remoteWorkDir + "/vlx-agent.jar", attach.get(entry + 4));
        assertEquals(request.javaAgentOptions, attach.get(entry + 5));
        assertEquals(entry + 6, attach.size());
    }

    @Test
    void standaloneJavaOptionsWithoutJavaAgentFileFailBeforeTouchingRemote() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        RemoteAttach.Request request = request();
        request.javaAgentOptions = "trace=true";
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> run(transport, request));
        assertTrue(transport.executed.isEmpty());
        assertTrue(transport.copiedIn.isEmpty());
    }

    @Test
    void missingLocalJavaAgentFailsBeforeTouchingRemote() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        RemoteAttach.Request request = request();
        request.localJavaAgent = dir.resolve("missing.jar");
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> run(transport, request));
        assertTrue(transport.executed.isEmpty());
        assertTrue(transport.copiedIn.isEmpty());
    }

    @Test
    void usesTargetJvmOwnJavaBinary() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        transport.javaBinary = "/opt/weird-place/jdk/bin/java";
        run(transport, request());

        boolean used = transport.executed.stream()
                .anyMatch(cmd -> !cmd.isEmpty() && cmd.get(0).equals("/opt/weird-place/jdk/bin/java"));
        assertTrue(used, "Images may contain multiple JDKs; PATH java is not necessarily the target JVM's java");
    }

    @Test
    void deletesAttachHelperJarAfterCompletion() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        run(transport, request());
        boolean removed = transport.executed.stream()
                .anyMatch(cmd -> cmd.contains("rm") && cmd.stream().anyMatch(a -> a.endsWith(".jar")));
        assertTrue(removed, "Temporary attach helper JAR must be cleaned up");
    }

    @Test
    void architectureMismatchListsAvailableLocalLibraries() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        transport.uname = "Darwin arm64";      // Remote is macOS while local dir only has .so
        Captured result = run(transport, request());
        assertFalse(result.ok);
        assertTrue(result.err.contains("Native agent libraries cannot be used across architectures"), result.err);
        assertTrue(result.err.contains("libvlxagent.so"),
                "Should list available local libraries; actual output: " + result.err);
    }

    @Test
    void outdatedJavaVersionExplainsMinimumRequirement() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        transport.javaVersion = "java version \"1.8.0_392\"";
        Captured result = run(transport, request());
        assertFalse(result.ok);
        assertTrue(result.err.contains("Java 8"), result.err);
        assertTrue(result.err.contains("Java 11 or later"), result.err);
    }

    @Test
    void noexecTempDirsExplainUnderlyingMountOption() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        transport.workDirWritable = false;
        Captured result = run(transport, request());
        assertFalse(result.ok);
        assertTrue(result.err.contains("noexec"),
                "Writable directories mounted with noexec fail with Permission denied and must explain noexec; "
                        + "actual output: " + result.err);
    }

    @Test
    void userMismatchReportsBothProcessAndCurrentUsers() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        transport.processUser = "tomcat";
        transport.currentUser = "root";
        Captured result = run(transport, request());
        assertFalse(result.ok);
        assertTrue(result.err.contains("tomcat") && result.err.contains("root"),
                "Both user identities must be reported; actual output: " + result.err);
    }

    @Test
    void missingTargetProcessWarnsAboutContainerPidNamespace() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        transport.javaBinary = "";
        Captured result = run(transport, request());
        assertFalse(result.ok);
        assertTrue(result.err.contains("Container PIDs differ from host PIDs"),
                "Should remind users about container vs. host PID namespaces; actual output: "
                        + result.err);
    }

    @Test
    void attachFailurePreservesRemoteErrorAndListsCommonCauses() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        transport.attachResult = "VLX-FAIL AttachNotSupportedException: "
                + "Unable to open socket file";
        Captured result = run(transport, request());
        assertFalse(result.ok);
        assertTrue(result.err.contains("Unable to open socket file"),
                "Remote attach failure message should be preserved verbatim; actual output: " + result.err);
        assertTrue(result.err.contains("DisableAttachMechanism"), "Should also list common attach failure causes");
    }

    @Test
    void unavailableUnameAbortsBeforeUploadingFiles() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        transport.uname = "";
        Captured result = run(transport, request());
        assertFalse(result.ok);
        assertTrue(result.err.contains("uname"), result.err);
        assertTrue(transport.copiedIn.isEmpty(), "Should not upload files when target OS is unknown");
    }

    @Test
    void podContainerAndPermissionErrorsPreserveDiagnosticsAndStopProbing() throws Exception {
        for (String error : List.of("pods not-found not found", "container wrong is not valid for pod",
                "Forbidden: cannot create resource pods/exec")) {
            ScriptedTransport transport = new ScriptedTransport();
            transport.probeError = error;
            IOException failure = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                    () -> TargetProbe.probe(transport, "1234"));
            assertTrue(failure.getMessage().contains(error));
            assertEquals(1, transport.executed.size());
            assertTrue(transport.copiedIn.isEmpty());
        }
    }

    @Test
    void vanishedLinuxProcessDoesNotFallBackToPathJava() throws Exception {
        ScriptedTransport transport = new ScriptedTransport();
        transport.processExists = false;
        Captured result = run(transport, request());
        assertFalse(result.ok);
        assertTrue(result.err.contains("1234"));
        assertEquals(2, transport.executed.size());
        assertTrue(transport.copiedIn.isEmpty());
    }

    @Test
    void rejectsNonNumericPidBeforeShellExecution() {
        ScriptedTransport transport = new ScriptedTransport();
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> TargetProbe.probe(transport, "1; touch /tmp/unexpected"));
        assertTrue(transport.executed.isEmpty());
    }
}
