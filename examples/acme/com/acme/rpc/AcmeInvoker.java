package com.acme.rpc;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * Synchronous RPC client. {@link #invoke} is the actual execution layer: it runs the filter chain,
 * sends the request frame, and blocks until the server response arrives.
 *
 * <p>The custom probe intercepts this method rather than a higher-level wrapper so the measured
 * duration includes the full network round trip rather than only buffer writes or lazy setup.
 */
public final class AcmeInvoker implements AutoCloseable {

    private final List<RpcFilter> filters = new ArrayList<>();
    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final RpcInvocation.Peer peer;
    private long calls;

    public AcmeInvoker(String host, int port) throws IOException {
        this.socket = new Socket(host, port);
        this.socket.setTcpNoDelay(true);
        this.in = new DataInputStream(socket.getInputStream());
        this.out = new DataOutputStream(socket.getOutputStream());
        this.peer = new RpcInvocation.Peer(host + ":" + port);
        filters.add(new GuardFilter());
        filters.add(new AccessLogFilter());
    }

    public RpcInvocation.Peer peer() {
        return peer;
    }

    public long calls() {
        return calls;
    }

    /**
     * Sends an RPC request and waits synchronously for the response.
     *
     * <p>Because this method blocks from request write through response read, the custom probe
     * captures the complete round-trip duration.
     */
    public String invoke(RpcInvocation invocation) throws IOException {
        for (RpcFilter filter : filters) {
            if (!filter.before(invocation)) {
                return null;
            }
        }
        calls++;
        String result;
        synchronized (this) {
            // Serialize round trips on the shared connection, matching a synchronous RPC client.
            Codec.writeRequest(out, invocation);
            result = Codec.readResponse(in);
        }
        for (RpcFilter filter : filters) {
            filter.after(invocation, result);
        }
        return result;
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
