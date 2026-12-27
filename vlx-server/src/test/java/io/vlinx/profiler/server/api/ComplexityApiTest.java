package io.vlinx.profiler.server.api;
import io.vlinx.profiler.protocol.complexity.ComplexityPayload;
import io.vlinx.profiler.snapshot.SnapshotWriter;
import io.vlinx.profiler.server.session.*;
import io.vlinx.profiler.server.http.*;
import io.vlinx.profiler.server.json.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class ComplexityApiTest {
    @TempDir Path dir;
    private static Map<String,Object> call(Router router,String method,String path,String body)throws Exception {
        var r=new HttpRequest(method,path,Map.of(),body.getBytes(StandardCharsets.UTF_8));
        return JsonParser.parseObject(new String(router.match(r).handle(r).body(),StandardCharsets.UTF_8));
    }
    @Test void offlineAnalysisPrecisionFiltersAndReadOnlyCommands()throws Exception {
        var c=new ComplexityPayload.Config(1,1,true,"a.B","f","(J)V","p0","OK:1");var m=new ComplexityPayload.Method(7,"a.B","f","(J)V");
        var d=new ComplexityPayload.Data(true,false,2,3,8,3,3,0,0,1,0,0,List.of(c),List.of(m),List.of(new ComplexityPayload.Sample(1,1,1,1,7,9007199254740993L,1,1,10,1,false),new ComplexityPayload.Sample(2,1,1,1,7,1,2,2,20,1,false),new ComplexityPayload.Sample(3,1,1,1,7,1,3,3,30,1,true)));
        Path file=dir.resolve("complexity.vlxsnap");try(var w=new SnapshotWriter(file)){w.writeCpuRecording(28,ComplexityPayload.encode(d));}
        try(var sessions=new SessionManager()) {
            var s=sessions.open(file.toString());Router router=new Router();new ComplexityApi(sessions).register(router);String b="/api/sessions/"+s.id()+"/complexity";
            assertEquals(true,call(router,"GET",b+"/status","").get("readOnly"));
            var rows=(List<?>)call(router,"GET",b+"/samples?configId=1&limit=1","").get("samples");assertEquals("9007199254740993",((Map<?,?>)rows.getFirst()).get("threadId"));
            assertEquals("2",call(router,"GET",b+"/analysis?configId=1","").get("sampleCount"));
            assertEquals("3",call(router,"GET",b+"/analysis?configId=1&includeExceptional=true","").get("sampleCount"));
            assertEquals(409,assertThrows(HttpException.class,()->call(router,"GET",b+"/samples?configId=1&generation=1","")).status());
            assertEquals("2",call(router,"GET",b+"/samples?configId=1&generation=2","").get("generation"));
            var sorted=call(router,"GET",b+"/samples?configId=1&sort=n&order=desc&limit=1","");assertEquals("2",sorted.get("nextAfter"));assertEquals("3",sorted.get("windowSequence"));
            assertEquals("1",call(router,"GET",b+"/samples?configId=1&sort=n&order=desc&after=2&generation=2&windowSequence=3","").get("nextAfter"));
            assertEquals(409,assertThrows(HttpException.class,()->call(router,"GET",b+"/samples?configId=1&windowSequence=2","")).status());
            assertEquals(400,assertThrows(HttpException.class,()->call(router,"GET",b+"/samples?configId=1&sort=n&after=2","")).status());
            for(String path:List.of("/analysis?configId=1&bucketWidth=0","/samples?configId=1&limit=1001","/analysis?configId=1&includeExceptional=yes","/analysis?configId=1&minN=5&maxN=2"))assertEquals(400,assertThrows(HttpException.class,()->call(router,"GET",b+path,"")).status());
            assertEquals(404,assertThrows(HttpException.class,()->call(router,"GET",b+"/analysis?configId=2","")).status());
            assertEquals(409,assertThrows(HttpException.class,()->call(router,"POST",b+"/start","{}")).status());
            assertEquals(400,assertThrows(HttpException.class,()->call(router,"POST",b+"/configs/1","{\"expectedVersion\":1}")).status());
        }
    }
    @Test void oldSnapshotIsExplicitlyUnavailableAndWriterRejectsInvalidPayload()throws Exception {
        Path file=dir.resolve("old.vlxsnap");try(var w=new SnapshotWriter(file)){w.putMeta("process.name","legacy");}
        try(var sessions=new SessionManager()){var session=sessions.open(file.toString());Router router=new Router();new ComplexityApi(sessions).register(router);String base="/api/sessions/"+session.id()+"/complexity";
            assertEquals("NO_COMPLEXITY_DATA",call(router,"GET",base+"/status","").get("reason"));
            assertEquals(409,assertThrows(HttpException.class,()->call(router,"GET",base+"/configs","")).status());
            assertEquals(6,((List<?>)call(router,"GET",base+"/catalog","").get("models")).size());
        }
        try(var writer=new SnapshotWriter(dir.resolve("invalid.vlxsnap"))){assertThrows(IllegalArgumentException.class,()->writer.writeCpuRecording(28,new byte[94]));}
    }
}
