package io.vlx.bench;

import java.io.IOException;
import java.io.PrintWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Target JVM process for benchmarks: runs a single workload inside one JVM and writes
 * per-iteration timings as JSON.
 *
 * <p>This class only executes a single fork and records raw measurements; multi-fork orchestration,
 * agent configuration switching, and statistical aggregation live in the external Python driver.
 * Attaching {@code -agentpath} is a process-level choice that requires spawning fresh JVMs outside,
 * whereas in-process concerns (warmup, timing, latency histograms) belong naturally in Java.
 *
 * <p>Usage:
 * <pre>
 *   java -cp classes io.vlx.bench.Bench --workload=cpu --ops=50000000 \
 *        --warmup=8 --measure=12 --out=/path/result.json
 *   java -cp classes io.vlx.bench.Bench --workload=cpu --calibrate --target-ms=400
 * </pre>
 */
public final class Bench {

    public static void main(String[] args) throws Exception {
        Options options = Options.parse(args);
        String name = options.require("workload");
        Workload workload = create(name);
        workload.setup(options);

        try {
            if (options.flag("calibrate")) {
                calibrate(workload, options);
            } else {
                measure(workload, options);
            }
        } finally {
            workload.teardown();
        }
    }

    static Workload create(String name) {
        switch (name) {
            case "cpu": return new CpuWorkload();
            case "alloc": return new AllocWorkload();
            case "io": return new IoWorkload();
            case "lock": return new LockWorkload();
            case "threads": return new ThreadsWorkload();
            case "jdbc": return new JdbcWorkload();
            default: throw new IllegalArgumentException("Unknown workload: " + name);
        }
    }

    /**
     * Calibrate the operation count per iteration so each iteration takes roughly {@code target-ms}.
     *
     * <p>Calibration must run once in an uninstrumented baseline JVM, and all four configurations
     * then share that exact operation count so they perform identical work. Calibrating each
     * configuration independently would let instrumented runs do fewer operations and hide agent
     * overhead inside calibration.
     */
    private static void calibrate(Workload workload, Options options) throws Exception {
        long targetMs = options.num("target-ms", 400);
        // Multi-threaded workloads require ops divisible by thread count to avoid per-round truncation drift.
        long align = Math.max(1, options.num("align", 1));

        // Measure the fixed per-iteration overhead upfront and subtract it from all subsequent steps.
        //
        // Multi-threaded workloads cross two barriers per iteration; waking and joining 256 threads
        // across four cores costs tens of milliseconds regardless of how much work is performed.
        // Without subtracting that fixed cost, the doubling loop exited as soon as total elapsed time
        // exceeded one quarter of target-ms -- which the threads workload hit on its very first probe
        // of 1024 ops due purely to barrier latency. Treating (barrier time / 1024) as the per-op cost
        // underestimated ops by several orders of magnitude (e.g., 38,400 ops instead of ~150M),
        // turning the benchmark into a scheduler noise test with 4x median spread across forks.
        //
        // Worse, linear extrapolation cannot self-correct inside the barrier-dominated regime because
        // elapsed time barely changes with op count. Subtracting fixed overhead isolates the linear
        // work component before extrapolating.
        long overhead = fixedOverhead(workload, align);

        long ops = Math.max(align, 1024);
        long elapsed = 0;
        // Double ops until the net work time (elapsed minus fixed overhead) exceeds 1/4 of target-ms.
        for (int i = 0; i < 40; i++) {
            long t0 = System.nanoTime();
            sink(workload.run(ops));
            elapsed = System.nanoTime() - t0;
            if (elapsed - overhead > targetMs * 250_000L) break;
            ops *= 2;
        }
        double perOp = Math.max(1e-6, (elapsed - overhead) / (double) ops);
        long result = Math.max(align, Math.round(targetMs * 1_000_000.0 / perOp));

        // The initial doubling probe ran on cold bytecode, overestimating per-op cost and producing a
        // conservative op count. Re-measure fixed overhead and refine the op count once JIT-warmed.
        //
        // Refinement must iterate rather than extrapolate once: single-step extrapolation is accurate
        // only when actual work already dominates elapsed time. If fixed overhead still dominates,
        // one proportional step can remain well below target-ms (e.g., stopping at ~3M ops / 31 ms
        // instead of 400 ms on the threads workload). Repeat up to 6 times until net work reaches at
        // least half of target-ms.
        overhead = fixedOverhead(workload, align);
        for (int attempt = 0; attempt < 6; attempt++) {
            long last = 0;
            for (int i = 0; i < 3; i++) {
                long t0 = System.nanoTime();
                sink(workload.run(result));
                last = System.nanoTime() - t0;
            }
            double work = last - overhead;
            if (work >= targetMs * 500_000.0) {
                // Net work exceeds half of target-ms; linear extrapolation is now reliable.
                result = Math.max(align, Math.round(result * (targetMs * 1_000_000.0 / work)));
                break;
            }
            // Fixed overhead still dominates. Scale up proportionally while at least doubling so
            // noisy or negative net-work estimates still make forward progress.
            double factor = work > 0 ? Math.min(targetMs * 1_000_000.0 / work, 64.0) : 8.0;
            result = Math.max(result * 2, Math.round(result * factor));
        }

        if (align > 1) result = Math.max(align, result / align * align);
        System.out.println(result);
    }

    /**
     * Estimate the workload-independent per-iteration cost (barrier synchronization, thread wakeup).
     *
     * <p>Runs several minimal-work iterations (one op per thread) and takes the minimum elapsed time.
     * Using the minimum rather than the mean captures the lower bound of fixed overhead; scheduler
     * stalls would inflate a mean estimate, over-subtract from elapsed time, and over-scale ops.
     */
    private static long fixedOverhead(Workload workload, long align) throws Exception {
        long best = Long.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            long t0 = System.nanoTime();
            sink(workload.run(align));
            best = Math.min(best, System.nanoTime() - t0);
        }
        return best;
    }

    private static void measure(Workload workload, Options options) throws Exception {
        long ops = options.num("ops", 0);
        if (ops <= 0) throw new IllegalArgumentException("--ops is required; run with --calibrate first");
        int warmup = options.intVal("warmup", 8);
        int measure = options.intVal("measure", 12);

        JitterProbe jitter = new JitterProbe();
        jitter.start();

        List<Long> warmupNanos = new ArrayList<>();
        for (int i = 0; i < warmup; i++) {
            long t0 = System.nanoTime();
            sink(workload.run(ops));
            warmupNanos.add(System.nanoTime() - t0);
        }

        // Discard warmup samples: JIT compilation and heap sizing have not stabilized yet.
        workload.resetLatency();
        jitter.beginRecording();
        long gcCountBefore = gcCount();
        long gcTimeBefore = gcTimeMillis();
        long cpuBefore = processCpuNanos();

        List<Long> measuredNanos = new ArrayList<>();
        List<Long> measuredWallMillis = new ArrayList<>();
        for (int i = 0; i < measure; i++) {
            // Record both clocks: on macOS System.nanoTime() uses mach_absolute_time, which pauses
            // across system sleep, whereas currentTimeMillis() tracks wall-clock time. A large
            // divergence between the two flags iterations invalidated by machine sleep.
            long w0 = System.currentTimeMillis();
            long t0 = System.nanoTime();
            sink(workload.run(ops));
            measuredNanos.add(System.nanoTime() - t0);
            measuredWallMillis.add(System.currentTimeMillis() - w0);
        }

        long cpuAfter = processCpuNanos();
        long gcCountAfter = gcCount();
        long gcTimeAfter = gcTimeMillis();
        jitter.endRecording();
        jitter.stop();

        writeJson(options, workload, ops, warmupNanos, measuredNanos, measuredWallMillis,
                gcCountAfter - gcCountBefore, gcTimeAfter - gcTimeBefore,
                cpuAfter - cpuBefore, jitter.histogram());
    }

    private static void writeJson(Options options, Workload workload, long ops,
                                  List<Long> warmupNanos, List<Long> measuredNanos,
                                  List<Long> measuredWallMillis,
                                  long gcCount, long gcMillis, long cpuNanos,
                                  Histogram jitter) throws IOException {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\n");
        sb.append("  \"workload\": \"").append(workload.name()).append("\",\n");
        sb.append("  \"description\": \"").append(escape(workload.description())).append("\",\n");
        sb.append("  \"config\": \"").append(escape(options.str("config", "unknown"))).append("\",\n");
        sb.append("  \"fork\": ").append(options.num("fork", 0)).append(",\n");
        sb.append("  \"ops_per_iteration\": ").append(ops).append(",\n");
        sb.append("  \"bytes_per_op\": ").append(workload.bytesPerOp()).append(",\n");
        sb.append("  \"jvm_version\": \"").append(escape(System.getProperty("java.version"))).append("\",\n");
        sb.append("  \"available_processors\": ")
          .append(Runtime.getRuntime().availableProcessors()).append(",\n");
        sb.append("  \"jvm_args\": ").append(jsonStrings(
                ManagementFactory.getRuntimeMXBean().getInputArguments())).append(",\n");
        sb.append("  \"warmup_nanos\": ").append(jsonLongs(warmupNanos)).append(",\n");
        sb.append("  \"measured_nanos\": ").append(jsonLongs(measuredNanos)).append(",\n");
        sb.append("  \"measured_wall_millis\": ")
          .append(jsonLongs(measuredWallMillis)).append(",\n");
        sb.append("  \"gc_count\": ").append(gcCount).append(",\n");
        sb.append("  \"gc_millis\": ").append(gcMillis).append(",\n");
        sb.append("  \"process_cpu_nanos\": ").append(cpuNanos).append(",\n");
        sb.append("  \"jitter_hist\": ").append(jitter.toJson());
        Histogram latency = workload.opLatency();
        if (latency != null) {
            sb.append(",\n  \"op_latency_hist\": ").append(latency.toJson());
        }
        sb.append("\n}\n");

        String out = options.str("out", null);
        if (out == null) {
            System.out.print(sb);
        } else {
            Path path = Path.of(out);
            Files.createDirectories(path.toAbsolutePath().getParent());
            try (PrintWriter w = new PrintWriter(
                    Files.newBufferedWriter(path, StandardCharsets.UTF_8))) {
                w.print(sb);
            }
        }
    }

    // ---- Helpers ----

    /** Store checksums into a volatile field so the JIT cannot dead-code-eliminate workload loops. */
    private static volatile long blackhole;

    private static void sink(long value) {
        blackhole ^= value;
    }

    private static long gcCount() {
        long n = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = b.getCollectionCount();
            if (c > 0) n += c;
        }
        return n;
    }

    private static long gcTimeMillis() {
        long n = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            long t = b.getCollectionTime();
            if (t > 0) n += t;
        }
        return n;
    }

    private static long processCpuNanos() {
        java.lang.management.OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
            return sun.getProcessCpuTime();
        }
        return -1;
    }

    private static String jsonLongs(List<Long> values) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(values.get(i));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String jsonStrings(List<String> values) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append('"').append(escape(values.get(i))).append('"');
        }
        sb.append(']');
        return sb.toString();
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
