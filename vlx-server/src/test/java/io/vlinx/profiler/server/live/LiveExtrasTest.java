package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.*;
import io.vlinx.profiler.snapshot.SnapshotReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class LiveExtrasTest {
    @TempDir Path dir;
    private static void accept(LiveAccumulator data, int type, FrameCodec.Builder frame) {
        data.accept(new FrameCodec.Frame(type, frame.toByteArray()));
    }
    private LiveAccumulator data() {
        LiveAccumulator data = new LiveAccumulator();
        LiveFrames.Hello hello = new LiveFrames.Hello();
        hello.agentVersion = "0.1.0";
        data.hello(hello);
        data.accept(new FrameCodec.Frame(WireProtocol.FRAME_DICTIONARY,
                LiveDictionary.encodeMethods(0, List.of(
                        LiveDictionary.method("demo.App", "run", "()V", "App.java", 1)))));
        data.accept(new FrameCodec.Frame(WireProtocol.FRAME_DICTIONARY,
                LiveDictionary.encodeStackNodes(0, List.of(
                        LiveDictionary.stackNode(-1, 0, 1, 0),
                        LiveDictionary.stackNode(-1, 0, 1, 0)))));
        return data;
    }
    @Test void cumulativeValuesOverwriteAndStackRemappingRandomIdsAndTraceTimestampsStayIntact() throws Exception {
        LiveAccumulator data = data();
        accept(data, WireProtocol.FRAME_EXCEPTION_SITES, new FrameCodec.Builder()
                .varint(1).varint(0).varint(0).varint(8).varint(2)
                .varint(3).varint(10).varint(20).varint(1));
        accept(data, WireProtocol.FRAME_EXCEPTION_SITES, new FrameCodec.Builder()
                .varint(1).varint(0).varint(0).varint(8).varint(2)
                .varint(5).varint(10).varint(30).varint(2));
        for (int count : new int[]{3, 7}) {
            accept(data, WireProtocol.FRAME_INSTRUMENT_CALLS, new FrameCodec.Builder()
                    .varint(1).varint(2).varint(1).varint(count).varint(100));
        }
        for (int close : new int[]{0, 50}) {
            accept(data, WireProtocol.FRAME_CONTROL_OBJECTS, new FrameCodec.Builder()
                    .varint(1).varint(91).varint(0).varint(10).varint(close)
                    .varint(2).varint(1).text("connection"));
        }
        for (int time : new int[]{40, 20}) {
            accept(data, WireProtocol.FRAME_TRACE_SPANS, new FrameCodec.Builder()
                    .varint(1).varint(time).varint(-1L).varint(Long.MIN_VALUE)
                    .varint(-2L).varint(-3L).varint(10).varint(4).varint(1)
                    .varint(2).varint(1).text("request"));
        }
        Path file = dir.resolve("extras.vlxsnap");
        data.materialize(file);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            assertEquals(5, reader.exceptionSites().totalCount());
            assertEquals(0, reader.exceptionSites().stackIdAt(0));
            assertEquals(7, reader.instrumentCalls().invocationsAt(0));
            assertEquals(0, reader.instrumentCalls().stackIdAt(0));
            assertEquals(0, reader.controlObjects().leakedCount());
            assertEquals(50, reader.controlObjects().closeNanosAt(0));
            var spans = reader.traceSpans();
            assertEquals(2, spans.size());
            assertEquals(20, spans.timestampAt(0));
            assertEquals(40, spans.timestampAt(1));
            assertEquals(-1L, spans.traceHiAt(0));
            assertEquals(Long.MIN_VALUE, spans.traceLoAt(0));
            assertEquals(-2L, spans.spanIdAt(0));
            assertEquals("request", spans.nameAt(0));
        }
    }
    @Test void heapFieldNamesAndReferenceStrengthSurviveAcrossStringPoolsAndMissingRootsDoNotCommit() throws Exception {
        LiveAccumulator data = data();
        try (LiveHeapStaging heap = new LiveHeapStaging(dir, "named")) {
            data.heapStaging(heap);
            heap.accept(new FrameCodec.Builder().varint(HeapChunk.KIND_BEGIN_NAMED)
                    .varint(1).varint(1).varint(0).varint(0).varint(0).varint(0)
                    .varint(1).varint(1).toByteArray());
            heap.accept(new FrameCodec.Builder().varint(HeapChunk.KIND_OBJECTS)
                    .varint(0).varint(1).varint(0).varint(16).varint(0).varint(1).varint(0).toByteArray());
            heap.accept(new FrameCodec.Builder().varint(HeapChunk.KIND_REFS_NAMED)
                    .varint(0).varint(1).varint(0).varint(1 | (2 << 5)).text("referent").toByteArray());
            heap.accept(new FrameCodec.Builder().varint(HeapChunk.KIND_STRING_SAMPLES)
                    .varint(1).varint(-9L).text("duplicate value").toByteArray());
            heap.accept(new FrameCodec.Builder().varint(HeapChunk.KIND_END).varint(1).varint(1).toByteArray());
            assertNotNull(heap.committed());
            Path file = dir.resolve("heap.vlxsnap");
            data.materialize(file);
            try (SnapshotReader reader = SnapshotReader.open(file)) {
                assertEquals("true", reader.meta().get("heap.refFieldNames"));
                var refs = reader.heapGraph();
                assertEquals(1, refs.refKindAt(0));
                assertEquals(2, refs.refStrengthAt(0));
                assertEquals("referent", refs.refNameAt(0));
            }
            var committed = heap.committed();
            heap.accept(new FrameCodec.Builder().varint(HeapChunk.KIND_BEGIN_NAMED)
                    .varint(0).varint(0).varint(1).varint(0).varint(0).varint(0)
                    .varint(2).varint(1).toByteArray());
            heap.accept(new FrameCodec.Builder().varint(HeapChunk.KIND_END).varint(2).varint(0).toByteArray());
            assertSame(committed, heap.committed());
            assertFalse(heap.isReceiving());
        }
    }
}
