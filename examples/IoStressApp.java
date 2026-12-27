import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Workload generator specifically for I/O wait states.
 *
 * <p>Verifies that when a thread is blocked in a network read or file read—where the JVM
 * reports thread state {@code RUNNABLE}—both the thread timeline and CPU views recognize
 * that the thread is actually waiting on I/O. Each I/O thread remains parked inside a long
 * blocking read rather than doing rapid short reads that a 100 ms poll could easily miss.
 *
 * <p>Four thread categories (first two under test, last two as controls):
 *
 * <ul>
 *   <li>{@code net-reader}: connects to a local loopback server that rarely writes bytes,
 *       keeping the reader blocked in a socket read.
 *   <li>{@code file-reader}: reads from a named pipe (FIFO) whose writer emits one byte
 *       every few seconds, keeping the reader blocked in {@code FileInputStream.read}.
 *       A FIFO is used instead of a regular file because regular file reads usually hit the
 *       OS page cache and complete in microseconds.
 *   <li>{@code cpu-burner}: continuously executes CPU arithmetic without waiting.
 *   <li>{@code sleeper}: continuously sleeps.
 * </ul>
 *
 * <p>Usage: {@code java IoStressApp [seconds]}. The FIFO is created in the system temp
 * directory and removed on exit. The local server binds exclusively to {@code 127.0.0.1}
 * on the first available port starting at 19850.
 */
public class IoStressApp {

    private static volatile boolean running = true;

    private static final AtomicLong netBytes = new AtomicLong();
    private static final AtomicLong fileBytes = new AtomicLong();
    private static final AtomicLong spins = new AtomicLong();

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 30;
        System.out.println("Starting I/O stress workload for " + seconds + " s");
        System.out.println("PID = " + ProcessHandle.current().pid());

        ServerSocket server = openServer();
        int port = server.getLocalPort();
        System.out.println("Local server listening on 127.0.0.1:" + port);

        Path fifo = makeFifo();
        System.out.println("Named pipe: " + (fifo == null ? "unavailable, skipping file I/O readers" : fifo));

        List<Thread> threads = new ArrayList<>();
        threads.add(daemon("acceptor", () -> acceptLoop(server)));
        for (int i = 0; i < 2; i++) {
            threads.add(daemon("net-reader-" + i, () -> netReader(port)));
        }
        if (fifo != null) {
            threads.add(daemon("fifo-writer", () -> fifoWriter(fifo)));
            for (int i = 0; i < 2; i++) {
                threads.add(daemon("file-reader-" + i, () -> fileReader(fifo)));
            }
        }
        threads.add(daemon("cpu-burner", IoStressApp::cpuBurn));
        threads.add(daemon("sleeper", IoStressApp::sleeper));
        threads.forEach(Thread::start);

        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            Thread.sleep(500);
        }
        running = false;
        try {
            server.close();
        } catch (IOException ignored) {
            // Safe to ignore on shutdown.
        }
        for (Thread t : threads) {
            t.join(2000);
        }
        if (fifo != null) {
            Files.deleteIfExists(fifo);
        }
        System.out.printf("Done: net bytes=%d, fifo bytes=%d, cpu rounds=%d%n",
                netBytes.get(), fileBytes.get(), spins.get());
    }

    // ---------------- Network ----------------

    private static ServerSocket openServer() throws IOException {
        // Pick an available non-default port bound strictly to IPv4 loopback.
        for (int port = 19850; port < 19900; port++) {
            try {
                ServerSocket s = new ServerSocket();
                s.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 16);
                return s;
            } catch (IOException retry) {
                // Port in use; try the next one.
            }
        }
        throw new IOException("No available port in range 19850..19899");
    }

    /** Holds accepted connections open and sends one byte every 3 seconds so readers stay blocked. */
    private static void acceptLoop(ServerSocket server) {
        List<Socket> clients = new ArrayList<>();
        while (running) {
            try {
                server.setSoTimeout(300);
                Socket client = server.accept();
                client.setTcpNoDelay(true);
                clients.add(client);
            } catch (IOException timeoutOrClosed) {
                // Accept timeout is expected; socket closure signals shutdown.
            }
            for (Socket c : clients) {
                try {
                    OutputStream out = c.getOutputStream();
                    out.write('.');
                    out.flush();
                } catch (IOException ignored) {
                    // Peer disconnected; ignore.
                }
            }
            sleep(3000);
        }
        for (Socket c : clients) {
            closeQuietly(c);
        }
    }

    private static void netReader(int port) {
        while (running) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2000);
                InputStream in = socket.getInputStream();
                byte[] buf = new byte[64];
                while (running) {
                    int n = in.read();   // Blocks here for most of the thread's lifetime.
                    if (n < 0) {
                        break;
                    }
                    netBytes.addAndGet(1);
                    if (buf.length == 0) {
                        break;
                    }
                }
            } catch (IOException e) {
                sleep(200);
            }
        }
    }

    // ---------------- File ----------------

    /** Creates a named pipe (FIFO), returning null if {@code mkfifo} is unavailable. */
    private static Path makeFifo() {
        try {
            Path path = Path.of(System.getProperty("java.io.tmpdir"),
                    "vlx-io-probe-" + ProcessHandle.current().pid() + ".fifo");
            Files.deleteIfExists(path);
            Process p = new ProcessBuilder("mkfifo", path.toString())
                    .redirectErrorStream(true).start();
            if (p.waitFor() != 0 || !Files.exists(path)) {
                return null;
            }
            return path;
        } catch (Exception e) {
            return null;
        }
    }

    private static void fifoWriter(Path fifo) {
        // Opening the write end of a FIFO blocks until a reader opens the read end.
        try (OutputStream out = new FileOutputStream(fifo.toFile())) {
            while (running) {
                out.write('x');
                out.flush();
                sleep(2000);
            }
        } catch (IOException ignored) {
            // Readers closed; nothing more to write.
        }
    }

    private static void fileReader(Path fifo) {
        while (running) {
            try (InputStream in = new FileInputStream(fifo.toFile())) {
                byte[] buf = new byte[16];
                while (running) {
                    int n = in.read(buf);   // Blocks here for most of the thread's lifetime.
                    if (n < 0) {
                        break;
                    }
                    fileBytes.addAndGet(n);
                }
            } catch (IOException e) {
                sleep(200);
            }
        }
    }

    // ---------------- Controls ----------------

    private static void cpuBurn() {
        long acc = 1;
        while (running) {
            for (int i = 0; i < 1_000_000; i++) {
                acc = acc * 31 + i;
                acc ^= acc >>> 7;
            }
            spins.incrementAndGet();
        }
        if (acc == 42) {
            System.out.println("Unreachable guard to prevent dead-code elimination");
        }
    }

    private static void sleeper() {
        while (running) {
            sleep(500);
        }
    }

    // ---------------- Helpers ----------------

    private static Thread daemon(String name, Runnable body) {
        Thread t = new Thread(body, name);
        t.setDaemon(true);
        return t;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Ignore close errors during shutdown.
        }
    }
}
