package io.vlinx.profiler.server.api;
import io.vlinx.profiler.protocol.*;
import io.vlinx.profiler.snapshot.*;
import io.vlinx.profiler.server.session.*;
import io.vlinx.profiler.server.http.*;
import io.vlinx.profiler.server.json.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class CallTracerApiTest {
    @TempDir Path dir;
    private Map<String,Object> get(Router router,String method,String path) throws Exception {
        HttpRequest r=new HttpRequest(method,path,Map.of(),new byte[0]);return JsonParser.parseObject(new String(router.match(r).handle(r).body(),StandardCharsets.UTF_8));
    }
    @Test void snapshotApiPaginationPrecisionAndReadOnlyControl() throws Exception {
        CallTracerData d=new CallTracerData();d.generation=9;d.lastSequence=2;d.methods.put(1,new CallTracerData.Method(1,"a.B","f","()V"));d.threads.put(9007199254740993L,"main");
        d.events.add(new CallTracerData.Event(1,10,1,0,9007199254740993L,1,0,1,0));d.events.add(new CallTracerData.Event(2,20,1,0,9007199254740993L,1,0,2,1));
        Path file=dir.resolve("tracer.vlxsnap");try(var w=new SnapshotWriter(file)){w.writeCpuRecording(27,d.encode());}
        try(var sessions=new SessionManager()){Session s=sessions.open(file.toString());Router r=new Router();new CallTracerApi(sessions).register(r);String base="/api/sessions/"+s.id()+"/cpu/call-tracer";
            assertEquals(true,get(r,"GET",base+"/status").get("readOnly"));var page=get(r,"GET",base+"/events?limit=1&generation=9");assertEquals(true,page.get("hasMore"));
            Map<?,?> event=(Map<?,?>)((List<?>)page.get("events")).getFirst();assertEquals("9007199254740993",event.get("threadId"));assertEquals("2",get(r,"GET",base+"/events/1").get("pairedSequence"));
            assertThrows(HttpException.class,()->get(r,"GET",base+"/events?generation=8"));assertThrows(HttpException.class,()->get(r,"GET",base+"/events?limit=1001"));assertThrows(HttpException.class,()->get(r,"POST",base+"/start"));
            assertThrows(HttpException.class,()->get(r,"GET",base+"/events?windowSequence=1"));
            assertThrows(HttpException.class,()->get(r,"GET",base+"/events?sort=invalid"));
            var ordered=get(r,"GET",base+"/events?sort=sequence&direction=desc&limit=1");
            assertEquals("2",ordered.get("next"));assertEquals("2",ordered.get("windowSequence"));
            Map<?,?> config=(Map<?,?>)get(r,"GET",base+"/status").get("configurationOptions");
            assertEquals(2L,((Map<?,?>)config.get("maxEvents")).get("min"));
        }
    }
    @Test void oldSnapshotIsExplicitlyUnavailable() throws Exception {
        Path file=dir.resolve("old.vlxsnap");try(var w=new SnapshotWriter(file)){w.putMeta("process.name","legacy");}
        try(var sessions=new SessionManager()){var s=sessions.open(file.toString());Router r=new Router();new CallTracerApi(sessions).register(r);var status=get(r,"GET","/api/sessions/"+s.id()+"/cpu/call-tracer/status");assertEquals(false,status.get("available"));}
    }
}
