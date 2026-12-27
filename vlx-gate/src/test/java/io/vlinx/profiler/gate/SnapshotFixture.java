package io.vlinx.profiler.gate;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.SnapshotWriter;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Synthetic snapshot builder for deterministic gate tests.
 *
 * <p>Live agent captures vary across runs and machines, turning gate tests into flaky host-speed
 * checks. Hardcoding exact sample counts, probe durations, and telemetry points here guarantees
 * deterministic assertions.
 */
final class SnapshotFixture {

    static final long MS = 1_000_000L;

    /** Target hot method displayed in snapshots as {@code com.example.PriceEngine.revalue()}. */
    static final String HOT_METHOD = "com.example.PriceEngine.revalue";

    /** Target SQL payload watched by probe rules. */
    static final String SQL = "select name from users where id = ?";

    private SnapshotFixture() {
    }

    /**
     * Writes a sampling-mode snapshot.
     *
     * @param samples  number of 10 ms CPU samples on {@link #HOT_METHOD} (self time = {@code samples * 10ms})
     * @param sqlCount number of 4 ms probe events recorded for {@link #SQL}
     * @param heapUsed final {@code Heap Used} telemetry point in bytes
     */
    static Path writeSampleSnapshot(Path file, int samples, int sqlCount, long heapUsed)
            throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21.0.10");
            w.putMeta("process.name", "gate-fixture");
            w.setBaseNanos(0);

            int main = w.internMethod("com/example/App", "main", "([Ljava/lang/String;)V",
                    "App.java", 0);
            int revalue = w.internMethod("com/example/PriceEngine", "revalue", "()J",
                    "PriceEngine.java", 0);
            w.addThread("main", "main", 1001, 0, 0);
            int stack = w.internStack(new int[]{revalue, main}, new int[]{12, 30});

            try (SnapshotWriter.CpuSampleWriter cpu = w.beginCpuSamples()) {
                for (int i = 0; i < samples; i++) {
                    cpu.add((i + 1) * 10 * MS, 0, stack,
                            VlxFormat.THREAD_STATE_RUNNABLE, 10 * MS);
                }
            }

            w.putMeta("probe.0.name", "jdbc");
            w.putMeta("probe.0.displayName", "JDBC");
            int sql = w.internString(SQL);
            try (SnapshotWriter.ProbeEventWriter probe = w.beginProbeEvents()) {
                for (int i = 0; i < sqlCount; i++) {
                    probe.add((i + 1) * MS, 0, 0, stack, 4 * MS, sql, -1, 0);
                }
            }

            try (SnapshotWriter.TelemetryWriter tel = w.beginTelemetry()) {
                tel.add(VlxFormat.TELEMETRY_HEAP_USED, 0, 64L << 20);
                tel.add(VlxFormat.TELEMETRY_HEAP_USED, 10 * MS, heapUsed);
            }
        }
        return file;
    }

    /**
     * Writes an instrumentation-mode snapshot.
     *
     * <p>Records the four {@code SECTION_INSTRUMENT_CALLS} fields (stack node ID, 1-based thread
     * index, invocation count, cumulative nanoseconds), matching the C++ writer layout tested in
     * {@code InstrumentCallRoundTripTest}.
     */
    static Path writeInstrumentSnapshot(Path file, long invocations, long totalNanos)
            throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("instrument.mode", "true");
            w.putMeta("instrument.filter", "profiled:com.example");
            w.setBaseNanos(0);

            int main = w.internMethod("com/example/App", "main", "([Ljava/lang/String;)V",
                    "App.java", 0);
            int revalue = w.internMethod("com/example/PriceEngine", "revalue", "()J",
                    "PriceEngine.java", 0);
            w.addThread("main", "main", 1001, 0, 0);
            int stack = w.internStack(new int[]{revalue, main}, new int[]{12, 30});

            try (SnapshotWriter.SectionBuffer section =
                         w.beginSection(VlxFormat.SECTION_INSTRUMENT_CALLS)) {
                section.varint(stack);
                section.varint(1L);          // thread index 0, stored as index + 1
                section.varint(invocations);
                section.varint(totalNanos);
                section.endRecord();
            }
        }
        return file;
    }
}
