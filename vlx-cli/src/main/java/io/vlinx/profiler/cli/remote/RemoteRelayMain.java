package io.vlinx.profiler.cli.remote;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** Java 11-compatible in-container TCP relay: binds loopback only and pipes raw binary traffic over exec stdin/stdout. */
public final class RemoteRelayMain {
    private RemoteRelayMain() { }

    public static void main(String[] args) throws Exception {
        try (ServerSocket listener = new ServerSocket()) {
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),
                    Integer.parseInt(args[0])), 1);
            AtomicReference<Socket> current = new AtomicReference<>();
            CountDownLatch accepted = new CountDownLatch(1);
            Thread input = new Thread(() -> {
                try {
                    byte[] buffer = new byte[16384];
                    int n;
                    while ((n = System.in.read(buffer)) >= 0) {
                        accepted.await();
                        Socket socket = current.get();
                        if (socket == null) break;
                        socket.getOutputStream().write(buffer, 0, n);
                        socket.getOutputStream().flush();
                    }
                } catch (Exception ignored) {
                    // Tear down the whole relay connection when either direction closes; the agent backs off and reconnects automatically.
                } finally {
                    try { listener.close(); } catch (Exception ignored) { }
                    Socket socket = current.get();
                    if (socket != null) try { socket.close(); } catch (Exception ignored) { }
                }
            }, "vlx-relay-input");
            input.setDaemon(true);
            input.start();
            System.err.println("VLX-RELAY-READY");
            try (Socket socket = listener.accept()) {
                current.set(socket);
                accepted.countDown();
                System.err.println("VLX-RELAY-CONNECTED");
                byte[] buffer = new byte[16384];
                int n;
                while ((n = socket.getInputStream().read(buffer)) >= 0) {
                    System.out.write(buffer, 0, n);
                    System.out.flush();
                }
            }
        }
    }
}
