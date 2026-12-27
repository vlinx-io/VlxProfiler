package io.vlinx.profiler.server.live;
import io.vlinx.profiler.protocol.*;
import io.vlinx.profiler.snapshot.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;
class CallTracerLiveTest {
    @TempDir Path dir;
    private CallTracerData data(long generation) {
        var d=new CallTracerData();d.generation=generation;d.lastSequence=2;d.methods.put(1,new CallTracerData.Method(1,"a.B","f","()V"));d.threads.put(42L,"main");
        d.events.add(new CallTracerData.Event(1,10,1,0,42,1,0,1,0));d.events.add(new CallTracerData.Event(2,20,1,0,42,1,0,2,0));return d;
    }
    @Test void replayDeduplicationStaleGenerationAndSnapshotRoundTrip() throws Exception {
        LiveAccumulator live=new LiveAccumulator();LiveFrames.Hello hello=new LiveFrames.Hello();hello.agentVersion="test";live.hello(hello);
        byte[] p=data(3).encode();live.accept(new FrameCodec.Frame(22,p));live.accept(new FrameCodec.Frame(22,p));live.accept(new FrameCodec.Frame(22,data(2).encode()));
        Path file=dir.resolve("tracer.vlxsnap");live.materialize(file);
        try(var reader=SnapshotReader.open(file)){assertEquals(3,reader.callTracer().generation);assertEquals(2,reader.callTracer().events.size());assertArrayEquals(p,reader.cpuRecording(27));}
        byte[] truncated=Arrays.copyOf(p,p.length-1);assertThrows(IllegalArgumentException.class,()->live.accept(new FrameCodec.Frame(22,truncated)));assertArrayEquals(p,live.cpuRecording(27));assertEquals(1,live.cpuRecordingInvalidFrames(27));
        live.accept(new FrameCodec.Frame(63,new byte[]{1,2}));assertArrayEquals(p,live.cpuRecording(27));
    }
    @Test void complexityUsesTheOwnedCodecAndPreservesLastValidWindow() throws Exception {
        var d=new io.vlinx.profiler.protocol.complexity.ComplexityPayload.Data(true,false,2,0,8,0,0,0,0,0,0,0,java.util.List.of(),java.util.List.of(),java.util.List.of());
        byte[] payload=io.vlinx.profiler.protocol.complexity.ComplexityPayload.encode(d);
        LiveAccumulator live=new LiveAccumulator();live.hello(new LiveFrames.Hello());live.accept(new FrameCodec.Frame(23,payload));
        assertThrows(IllegalArgumentException.class,()->live.accept(new FrameCodec.Frame(23,Arrays.copyOf(payload,payload.length-1))));
        assertArrayEquals(payload,live.cpuRecording(28));assertEquals(1,live.cpuRecordingInvalidFrames(28));
        Path file=dir.resolve("complexity.vlxsnap");live.materialize(file);
        try(var reader=SnapshotReader.open(file)){assertArrayEquals(payload,reader.cpuRecording(28));assertEquals(1,reader.meta().getLong("cpuRecording.section28.invalidFrames",0));}
    }
    @Test void probeDetailsCodecValidatesAndRoundTripsWithIndependentGenerations() throws Exception {
        ProbeDetailsData data=new ProbeDetailsData();data.classGeneration=2;data.grpcGeneration=3;byte[] body=data.encode();
        LiveAccumulator live=new LiveAccumulator();live.hello(new LiveFrames.Hello());live.accept(new FrameCodec.Frame(24,body));
        assertThrows(IllegalArgumentException.class,()->live.accept(new FrameCodec.Frame(24,Arrays.copyOf(body,body.length-1))));
        assertEquals(1,live.cpuRecordingInvalidFrames(29));assertArrayEquals(body,live.cpuRecording(29));
        data.classGeneration=1;live.accept(new FrameCodec.Frame(24,data.encode()));assertArrayEquals(body,live.cpuRecording(29));
        Path file=dir.resolve("probe-details.vlxsnap");live.materialize(file);
        try(var reader=SnapshotReader.open(file)){assertArrayEquals(body,reader.cpuRecording(29));assertEquals(1,reader.meta().getLong("cpuRecording.section29.invalidFrames",0));}
    }
}
