package io.vlinx.profiler.cli.remote;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.*;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import static org.junit.jupiter.api.Assertions.*;

class ContainerRelayTest {
    @TempDir Path dir;
    private static ServerSocket listen() throws IOException {
        for (int i = 0; i < 100; i++) {
            try { return new ServerSocket(ThreadLocalRandom.current().nextInt(10000, 49151),
                    1, InetAddress.getLoopbackAddress()); }
            catch (BindException ignored) { }
        }
        throw new IOException("No available test port");
    }
    private static RemoteTransport localTransport(java.util.function.Supplier<IOException> rejection) {
        return new RemoteTransport() {
            public String describe() { return "local relay test"; }
            public Result exec(List<String> args) { throw new UnsupportedOperationException(); }
            public void copyIn(Path local, String remote) { throw new UnsupportedOperationException(); }
            public void copyOut(String remote, Path local) { throw new UnsupportedOperationException(); }
            public AutoCloseable forwardRemoteToLocal(int a, int b) { throw new UnsupportedOperationException(); }
            public Process startInteractive(List<String> args) throws IOException {
                IOException failure = rejection.get();
                if (failure != null) throw failure;
                return new ProcessBuilder(args).start();
            }
            public void close() { }
        };
    }

    @Test void authRejectionStopsImmediatelyWithoutLeakingServerReason() throws Exception {
        Path jar = dir.resolve("helper.jar");
        RemoteAttach.buildHelperJar(jar);
        var starts = new java.util.concurrent.atomic.AtomicInteger();
        RemoteTransport transport = localTransport(() -> { starts.incrementAndGet(); return null; });
        int remotePort;
        try (ServerSocket available = listen()) { remotePort = available.getLocalPort(); }
        try (ServerSocket backend = listen();
             ContainerRelay relay = new ContainerRelay(transport,
                     Path.of(System.getProperty("java.home"), "bin", "java").toString(), jar.toString(),
                     remotePort, "127.0.0.1", backend.getLocalPort(), true)) {
            backend.setSoTimeout(5000);
            try (Socket agent = new Socket("127.0.0.1", remotePort); Socket server = backend.accept()) {
                io.vlinx.profiler.protocol.FrameCodec.write(server.getOutputStream(),
                        io.vlinx.profiler.protocol.WireProtocol.FRAME_WELCOME,
                        io.vlinx.profiler.protocol.LiveFrames.Welcome.reject("private-token-must-not-appear").encode());
                agent.setSoTimeout(5000);
                var response = io.vlinx.profiler.protocol.FrameCodec.read(agent.getInputStream());
                assertNotNull(response);
                assertFalse(io.vlinx.profiler.protocol.LiveFrames.Welcome.decode(response.payload()).accepted);
            }
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (relay.isRunning() && System.nanoTime() < deadline) Thread.sleep(25);
            assertFalse(relay.isRunning());
            assertNotNull(relay.failure());
            assertTrue(relay.failure().getMessage().contains("token"));
            assertFalse(relay.failure().getMessage().contains("private-token"));
            assertEquals(1, starts.get());
        }
    }

    @Test void tcpConnectionWithoutWelcomeHandshakeDoesNotExtendRecoveryDeadline() throws Exception {
        Path jar = dir.resolve("helper.jar");
        RemoteAttach.buildHelperJar(jar);
        int remotePort;
        try (ServerSocket available = listen()) { remotePort = available.getLocalPort(); }
        try (ServerSocket backend = listen();
             ContainerRelay relay = new ContainerRelay(localTransport(() -> null),
                     Path.of(System.getProperty("java.home"), "bin", "java").toString(), jar.toString(),
                     remotePort, "127.0.0.1", backend.getLocalPort(), true, 700)) {
            backend.setSoTimeout(3000);
            long deadline = System.nanoTime() + 6_000_000_000L;
            while (relay.isRunning() && System.nanoTime() < deadline) {
                Socket agent = null;
                try { agent = new Socket("127.0.0.1", remotePort); }
                catch (ConnectException e) { Thread.sleep(25); continue; }
                try (Socket target = agent; Socket server = backend.accept()) {
                    // TCP is connected, but the server never sends WELCOME; relay must expire on the original deadline.
                    target.setSoTimeout(2500);
                    assertEquals(-1, target.getInputStream().read());
                }
                Thread.sleep(100);
            }
            assertFalse(relay.isRunning());
            assertNotNull(relay.failure());
            assertTrue(relay.failure().getMessage().contains("did not recover"));
        }
    }

    @Test void stoppedStateAndFailureAreObservableWhenTargetDisappears() throws Exception {
        Path jar = dir.resolve("helper.jar");
        RemoteAttach.buildHelperJar(jar);
        var starts = new java.util.concurrent.atomic.AtomicInteger();
        RemoteTransport transport = localTransport(() -> starts.getAndIncrement() == 0 ? null
                : new IOException("Pod target no longer exists"));
        int remotePort;
        try (ServerSocket available = listen()) { remotePort = available.getLocalPort(); }
        try (ServerSocket backend = listen();
             ContainerRelay relay = new ContainerRelay(transport,
                     Path.of(System.getProperty("java.home"), "bin", "java").toString(), jar.toString(),
                     remotePort, "127.0.0.1", backend.getLocalPort())) {
            backend.setSoTimeout(5000);
            try (Socket agent = new Socket("127.0.0.1", remotePort); Socket server = backend.accept()) {
                agent.getOutputStream().write(42);
                server.setSoTimeout(5000);
                assertEquals(42, server.getInputStream().read());
            }
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (relay.isRunning() && System.nanoTime() < deadline) Thread.sleep(25);
            assertFalse(relay.isRunning());
            assertNotNull(relay.failure());
            assertTrue(relay.failure().getMessage().contains("no longer exists"));
        }
        try (ServerSocket released = new ServerSocket()) {
            released.setReuseAddress(true);
            released.bind(new InetSocketAddress("127.0.0.1", remotePort));
        }
    }
    @Test void bidirectionalBinaryTransferReconnectsAndReleasesRemotePortOnClose() throws Exception {
        Path jar = dir.resolve("helper.jar");
        RemoteAttach.buildHelperJar(jar);
        RemoteTransport transport = new RemoteTransport() {
            public String describe() { return "local test"; }
            public Result exec(List<String> args) { throw new UnsupportedOperationException(); }
            public void copyIn(Path local, String remote) { throw new UnsupportedOperationException(); }
            public void copyOut(String remote, Path local) { throw new UnsupportedOperationException(); }
            public AutoCloseable forwardRemoteToLocal(int a, int b) { throw new UnsupportedOperationException(); }
            public Process startInteractive(List<String> args) throws IOException { return new ProcessBuilder(args).start(); }
            public void close() { }
        };
        int remotePort;
        try (ServerSocket available = listen()) { remotePort = available.getLocalPort(); }
        try (ServerSocket backend = listen();
             ContainerRelay relay = new ContainerRelay(transport,
                     Path.of(System.getProperty("java.home"), "bin", "java").toString(), jar.toString(),
                     remotePort, "127.0.0.1", backend.getLocalPort())) {
            backend.setSoTimeout(5000);
            byte[] payload = new byte[65536];
            for (int i = 0; i < payload.length; i++) payload[i] = (byte) i;
            for (int attempt = 0; attempt < 2; attempt++) {
                Socket agent = null;
                long deadline = System.nanoTime() + 5_000_000_000L;
                while (agent == null && System.nanoTime() < deadline) {
                    try { agent = new Socket("127.0.0.1", remotePort); }
                    catch (ConnectException e) { Thread.sleep(25); }
                }
                assertNotNull(agent, "Loopback relay should reopen after disconnect");
                try (Socket target = agent; Socket server = backend.accept()) {
                    target.setSoTimeout(5000); server.setSoTimeout(5000);
                    target.getOutputStream().write(payload);
                    assertArrayEquals(payload, server.getInputStream().readNBytes(payload.length));
                    server.getOutputStream().write(payload);
                    assertArrayEquals(payload, target.getInputStream().readNBytes(payload.length));
                }
                Thread.sleep(600);
            }
        }
        try (ServerSocket released = new ServerSocket()) {
            released.setReuseAddress(true);
            released.bind(new InetSocketAddress("127.0.0.1", remotePort));
            assertEquals(remotePort, released.getLocalPort());
        }
    }
}
