package io.vlinx.profiler.server.api;

import io.vlinx.profiler.protocol.*;
import io.vlinx.profiler.snapshot.*;
import io.vlinx.profiler.server.session.*;
import io.vlinx.profiler.server.http.*;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.live.LiveAccumulator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProbeDetailsApiTest {
    @TempDir Path dir;
    private Map<String,Object> get(Router router,String method,String path) throws Exception {
        var request=new HttpRequest(method,path,Map.of(),new byte[0]);return JsonParser.parseObject(new String(router.match(request).handle(request).body(),StandardCharsets.UTF_8));
    }
    private byte[] body() {
        var d=new ProbeDetailsData();d.classAvailable=true;d.classUnavailableReason="";d.classLastSequence=1;d.grpcLastSequence=2;
        d.grpc.add(new ProbeDetailsData.Grpc(1,1,10,20,4,3,1,2,3,0,7,4,3,false,"s/Run","ERROR"));
        d.grpc.add(new ProbeDetailsData.Grpc(2,2,12,20,3,4,1,2,4,3,6,4,3,true,"s/Run","ERROR"));
        d.classLoads.add(new ProbeDetailsData.ClassLoad(1,3,9007199254740993L,9007199254740993L,0,0,20,3,0,"a.B","LOADED",null));return d.encode();
    }
    @Test void offlineApiShowsCompleteNameErrorTwoDirectionsAndLoadingIdentity() throws Exception {
        Path file=dir.resolve("probes.vlxsnap");try(var writer=new SnapshotWriter(file)){writer.writeCpuRecording(VlxFormat.SECTION_PROBE_DETAILS,body());}
        try(var sessions=new SessionManager()) {var s=sessions.open(file.toString());var router=new Router();new ProbeDetailsApi(sessions).register(router);String base="/api/sessions/"+s.id()+"/probes/details";
            assertEquals(true,get(router,"GET",base+"/status").get("readOnly"));var page=get(router,"GET",base+"/grpc?limit=1&side=client&status=3");
            var e=(Map<?,?>)((List<?>)page.get("events")).get(0);assertEquals("s/Run",e.get("methodFullName"));assertEquals("4",e.get("sentMessages"));assertEquals("3",e.get("receivedMessages"));assertEquals("ERROR",e.get("terminalState"));
            assertEquals("9007199254740993",get(router,"GET",base+"/class-loading/1").get("loaderId"));
            assertThrows(HttpException.class,()->get(router,"GET",base+"/grpc?generation=9"));assertThrows(HttpException.class,()->get(router,"GET",base+"/grpc?limit=1001"));
            assertThrows(HttpException.class,()->get(router,"POST",base+"/class-loading/start"));
        }
    }
    @Test void livePayloadMaterializesSameSelfContainedBody() throws Exception {
        var live=new LiveAccumulator();var hello=new LiveFrames.Hello();hello.agentVersion="test";live.hello(hello);byte[] payload=body();
        live.accept(new FrameCodec.Frame(WireProtocol.FRAME_PROBE_DETAILS,payload));live.accept(new FrameCodec.Frame(WireProtocol.FRAME_PROBE_DETAILS,payload));
        Path file=dir.resolve("live.vlxsnap");live.materialize(file);try(var reader=SnapshotReader.open(file)){assertArrayEquals(payload,reader.cpuRecording(VlxFormat.SECTION_PROBE_DETAILS));assertEquals(2,ProbeDetailsData.decode(reader.cpuRecording(VlxFormat.SECTION_PROBE_DETAILS)).grpc.size());}
    }
    @Test void oldSnapshotIsUnavailableAndDoesNotFabricateEmptyResults() throws Exception {
        Path file=dir.resolve("old.vlxsnap");try(var writer=new SnapshotWriter(file)){writer.putMeta("process.name","legacy");}
        try(var sessions=new SessionManager()){var s=sessions.open(file.toString());var router=new Router();new ProbeDetailsApi(sessions).register(router);String base="/api/sessions/"+s.id()+"/probes/details";
            assertEquals(false,get(router,"GET",base+"/status").get("available"));assertThrows(HttpException.class,()->get(router,"GET",base+"/class-loading"));}
    }
}
