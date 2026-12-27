package io.vlinx.profiler.cli;

import io.vlinx.profiler.cli.remote.RemoteAttach;
import io.vlinx.profiler.cli.remote.RemoteTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
class AttachTunnelLifecycleTest {
    private static final class Transport implements RemoteTransport {
        final List<List<String>> commands = new ArrayList<>();
        String state = "alive";
        boolean denied;
        @Override public String describe() { return "test target"; }
        @Override public Result exec(List<String> command) {
            commands.add(command);
            if (command.get(0).equals("sh"))
                return denied ? new Result(1, "", "exec permission denied") : new Result(0, state, "");
            return new Result(0, "", "");
        }
        @Override public void copyIn(Path local, String remote) { fail("unexpected upload"); }
        @Override public void copyOut(String remote, Path local) { fail("unexpected download"); }
        @Override public AutoCloseable forwardRemoteToLocal(int remote, int local) { throw new AssertionError(); }
        @Override public void close() { }
    }

    private static RemoteAttach.Request request(AutoCloseable tunnel) {
        RemoteAttach.Request r = new RemoteAttach.Request();
        r.pid = "1234";
        r.remoteWorkDir = "/tmp/vlx-1234-5678";
        r.liveTunnel = tunnel;
        return r;
    }

    private static void assertCredentialsRemoved(Transport t) {
        assertTrue(t.commands.contains(List.of("rm", "-f", "--",
                "/tmp/vlx-1234-5678/vlx-attach.jar", "/tmp/vlx-1234-5678/agent-token.txt")));
    }

    @Test void eofClosesTunnelAndCleansCredentialsWhileRetainingAgentLibrary() throws Exception {
        Transport t = new Transport();
        AtomicInteger closed = new AtomicInteger();
        AttachCommand.holdTunnel(t, request(closed::incrementAndGet), "127.0.0.1:21128",
                new ByteArrayInputStream(new byte[0]), 10);
        assertEquals(1, closed.get());
        assertCredentialsRemoved(t);
        assertFalse(t.commands.stream().anyMatch(c -> c.contains("-rf")));
        assertFalse(t.commands.stream().anyMatch(c -> c.get(0).equals("kill")));
    }

    @Test void targetExitCheckedByExplicitPidClosesTunnelAndRemovesDirectory() throws Exception {
        Transport t = new Transport(); t.state = "gone";
        AtomicInteger closed = new AtomicInteger();
        try (PipedInputStream input = new PipedInputStream(); PipedOutputStream keepOpen = new PipedOutputStream(input)) {
            AttachCommand.holdTunnel(t, request(closed::incrementAndGet), "127.0.0.1:21128", input, 10);
        }
        assertEquals(1, closed.get());
        assertCredentialsRemoved(t);
        List<String> probe = t.commands.stream().filter(c -> c.get(0).equals("sh")).findFirst().orElseThrow();
        assertEquals("1234", probe.get(probe.size() - 1));
        assertTrue(probe.get(2).contains("kill -0"));
        assertTrue(t.commands.contains(List.of("rm", "-rf", "--", "/tmp/vlx-1234-5678")));
    }

    @Test void execPermissionFailureReportsErrorAndRetainsUnconfirmedAgentLibrary() throws Exception {
        Transport t = new Transport(); t.denied = true;
        AtomicInteger closed = new AtomicInteger();
        try (PipedInputStream input = new PipedInputStream(); PipedOutputStream keepOpen = new PipedOutputStream(input)) {
            IOException error = assertThrows(IOException.class, () -> AttachCommand.holdTunnel(t,
                    request(closed::incrementAndGet), "127.0.0.1:21128", input, 10));
            assertTrue(error.getMessage().contains("exec permission denied"));
        }
        assertEquals(1, closed.get());
        assertCredentialsRemoved(t);
        assertFalse(t.commands.stream().anyMatch(c -> c.contains("-rf")));
    }

    @Test void tunnelCloseFailureStillCleansCredentialsAndPropagatesError() {
        Transport t = new Transport();
        IOException error = assertThrows(IOException.class, () -> AttachCommand.holdTunnel(t,
                request(() -> { throw new IOException("close failed"); }), "127.0.0.1:21128",
                new ByteArrayInputStream(new byte[0]), 10));
        assertEquals("close failed", error.getMessage());
        assertCredentialsRemoved(t);
    }

    @Test void stdinReadFailureClosesTunnelAndCleansCredentials() {
        Transport t = new Transport(); AtomicInteger closed = new AtomicInteger();
        InputStream broken = new InputStream() {
            @Override public int read() throws IOException { throw new IOException("input failed"); }
        };
        IOException error = assertThrows(IOException.class, () -> AttachCommand.holdTunnel(t,
                request(closed::incrementAndGet), "127.0.0.1:21128", broken, 10));
        assertEquals("input failed", error.getMessage());
        assertEquals(1, closed.get());
        assertCredentialsRemoved(t);
    }

    @Test void cleanupAfterPullRetainsAgentFilesWhileTargetIsAlive() throws Exception {
        Transport t = new Transport();
        AttachCommand.cleanupAfterPull(t, request(() -> { }));
        assertCredentialsRemoved(t);
        assertFalse(t.commands.stream().anyMatch(c -> c.contains("-rf")));
        List<String> probe = t.commands.stream().filter(c -> c.get(0).equals("sh")).findFirst().orElseThrow();
        assertEquals("1234", probe.get(probe.size() - 1));
    }

    @Test void cleanupAfterPullRemovesDirectoryAfterConfirmingTargetExit() throws Exception {
        Transport t = new Transport(); t.state = "gone";
        AttachCommand.cleanupAfterPull(t, request(() -> { }));
        assertCredentialsRemoved(t);
        assertTrue(t.commands.contains(List.of("rm", "-rf", "--", "/tmp/vlx-1234-5678")));
    }

    @Test void cleanupAfterPullFailsAndRetainsDirectoryWhenTargetStateCannotBeConfirmed() {
        Transport t = new Transport(); t.denied = true;
        assertThrows(IOException.class, () -> AttachCommand.cleanupAfterPull(t, request(() -> { })));
        assertCredentialsRemoved(t);
        assertFalse(t.commands.stream().anyMatch(c -> c.contains("-rf")));
    }
}
