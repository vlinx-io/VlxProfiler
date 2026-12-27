package io.vlinx.profiler.cli.remote;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import io.vlinx.profiler.protocol.FrameCodec;
import io.vlinx.profiler.protocol.LiveFrames;
import io.vlinx.profiler.protocol.WireProtocol;

/** Reconnectable exec-channel relay handle that releases the in-container loopback port via stdin EOF on close. */
public final class ContainerRelay implements AutoCloseable {
    private final RemoteTransport transport;
    private final List<String> command;
    private final String host;
    private final int port;
    private final boolean requireWelcome;
    private final long recoveryMillis;
    private volatile boolean closed;
    private volatile Process process;
    private volatile Socket socket;
    private volatile IOException failure;
    private final Thread worker;

    public ContainerRelay(RemoteTransport transport, String javaBinary, String helper,
                          int remotePort, String host, int localPort) throws IOException {
        this(transport, javaBinary, helper, remotePort, host, localPort, false);
    }

    public ContainerRelay(RemoteTransport transport, String javaBinary, String helper,
                          int remotePort, String host, int localPort, boolean requireWelcome) throws IOException {
        this(transport, javaBinary, helper, remotePort, host, localPort, requireWelcome, 120_000);
    }

    ContainerRelay(RemoteTransport transport, String javaBinary, String helper,
                   int remotePort, String host, int localPort, boolean requireWelcome,
                   long recoveryMillis) throws IOException {
        if (recoveryMillis <= 0) throw new IllegalArgumentException("Recovery deadline must be positive");
        this.transport = transport;
        this.host = host;
        this.port = localPort;
        this.requireWelcome = requireWelcome;
        this.recoveryMillis = recoveryMillis;
        List<String> command = new ArrayList<>(RemoteAttach.helperJava(javaBinary, helper));
        command.addAll(List.of(RemoteRelayMain.class.getName(), Integer.toString(remotePort)));
        this.command = List.copyOf(command);
        Attempt first = start();
        worker = new Thread(() -> run(first), "vlx-container-relay");
        worker.setDaemon(true);
        worker.start();
    }

    private static final class Attempt {
        final Process process;
        final CompletableFuture<Void> connected = new CompletableFuture<>();
        volatile boolean accepted;
        Attempt(Process process) { this.process = process; }
    }

    private Attempt start() throws IOException {
        Process child = transport.startInteractive(command);
        process = child;
        Attempt attempt = new Attempt(child);
        CompletableFuture<Void> ready = new CompletableFuture<>();
        StringBuilder diagnostic = new StringBuilder();
        Thread status = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(child.getErrorStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.equals("VLX-RELAY-READY")) ready.complete(null);
                    if (line.equals("VLX-RELAY-CONNECTED")) attempt.connected.complete(null);
                    if (!line.startsWith("VLX-RELAY-") && diagnostic.length() < 2048)
                        diagnostic.append(line, 0, Math.min(line.length(), 2048 - diagnostic.length()))
                                .append(' ');
                }
            } catch (IOException ignored) { }
            IOException ended = new IOException("Container relay process exited; check loopback port, target JVM, and exec permissions: "
                    + diagnostic.toString().trim());
            ready.completeExceptionally(ended);
            attempt.connected.completeExceptionally(ended);
        }, "vlx-container-relay-status");
        status.setDaemon(true);
        status.start();
        try { ready.get(10, TimeUnit.SECONDS); }
        catch (Exception e) {
            stop(child);
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IOException("Failed to start container live relay: " + cause.getMessage(), e);
        }
        if (closed) { stop(child); throw new IOException("Relay is closed"); }
        return attempt;
    }

    private void run(Attempt attempt) {
        long disconnectedSince = System.nanoTime();
        while (!closed) {
            boolean connectedThisAttempt = false;
            try {
                attempt.connected.get(30, TimeUnit.SECONDS);
                Socket local = new Socket();
                socket = local;
                local.connect(new InetSocketAddress(host, port), 3000);
                local.setTcpNoDelay(true);
                connectedThisAttempt = !requireWelcome;
                Process child = attempt.process;
                Attempt activeAttempt = attempt;
                Thread upstream = new Thread(() -> {
                    try {
                        if (requireWelcome) {
                            // A raw TCP connection alone does not count as recovery, and an auth rejection must not trigger retries.
                            local.setSoTimeout((int) Math.min(10_000, recoveryMillis));
                            FrameCodec.Frame frame = FrameCodec.read(local.getInputStream());
                            if (frame == null || frame.type() != WireProtocol.FRAME_WELCOME)
                                throw new IOException("Analysis server did not return a valid handshake");
                            LiveFrames.Welcome welcome = LiveFrames.Welcome.decode(frame.payload());
                            if (!welcome.accepted) {
                                // Do not echo arbitrary server text into diagnostics to avoid leaking sensitive tokens.
                                failure = new IOException("Analysis server rejected agent authentication; please check the token file");
                            }
                            FrameCodec.write(child.getOutputStream(), frame.type(), frame.payload());
                            if (!welcome.accepted) return;
                            activeAttempt.accepted = true;
                            local.setSoTimeout(0);
                        }
                        copy(local.getInputStream(), child.getOutputStream());
                    }
                    catch (IOException ignored) { }
                    finally { stop(child); closeSocket(local); }
                }, "vlx-container-relay-command");
                upstream.setDaemon(true);
                upstream.start();
                copy(child.getInputStream(), local.getOutputStream());
            } catch (Exception ignored) {
                // Re-establish the exec relay channel after disconnect; agent-side reconnect remains handled by the agent.
            } finally {
                closeSocket(socket);
                stop(attempt.process);
                if (connectedThisAttempt || attempt.accepted) disconnectedSince = System.nanoTime();
            }
            if (closed || failure != null) break;
            if (System.nanoTime() - disconnectedSince > TimeUnit.MILLISECONDS.toNanos(recoveryMillis)) {
                failure = new IOException("Container live relay did not recover within " + recoveryMillis / 1000
                        + " s and stopped; please check the target process and analysis server");
                System.err.println(failure.getMessage());
                break;
            }
            try { Thread.sleep(500); attempt = start(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            catch (IOException e) {
                failure = e;
                System.err.println("Container live relay stopped: " + e.getMessage());
                break;
            }
        }
    }

    /** Used for CLI lifecycle monitoring so a stopped relay with an error is not mistaken for an active session. */
    public boolean isRunning() { return !closed && worker.isAlive(); }

    public IOException failure() { return failure; }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[16384];
        int n;
        while ((n = in.read(buffer)) >= 0) { out.write(buffer, 0, n); out.flush(); }
    }

    private static void closeSocket(Socket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }

    private static void stop(Process process) {
        if (process == null) return;
        try { process.getOutputStream().close(); } catch (IOException ignored) { }
        try { if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); process.destroyForcibly(); }
    }

    @Override public void close() {
        closed = true;
        closeSocket(socket);
        stop(process);
        worker.interrupt();
    }
}
