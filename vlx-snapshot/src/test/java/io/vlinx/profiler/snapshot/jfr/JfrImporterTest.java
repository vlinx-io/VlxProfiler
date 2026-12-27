package io.vlinx.profiler.snapshot.jfr;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.LongArray;
import io.vlinx.profiler.snapshot.SnapshotReader;
import jdk.jfr.Recording;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link JfrImporter}.
 *
 * <p>End-to-end conversion records a live JFR file on the fly via {@code jdk.jfr.Recording} rather
 * than committing a static binary fixture, verifying compatibility with real JDK output. If JFR
 * recording is unavailable on the host JVM, the live test is skipped via {@link Assumptions}.
 */
class JfrImporterTest {

    /** Recording duration long enough to collect several dozen execution samples without slowing tests. */
    private static final Duration RECORD_FOR = Duration.ofMillis(1200);

    /** Minimum execution sample count required to confirm the JFR sampler actually ran. */
    private static final int MIN_SAMPLES = 5;

    private static volatile double sink;

    @Test
    void liveRecordingImportsCleanly(@TempDir Path dir) throws Exception {
        Path jfr = dir.resolve("real.jfr");
        record(jfr);
        Assumptions.assumeTrue(Files.exists(jfr) && Files.size(jfr) > 0,
                "JFR recording unavailable on this JVM; skipping");

        assertTrue(JfrImporter.looksLikeJfr(jfr), "Recorded file must be recognized as JFR");

        Path snapshot = dir.resolve("real.vlxsnap");
        JfrImporter.Result r = JfrImporter.convert(jfr, snapshot);

        Assumptions.assumeTrue(r.cpuSamples >= MIN_SAMPLES,
                "Collected only " + r.cpuSamples + " execution samples; sampler inactive, skipping");

        assertTrue(r.eventsRead > 0, "Expected non-zero JFR events read");
        assertEquals(r.eventsRead, r.eventsImported + r.eventsDropped,
                "Imported plus dropped event counts must equal total events read");
        assertFalse(r.importedTypes.isEmpty(), "Expected at least one recognized event type");

        // Imported types must all have a non-null destination; dropped types must all have null.
        for (JfrImporter.TypeCount t : r.importedTypes) {
            assertNotNull(t.destination(), t.name() + " was imported without a destination");
        }
        for (JfrImporter.TypeCount t : r.droppedTypes) {
            assertNull(t.destination(), t.name() + " was dropped with a non-null destination");
        }

        try (SnapshotReader reader = SnapshotReader.open(snapshot)) {
            assertEquals("jfr", reader.meta().get("import.source"));
            assertEquals(r.eventsDropped, reader.meta().getLong("import.eventsDropped", -1));
            assertTrue(reader.meta().getLong("sampling.intervalNanos", -1) > 0,
                    "Sampling interval must be recorded in snapshot metadata");

            var cpu = reader.cpuSamples();
            assertEquals(r.cpuSamples, cpu.size());

            // Samples must be sorted monotonically so delta-encoded timestamps never clamp backward jumps.
            long previous = -1;
            long weightSum = 0;
            for (int i = 0; i < cpu.size(); i++) {
                assertTrue(cpu.timeAt(i) >= previous, "Timestamp regressed at sample " + i);
                previous = cpu.timeAt(i);
                assertTrue(cpu.stackIdAt(i) >= 0, "Negative stack ID at sample " + i);
                weightSum += cpu.weightAt(i);
            }
            assertEquals(r.cpuSamples * r.samplePeriodNanos, weightSum,
                    "Sum of sample weights must equal sampleCount * samplePeriodNanos");

            // Reconstructed stacks must contain burnForTest, confirming frame order is not inverted.
            var stacks = reader.stacks();
            var methods = reader.methods();
            boolean sawBurner = false;
            for (int i = 0; i < cpu.size() && !sawBurner; i++) {
                int[] frames = new int[Math.max(1, stacks.maxDepth())];
                int depth = stacks.walkInto(cpu.stackIdAt(i), frames);
                for (int f = 0; f < depth; f++) {
                    if ("burnForTest".equals(methods.methodName(frames[f]))) {
                        sawBurner = true;
                        break;
                    }
                }
            }
            assertTrue(sawBurner, "Sampled stacks must include burnForTest");
        }
    }

    /** Non-JFR files must not be misidentified as JFR regardless of filename extension. */
    @Test
    void magicHeaderCheckInspectsFirstFourBytes(@TempDir Path dir) throws IOException {
        Path notJfr = dir.resolve("x.jfr");
        Files.write(notJfr, "JAVA PROFILE 1.0.2\0".getBytes());
        assertFalse(JfrImporter.looksLikeJfr(notJfr), "HPROF header must not match JFR");

        Path tooShort = dir.resolve("short.jfr");
        Files.write(tooShort, new byte[]{'F', 'L'});
        assertFalse(JfrImporter.looksLikeJfr(tooShort), "2-byte file must not match JFR");

        Path real = dir.resolve("ok.jfr");
        Files.write(real, new byte[]{'F', 'L', 'R', 0, 1, 2, 3});
        assertTrue(JfrImporter.looksLikeJfr(real));
    }

    @Test
    void durationSettingStringsAreParsed() {
        assertEquals(10_000_000L, JfrImporter.parseDuration("10 ms"));
        assertEquals(20_000_000L, JfrImporter.parseDuration("20ms"));
        assertEquals(1_000_000_000L, JfrImporter.parseDuration("1 s"));
        assertEquals(500L, JfrImporter.parseDuration("500 ns"));
        // Non-duration period keywords must return -1 rather than guessing a number.
        assertEquals(-1, JfrImporter.parseDuration("everyChunk"));
        assertEquals(-1, JfrImporter.parseDuration("beginChunk"));
        assertEquals(-1, JfrImporter.parseDuration(null));
        assertEquals(-1, JfrImporter.parseDuration("10 lightyears"));
    }

    @Test
    void threadStatesAreMapped() {
        assertEquals(VlxFormat.THREAD_STATE_RUNNABLE,
                JfrImporter.mapThreadState("STATE_RUNNABLE"));
        assertEquals(VlxFormat.THREAD_STATE_WAITING,
                JfrImporter.mapThreadState("STATE_PARKED_TIMED"));
        assertEquals(VlxFormat.THREAD_STATE_BLOCKED,
                JfrImporter.mapThreadState("STATE_BLOCKED_ON_MONITOR_ENTER"));
        assertEquals(VlxFormat.THREAD_STATE_INACTIVE,
                JfrImporter.mapThreadState("STATE_TERMINATED"));
        // Unknown states fall back to Runnable for JFR execution samples.
        assertEquals(VlxFormat.THREAD_STATE_RUNNABLE, JfrImporter.mapThreadState(null));
        assertEquals(VlxFormat.THREAD_STATE_RUNNABLE, JfrImporter.mapThreadState("STATE_UNSEEN"));

        assertEquals(VlxFormat.THREAD_STATE_NET_IO, JfrImporter.stateForType("jdk.SocketRead"));
        assertEquals(VlxFormat.THREAD_STATE_FILE_IO, JfrImporter.stateForType("jdk.FileWrite"));
        assertEquals(VlxFormat.THREAD_STATE_WAITING, JfrImporter.stateForType("jdk.ThreadPark"));
    }

    @Test
    void subMillisecondPeriodDoesNotFormatAsZero() {
        assertEquals("10 ms", JfrImporter.humanPeriod(10_000_000L));
        assertEquals("1 ms", JfrImporter.humanPeriod(1_000_000L));
        // Integer truncation by 1,000,000 would yield "0 ms" for sub-millisecond JFR periods.
        assertEquals("500 us", JfrImporter.humanPeriod(500_000L));
        assertEquals("1.50 ms", JfrImporter.humanPeriod(1_500_000L));
        assertEquals("900 ns", JfrImporter.humanPeriod(900L));
    }

    @Test
    void classNamesConvertToJvmInternalForm() {
        assertEquals("java/lang/String", JfrImporter.internalName("java.lang.String"));
        assertEquals("[Ljava/lang/String;", JfrImporter.internalName("[Ljava.lang.String;"));
        assertEquals("[B", JfrImporter.internalName("[B"));
        assertEquals("UnknownClass", JfrImporter.internalName(null));
    }

    @Test
    void timestampSortIsStable() {
        LongArray keys = new LongArray();
        keys.add(30);
        keys.add(10);
        keys.add(20);
        keys.add(10);
        int[] order = JfrImporter.sortedOrder(keys, 4);
        assertEquals(1, order[0]);
        // Equal timestamps must preserve original encounter order for deterministic output.
        assertEquals(3, order[1]);
        assertEquals(2, order[2]);
        assertEquals(0, order[3]);

        LongArray single = new LongArray();
        single.add(7);
        assertEquals(1, JfrImporter.sortedOrder(single, 1).length);
        assertEquals(0, JfrImporter.sortedOrder(new LongArray(), 0).length);
    }

    /** Records a short live JFR session with execution sampling while burning CPU on the test thread. */
    private static void record(Path out) {
        try (Recording recording = new Recording()) {
            recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(10));
            recording.enable("jdk.JavaThreadStatistics").withPeriod(Duration.ofMillis(200));
            recording.start();
            long deadline = System.nanoTime() + RECORD_FOR.toNanos();
            while (System.nanoTime() < deadline) {
                sink = burnForTest(sink);
            }
            recording.stop();
            recording.dump(out);
        } catch (Exception e) {
            // Leave file absent/empty so Assumptions.assumeTrue skips cleanly on restricted environments.
        }
    }

    private static double burnForTest(double seed) {
        double acc = seed;
        for (int i = 1; i <= 200_000; i++) {
            acc += Math.sqrt(acc * 1.0000001 + i) - i * 0.000001;
        }
        return acc;
    }
}
