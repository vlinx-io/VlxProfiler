import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Target application for the {@code files}, {@code sockets}, and {@code processes} probes.
 *
 * <p>These three probes instrument JDK boot classes, requiring the probe runtime to
 * be appended to the bootstrap classpath. Because they are disabled by default,
 * enable them explicitly with {@code probes=files:sockets:processes}.
 *
 * <p>Operation counts are exposed as constants so verifiers can assert exact
 * equality rather than merely checking for non-empty output. Both counts and
 * durations must be checked: hooking the wrong layer (e.g., object construction or
 * buffer writes) can produce matching counts while reporting sub-microsecond
 * durations instead of real I/O latency.
 *
 * <h2>Why file I/O exercises two paths</h2>
 *
 * <p>Modern JVM applications perform heavy file I/O through NIO {@code FileChannel}
 * (and JDK class loading reads jimage via memory mapping), bypassing legacy
 * {@code FileInputStream} completely. The NIO section therefore serves as a
 * dedicated verification path that catches file probes which only instrument
 * {@code FileInputStream}.
 *
 * <p>Usage: {@code java BootProbeDemo [workDir]} (defaults to a fresh temp directory).
 */
public class BootProbeDemo {

    /** Number of legacy stream reads. */
    static final int STREAM_READS = 40;
    /** Number of legacy stream writes (must exceed reads so reads never hit EOF early). */
    static final int STREAM_WRITES = 45;
    /** Number of NIO FileChannel reads (verified separately from FileInputStream). */
    static final int CHANNEL_READS = 30;
    /** Number of NIO FileChannel writes (must exceed reads). */
    static final int CHANNEL_WRITES = 35;
    /** Number of NIO SocketChannel request/response rounds. */
    static final int CHANNEL_ROUNDS = 15;
    /** Number of classic Socket request/response rounds. */
    static final int SOCKET_ROUNDS = 10;
    /** Number of subprocesses spawned. */
    static final int PROCESSES = 6;

    /**
     * Executable invoked for subprocess tests; verifiers compare its basename
     * against the recorded probe description.
     *
     * <p>Selected by {@code os.name}: Windows uses {@code cmd.exe} with
     * {@code /c echo}, while POSIX platforms use {@code /bin/echo} directly to
     * avoid {@code PATH} sensitivity.
     */
    static final String PROCESS_COMMAND = isWindows() ? "cmd.exe" : "/bin/echo";

    /** Prefix arguments placed between the executable and the dummy token argument. */
    private static final String[] PROCESS_PREFIX_ARGS = isWindows()
            ? new String[]{"/c", "echo"} : new String[0];

    /** Bytes per read/write; kept below page size so each call issues a real I/O operation. */
    private static final int CHUNK = 256;

    /**
     * Base listening port on 127.0.0.1 for socket tests.
     *
     * <p>Classic sockets bind to {@code PORT + 1} (18798), avoiding ports used by
     * other demo targets.
     */
    private static final int PORT = 18797;

    public static void main(String[] args) throws Exception {
        Path dir = args.length > 0 ? Path.of(args[0])
                : Files.createTempDirectory("vlx-bootprobe");
        Files.createDirectories(dir);
        System.out.println("Work directory: " + dir);

        streamFiles(dir);
        channelFiles(dir);
        channelSockets();
        classicSockets();
        subprocesses();

        System.out.println("BootProbeDemo done:");
        System.out.println("  Legacy streams: reads=" + STREAM_READS + ", writes=" + STREAM_WRITES);
        System.out.println("  NIO channels: reads=" + CHANNEL_READS + ", writes=" + CHANNEL_WRITES);
        System.out.println("  NIO sockets: rounds=" + CHANNEL_ROUNDS);
        System.out.println("  Classic sockets: rounds=" + SOCKET_ROUNDS);
        System.out.println("  Subprocesses: count=" + PROCESSES);
    }

    /** Legacy stream path: FileOutputStream writes followed by FileInputStream reads. */
    private static void streamFiles(Path dir) throws IOException {
        Path file = dir.resolve("stream-target.dat");
        byte[] chunk = new byte[CHUNK];
        try (FileOutputStream out = new FileOutputStream(file.toFile())) {
            for (int i = 0; i < STREAM_WRITES; i++) {
                out.write(chunk, 0, CHUNK);
            }
        }
        try (FileInputStream in = new FileInputStream(file.toFile())) {
            for (int i = 0; i < STREAM_READS; i++) {
                int read = in.read(chunk, 0, CHUNK);
                if (read < 0) {
                    throw new IOException("Unexpected EOF; demo constants are inconsistent");
                }
            }
        }
    }

    /**
     * NIO path: FileChannel reads and writes.
     *
     * <p>Never touches {@code FileInputStream} so probes that omit {@code FileChannel}
     * record zero events here.
     */
    private static void channelFiles(Path dir) throws IOException {
        Path file = dir.resolve("channel-target.dat");
        ByteBuffer buffer = ByteBuffer.allocate(CHUNK);
        // Accessed exclusively through FileChannel so FileInputStream-only probes miss it.
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            for (int i = 0; i < CHANNEL_WRITES; i++) {
                buffer.clear();
                buffer.put(new byte[CHUNK]);
                buffer.flip();
                // Deliberately avoid a retry loop so the exact write call count stays deterministic;
                // a partial write on a regular local file indicates an unexpected failure.
                if (channel.write(buffer) != CHUNK) {
                    throw new IOException("Short write on FileChannel; demo constants are inconsistent");
                }
            }
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            for (int i = 0; i < CHANNEL_READS; i++) {
                buffer.clear();
                if (channel.read(buffer) < 0) {
                    throw new IOException("Unexpected EOF on FileChannel; demo constants are inconsistent");
                }
            }
        }
    }

    /** NIO sockets: the path used by Netty, modern HTTP clients, and most database drivers. */
    private static void channelSockets() throws Exception {
        try (ServerSocketChannel server = ServerSocketChannel.open()) {
            server.bind(new InetSocketAddress("127.0.0.1", PORT));
            Thread echo = new Thread(() -> echoChannel(server), "echo-channel");
            echo.setDaemon(true);
            echo.start();

            try (SocketChannel client = SocketChannel.open()) {
                client.connect(new InetSocketAddress("127.0.0.1", PORT));
                ByteBuffer out = ByteBuffer.allocate(CHUNK);
                ByteBuffer in = ByteBuffer.allocate(CHUNK);
                for (int i = 0; i < CHANNEL_ROUNDS; i++) {
                    out.clear();
                    out.put(new byte[CHUNK]);
                    out.flip();
                    while (out.hasRemaining()) {
                        client.write(out);
                    }
                    in.clear();
                    int total = 0;
                    while (total < CHUNK) {
                        int read = client.read(in);
                        if (read < 0) {
                            throw new IOException("Peer closed connection unexpectedly");
                        }
                        total += read;
                    }
                }
            }
            echo.join(2000);
        }
    }

    private static void echoChannel(ServerSocketChannel server) {
        try (SocketChannel peer = server.accept()) {
            ByteBuffer buffer = ByteBuffer.allocate(CHUNK);
            for (int i = 0; i < CHANNEL_ROUNDS; i++) {
                buffer.clear();
                int total = 0;
                while (total < CHUNK) {
                    int read = peer.read(buffer);
                    if (read < 0) {
                        return;
                    }
                    total += read;
                }
                buffer.flip();
                while (buffer.hasRemaining()) {
                    peer.write(buffer);
                }
            }
        } catch (IOException ignored) {
            // Peer closes on demo teardown; expected.
        }
    }

    /** Classic sockets: Socket.getInputStream() / getOutputStream() backed by NioSocketImpl. */
    private static void classicSockets() throws Exception {
        try (ServerSocket server = new ServerSocket()) {
            server.bind(new InetSocketAddress("127.0.0.1", PORT + 1));
            Thread echo = new Thread(() -> echoSocket(server), "echo-socket");
            echo.setDaemon(true);
            echo.start();

            try (Socket client = new Socket()) {
                client.connect(new InetSocketAddress("127.0.0.1", PORT + 1));
                byte[] chunk = new byte[CHUNK];
                for (int i = 0; i < SOCKET_ROUNDS; i++) {
                    client.getOutputStream().write(chunk, 0, CHUNK);
                    int total = 0;
                    while (total < CHUNK) {
                        int read = client.getInputStream().read(chunk, total, CHUNK - total);
                        if (read < 0) {
                            throw new IOException("Peer closed connection unexpectedly");
                        }
                        total += read;
                    }
                }
            }
            echo.join(2000);
        }
    }

    private static void echoSocket(ServerSocket server) {
        try (Socket peer = server.accept()) {
            byte[] chunk = new byte[CHUNK];
            for (int i = 0; i < SOCKET_ROUNDS; i++) {
                int total = 0;
                while (total < CHUNK) {
                    int read = peer.getInputStream().read(chunk, total, CHUNK - total);
                    if (read < 0) {
                        return;
                    }
                    total += read;
                }
                peer.getOutputStream().write(chunk, 0, CHUNK);
            }
        } catch (IOException ignored) {
            // Peer closes on demo teardown; expected.
        }
    }

    /**
     * Spawns subprocesses.
     *
     * <p>Deliberately passes a secret-looking argument to verify that command-line
     * arguments are never leaked into probe descriptions; only the executable
     * basename of {@link #PROCESS_COMMAND} ({@code echo} or {@code cmd.exe})
     * should be recorded.
     */
    private static void subprocesses() throws Exception {
        for (int i = 0; i < PROCESSES; i++) {
            List<String> command = new ArrayList<>();
            command.add(PROCESS_COMMAND);
            command.addAll(Arrays.asList(PROCESS_PREFIX_ARGS));
            command.add("--token");
            command.add("s3cr3t-" + i);
            Process process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            process.waitFor();
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
