import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Measures per-call overhead in nanoseconds for boot-classpath probe instrumentation.
 *
 * <p>Targets {@code FileInputStream.read(byte[], int, int)} (instrumented by the
 * files probe) under two workloads:
 *
 * <ul>
 *   <li><b>empty</b>: {@code read(buf, 0, 0)}. With length 0 the JDK returns
 *       immediately without issuing a syscall. This isolates pure instrumentation
 *       overhead because the uninstrumented call takes only tens of nanoseconds.</li>
 *   <li><b>real</b>: reads 4 KB chunks from a file already resident in the OS page
 *       cache. This measures realistic relative overhead, where each read takes
 *       hundreds of nanoseconds and probe overhead is only a few percent.</li>
 * </ul>
 *
 * <p>Reporting both modes avoids a misleading picture: empty reads highlight
 * absolute call overhead, while real reads show relative cost under actual I/O.
 *
 * <p><b>Each mode must run in its own JVM.</b> Running both in one process skews
 * the second mode because per-thread-per-second probe rate limiting gets exhausted
 * by the first workload, causing the second workload to hit the cheap dropped-event
 * fast path.
 *
 * <p>Prints {@code <value> ns/call} to stdout.
 *
 * <p>Usage: {@code java BootProbeCostBench <empty|real> [rounds]}
 */
public class BootProbeCostBench {

    private static final int CHUNK = 4096;

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "empty";
        int rounds = args.length > 1 ? Integer.parseInt(args[1]) : 200_000;

        Path file = Files.createTempFile("vlx-bootprobe-bench", ".dat");
        file.toFile().deleteOnExit();
        byte[] payload = new byte[CHUNK * 64];
        Files.write(file, payload);

        byte[] buffer = new byte[CHUNK];

        // Warm up so measurements reflect JIT-compiled steady state rather than interpretation.
        //
        // Warmup also consumes probe rate-limit quota, so run benchmarks with
        // maxeventspersecond=0 to prevent the timed pass from hitting the dropped fast path.
        if ("real".equals(mode)) {
            realRead(file, buffer, Math.min(rounds, 5_000));
            System.out.printf("%.1f ns/call%n", realRead(file, buffer, rounds));
        } else {
            emptyRead(file, buffer, Math.min(rounds, 50_000));
            System.out.printf("%.1f ns/call%n", emptyRead(file, buffer, rounds));
        }
    }

    /** Zero-length read: skips syscalls to isolate instrumentation overhead. */
    private static double emptyRead(Path file, byte[] buffer, int rounds) throws IOException {
        try (FileInputStream in = new FileInputStream(file.toFile())) {
            long start = System.nanoTime();
            for (int i = 0; i < rounds; i++) {
                in.read(buffer, 0, 0);
            }
            return (System.nanoTime() - start) / (double) rounds;
        }
    }

    /** Reads 4 KB chunks from the page cache, reopening on EOF to keep cost uniform. */
    private static double realRead(Path file, byte[] buffer, int rounds) throws IOException {
        long elapsed = 0;
        int done = 0;
        while (done < rounds) {
            try (FileInputStream in = new FileInputStream(file.toFile())) {
                long start = System.nanoTime();
                int read;
                int inThisPass = 0;
                while (done < rounds && (read = in.read(buffer, 0, CHUNK)) > 0) {
                    done++;
                    inThisPass++;
                }
                elapsed += System.nanoTime() - start;
                if (inThisPass == 0) {
                    break;
                }
            }
        }
        return done == 0 ? 0 : elapsed / (double) done;
    }
}
