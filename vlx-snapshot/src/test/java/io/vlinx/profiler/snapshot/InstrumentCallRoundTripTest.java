package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Round-trip tests for {@code SECTION_INSTRUMENT_CALLS}.
 *
 * <p>Kept separate from {@code SnapshotRoundTripTest} because bytecode instrumentation is an
 * optional recording mode omitted from sampling-only snapshots. Verifies exact count/duration
 * round-tripping, {@code threadId + 1} encoding for unknown threads ({@code -1}), and empty
 * fallback when opening snapshots that omit this section.
 */
class InstrumentCallRoundTripTest {

    @TempDir
    Path tempDir;

    /** Each record stores four varints matching the C++ writer: stackId, threadId + 1, invocations, totalNanos. */
    private static Path write(Path file, int[] stackId, int[] threadId, long[] invocations,
                              long[] totalNanos) throws IOException {
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("instrument.mode", "true");
            w.putMeta("instrument.filter", "profiled:com.example");
            w.setBaseNanos(0);
            // Element count is prepended automatically when SectionBuffer closes based on endRecord() calls,
            // matching WriteVarint(size) on the C++ writer side.
            try (SnapshotWriter.SectionBuffer section =
                         w.beginSection(VlxFormat.SECTION_INSTRUMENT_CALLS)) {
                for (int i = 0; i < stackId.length; i++) {
                    section.varint(stackId[i]);
                    section.varint(threadId[i] + 1L);
                    section.varint(invocations[i]);
                    section.varint(totalNanos[i]);
                    section.endRecord();
                }
            }
        }
        return file;
    }

    @Test
    void recordsRoundTripExactCountsAndDurations() throws IOException {
        Path file = write(tempDir.resolve("instr.vlxsnap"),
                new int[]{0, 3, 17},
                new int[]{0, 2, -1},
                new long[]{1, 2_000_000L, 42},
                new long[]{123_456_789L, 19_000_000L, 7});

        try (SnapshotReader r = SnapshotReader.open(file)) {
            InstrumentCallCursor calls = r.instrumentCalls();
            assertEquals(3, calls.size());

            assertEquals(0, calls.stackIdAt(0));
            assertEquals(0, calls.threadIdAt(0));
            assertEquals(1, calls.invocationsAt(0));
            assertEquals(123_456_789L, calls.totalNanosAt(0));

            assertEquals(3, calls.stackIdAt(1));
            assertEquals(2, calls.threadIdAt(1));
            assertEquals(2_000_000L, calls.invocationsAt(1), "Invocation count must round-trip intact");
            assertEquals(19_000_000L, calls.totalNanosAt(1));

            // Unknown thread (-1) is stored as 0 via +1 offset and must decode back to -1 rather than thread 0 (main).
            assertEquals(-1, calls.threadIdAt(2), "Unknown thread ID must decode as -1, not 0");
            assertEquals(42, calls.invocationsAt(2));

            assertEquals(2_000_043L, calls.totalInvocations());
        }
    }

    @Test
    void emptySectionReadsAsZeroRecords() throws IOException {
        Path file = write(tempDir.resolve("empty.vlxsnap"),
                new int[0], new int[0], new long[0], new long[0]);
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertEquals(0, r.instrumentCalls().size());
            assertEquals(0, r.instrumentCalls().totalInvocations());
        }
    }

    @Test
    void snapshotWithoutInstrumentationSectionReturnsEmptyCursor() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("cpu.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            InstrumentCallCursor calls = r.instrumentCalls();
            assertNotNull(calls, "Missing instrumentation section should return empty cursor, not null");
            assertEquals(0, calls.size());
            assertEquals(2, r.threads().size());
        }
    }

    @Test
    void cursorSupportsSequentialAndRandomAccess() throws IOException {
        Path file = write(tempDir.resolve("walk.vlxsnap"),
                new int[]{1, 2}, new int[]{0, 1}, new long[]{10, 20}, new long[]{100, 200});
        try (SnapshotReader r = SnapshotReader.open(file)) {
            InstrumentCallCursor calls = r.instrumentCalls();
            long sum = 0;
            while (calls.next()) {
                sum += calls.invocations();
            }
            assertEquals(30, sum);
            // Random access remains unaffected after cursor exhaustion
            assertEquals(20, calls.invocationsAt(1));
            calls.reset();
            assertEquals(true, calls.next());
            assertEquals(10, calls.invocations());
        }
    }
}
