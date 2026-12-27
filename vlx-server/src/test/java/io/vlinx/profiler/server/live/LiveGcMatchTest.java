package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.*;
import io.vlinx.profiler.snapshot.SnapshotReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class LiveGcMatchTest {
    @TempDir Path dir;
    @Test void exhaustedDetailsPreserveAllTrailingEventsAndMetadata() throws Exception {
        long ms=1_000_000;LiveAccumulator live=new LiveAccumulator();live.hello(new LiveFrames.Hello());
        live.accept(new FrameCodec.Frame(WireProtocol.FRAME_GC_EVENTS,LiveAccumulator.encodeGcEvents(List.of(
            new LiveEvents.GcEvent(100*ms,2*ms,"","",10,9,0),
            new LiveEvents.GcEvent(200*ms,3*ms,"","",8,7,0),
            new LiveEvents.GcEvent(300*ms,4*ms,"known collector","known cause",6,5,1)))));
        live.accept(new FrameCodec.Frame(WireProtocol.FRAME_GC_DETAILS,LiveAccumulator.encodeGcDetails(List.of(
            new LiveEvents.GcDetail(100*ms,2*ms,"matched collector","matched cause",10,9,false)))));
        Path file=dir.resolve("gc-tail.vlxsnap");live.materialize(file);
        try(var reader=SnapshotReader.open(file)) {
            var gc=reader.gcEvents();assertEquals(3,gc.count());assertTrue(gc.next());assertEquals("matched collector",gc.collectorName());
            assertTrue(gc.next());assertEquals(200*ms,gc.timeNanos());assertEquals(3*ms,gc.durationNanos());assertEquals("",gc.collectorName());
            assertTrue(gc.next());assertEquals(300*ms,gc.timeNanos());assertEquals(4*ms,gc.durationNanos());assertEquals("known collector",gc.collectorName());assertEquals("known cause",gc.cause());
            assertEquals(6,gc.heapUsedBefore());assertEquals(5,gc.heapUsedAfter());assertTrue(gc.isFullGc());assertFalse(gc.next());
        }
    }
}
