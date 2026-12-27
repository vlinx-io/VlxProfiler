package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-trip tests for the Request Tracing section (section 25).
 *
 * <p>Kept separate from shared test fixtures because this section is optional and absent from most
 * snapshots.
 *
 * <p>Verifies four invariants:
 *
 * <ul>
 *   <li>128-bit trace IDs split across two {@code long} values round-trip to the exact 32-character
 *       hexadecimal string, including negative {@code long} values whose high bit is set.</li>
 *   <li>Delta-encoded timestamps accumulate back to exact absolute values on read.</li>
 *   <li>Plus-one thread ID encoding decodes 0 back to -1 (unknown thread).</li>
 *   <li><b>Legacy snapshots without this section read an empty cursor rather than throwing.</b></li>
 * </ul>
 */
class TraceSpanRoundTripTest {

    @TempDir
    Path tempDir;

    /** Each record writes eleven varints in the exact order emitted by the native C++ writer. */
    private Path write(String name, long[] timestamp, long[] traceHi, long[] traceLo,
                       long[] spanId, long[] parentId, long[] duration, int[] threadId,
                       int[] kind) throws IOException {
        return write(name, timestamp, traceHi, traceLo, spanId, parentId, duration, null,
                threadId, kind);
    }

    private Path write(String name, long[] timestamp, long[] traceHi, long[] traceLo,
                       long[] spanId, long[] parentId, long[] duration, long[] wait,
                       int[] threadId, int[] kind) throws IOException {
        Path file = tempDir.resolve(name);
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("trace.enabled", "true");
            w.setBaseNanos(0);
            int nameIdx = w.internString("GET /orders/{}");
            // SectionBuffer automatically prepends the record count varint on close based on
            // endRecord() calls; writing an explicit count here would shift all decoded fields.
            try (SnapshotWriter.SectionBuffer section =
                         w.beginSection(VlxFormat.SECTION_TRACE_SPANS)) {
                long last = 0;
                for (int i = 0; i < timestamp.length; i++) {
                    section.varint(timestamp[i] - last);
                    last = timestamp[i];
                    section.varint(traceHi[i]);
                    section.varint(traceLo[i]);
                    section.varint(spanId[i]);
                    section.varint(parentId[i]);
                    section.varint(duration[i]);
                    section.varint(wait == null ? 0 : wait[i]);
                    section.varint(threadId[i] + 1L);
                    section.varint(nameIdx);
                    section.varint(kind[i]);
                    section.varint(1);   // flags: sampled bit
                    section.endRecord();
                }
            }
        }
        return file;
    }

    @Test
    void roundTripPreservesAllFieldsExact() throws IOException {
        Path file = write("trace.vlxsnap",
                new long[]{1_000, 5_000, 9_000},
                new long[]{0x4bf92f3577b34da6L, -1L, 1L},
                new long[]{0xa3ce929d0e0e4736L, -1L, 0L},
                new long[]{0x00f067aa0ba902b7L, -2L, 7L},
                new long[]{0L, 0x00f067aa0ba902b7L, 3L},
                new long[]{1_200, 3_400, 5_600},
                new int[]{4, 9, -1},
                new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_CLIENT,
                        VlxFormat.TRACE_KIND_SERVER});

        try (SnapshotReader r = SnapshotReader.open(file)) {
            TraceSpanCursor spans = r.traceSpans();
            assertEquals(3, spans.size());

            // Delta-encoded timestamps accumulate back on read
            assertEquals(1_000L, spans.timestampAt(0));
            assertEquals(5_000L, spans.timestampAt(1));
            assertEquals(9_000L, spans.timestampAt(2));

            // 128-bit IDs format back to the original hex string
            assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", spans.traceIdAt(0));
            assertEquals("00f067aa0ba902b7", spans.spanIdHexAt(0));
            assertEquals("0000000000000000", spans.parentSpanIdHexAt(0));

            // All-ones halves (-1L in Java) must preserve all 64 bits
            assertEquals("ffffffffffffffffffffffffffffffff", spans.traceIdAt(1));
            assertEquals("fffffffffffffffe", spans.spanIdHexAt(1));
            assertEquals("00f067aa0ba902b7", spans.parentSpanIdHexAt(1));

            assertEquals(1_200L, spans.durationNanosAt(0));
            assertEquals(4, spans.threadIdAt(0));
            // Stored with +1 offset; 0 decodes to -1 (unknown thread)
            assertEquals(-1, spans.threadIdAt(2));
            assertEquals(VlxFormat.TRACE_KIND_CLIENT, spans.kindAt(1));
            assertEquals("client", spans.kindNameAt(1));
            assertEquals("GET /orders/{}", spans.nameAt(0));
            assertEquals(1, spans.flagsAt(0));
        }
    }

    @Test
    void waitTimeAndTotalDurationAreSeparateFields() throws IOException {
        // Suspended coroutines/virtual threads waiting on I/O consume wall-clock time without
        // burning CPU; keeping waitNanos separate prevents reporting pure wait time as active work.
        Path file = write("wait.vlxsnap",
                new long[]{1_000, 2_000},
                new long[]{9L, 9L},
                new long[]{9L, 9L},
                new long[]{1L, 2L},
                new long[]{0L, 1L},
                new long[]{200_000_000L, 50_000_000L},
                new long[]{180_000_000L, 0L},
                new int[]{1, 1},
                new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_CLIENT});
        try (SnapshotReader r = SnapshotReader.open(file)) {
            TraceSpanCursor spans = r.traceSpans();
            assertEquals(200_000_000L, spans.durationNanosAt(0));
            assertEquals(180_000_000L, spans.waitNanosAt(0));
            // Non-waiting duration is 20 ms rather than the full 200 ms wall-clock span.
            assertEquals(20_000_000L, spans.busyNanosAt(0));

            // Spans with 0 waitNanos report busyNanos equal to total duration.
            assertEquals(0L, spans.waitNanosAt(1));
            assertEquals(50_000_000L, spans.busyNanosAt(1));

            assertEquals(1, spans.waitingSpanCount());
        }
    }

    @Test
    void multipleSpansSharingTraceIdCountAsSingleTrace() throws IOException {
        Path file = write("same.vlxsnap",
                new long[]{1, 2, 3},
                new long[]{7L, 7L, 8L},
                new long[]{7L, 7L, 8L},
                new long[]{1L, 2L, 3L},
                new long[]{0L, 1L, 0L},
                new long[]{10, 20, 30},
                new int[]{1, 1, 2},
                new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_CLIENT,
                        VlxFormat.TRACE_KIND_SERVER});
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertEquals(2, r.traceSpans().traceCount());
        }
    }

    @Test
    void emptySectionReadsAsZeroSpansWithoutError() throws IOException {
        Path file = write("empty.vlxsnap", new long[0], new long[0], new long[0],
                new long[0], new long[0], new long[0], new int[0], new int[0]);
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertTrue(r.traceSpans().isEmpty());
            assertEquals(0, r.traceSpans().size());
        }
    }

    @Test
    void legacySnapshotWithoutTraceSectionReadsAsEmpty() throws IOException {
        // Snapshots recorded with Request Tracing disabled omit section 25 entirely.
        Path file = tempDir.resolve("old.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.putMeta("jvm.version", "21");
            w.setBaseNanos(0);
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertFalse(r.hasSection(VlxFormat.SECTION_TRACE_SPANS));
            assertTrue(r.traceSpans().isEmpty());
            // Empty cursor has no StringPool reference and must still handle queries safely
            assertEquals(0, r.traceSpans().traceCount());
        }
    }

    @Test
    void section25IsRecognizedAsKnownSection() throws IOException {
        // Ensures SnapshotReader's known-section upper-bound check includes SECTION_TRACE_SPANS
        // rather than emitting a spurious unknown-section compatibility warning.
        Path file = write("known.vlxsnap", new long[]{1}, new long[]{1}, new long[]{1},
                new long[]{1}, new long[]{0}, new long[]{1}, new int[]{0},
                new int[]{VlxFormat.TRACE_KIND_SERVER});
        try (SnapshotReader r = SnapshotReader.open(file)) {
            for (int type : r.unknownSectionTypes()) {
                assertTrue(type != VlxFormat.SECTION_TRACE_SPANS,
                        "SECTION_TRACE_SPANS (25) was reported as an unknown section; "
                                + "update SnapshotReader's known section upper bound");
            }
        }
    }

    @Test
    void sequentialIterationMatchesRandomAccessByIndex() throws IOException {
        Path file = write("both.vlxsnap",
                new long[]{1, 2}, new long[]{5, 6}, new long[]{5, 6},
                new long[]{1, 2}, new long[]{0, 1}, new long[]{10, 20},
                new int[]{1, 2},
                new int[]{VlxFormat.TRACE_KIND_SERVER, VlxFormat.TRACE_KIND_CLIENT});
        try (SnapshotReader r = SnapshotReader.open(file)) {
            TraceSpanCursor spans = r.traceSpans();
            int i = 0;
            while (spans.next()) {
                assertEquals(spans.traceIdAt(i), spans.traceId());
                assertEquals(spans.spanIdHexAt(i), spans.spanIdHex());
                assertEquals(spans.durationNanosAt(i), spans.durationNanos());
                assertEquals(spans.kindAt(i), spans.kind());
                i++;
            }
            assertEquals(2, i);
        }
    }
}
