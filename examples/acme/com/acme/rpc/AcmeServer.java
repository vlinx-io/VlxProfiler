package com.acme.rpc;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * Real TCP RPC server that decodes requests, computes results, and writes responses.
 *
 * <p>Running a real network server ensures probes measure an actual round trip rather than a
 * buffered or in-process stub, catching any misconfigured probe that intercepts the wrong layer.
 *
 * <p>Binds strictly to IPv4 loopback ({@code 127.0.0.1}), never IPv6.
 */
public final class AcmeServer implements AutoCloseable {

    private final ServerSocket socket;
    private final Thread accepter;
    private volatile boolean running = true;

    public AcmeServer(int port) throws IOException {
        this.socket = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"));
        this.accepter = new Thread(this::acceptLoop, "acme-rpc-accept");
        this.accepter.setDaemon(true);
        this.accepter.start();
    }

    public int port() {
        return socket.getLocalPort();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = socket.accept();
                Thread worker = new Thread(() -> serve(client), "acme-rpc-worker");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                return;   // Server socket closed; exit accept loop.
            }
        }
    }

    private void serve(Socket client) {
        try (Socket held = client;
             DataInputStream in = new DataInputStream(held.getInputStream());
             DataOutputStream out = new DataOutputStream(held.getOutputStream())) {
            held.setTcpNoDelay(true);
            while (running) {
                String[] request;
                try {
                    request = Codec.readRequest(in);
                } catch (EOFException e) {
                    return;   // Client disconnected cleanly.
                }
                Codec.writeResponse(out, handle(request[0], request[1], request[2]));
            }
        } catch (IOException ignored) {
            // Connection closed; nothing further to clean up in the demo target.
        }
    }

    /** Performs lightweight server-side computation rather than echoing inputs directly. */
    private static String handle(String service, String method, String argument) {
        long hash = 17;
        for (int i = 0; i < argument.length(); i++) {
            hash = hash * 31 + argument.charAt(i);
        }
        if ("listOrders".equals(method)) {
            // Deliberately heavier than point lookups so RPC methods separate clearly by latency.
            for (int i = 0; i < 4000; i++) {
                hash ^= hash << 13;
                hash ^= hash >>> 7;
                hash ^= hash << 17;
            }
        }
        return service + "#" + method + "=" + Long.toHexString(hash);
    }

    @Override
    public void close() throws IOException {
        running = false;
        socket.close();
    }
}
