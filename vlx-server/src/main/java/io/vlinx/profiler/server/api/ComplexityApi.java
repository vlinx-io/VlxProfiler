package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.complexity.*;
import io.vlinx.profiler.protocol.WireProtocol;
import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.protocol.complexity.ComplexityPayload;
import io.vlinx.profiler.server.http.*;
import io.vlinx.profiler.server.json.JsonParser;
import io.vlinx.profiler.server.live.LiveSession;
import io.vlinx.profiler.server.session.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Complexity Analysis configuration and query endpoints; control commands await target JVM confirmation. */
public final class ComplexityApi {
    private final SessionManager sessions;
    public ComplexityApi(SessionManager sessions){this.sessions=sessions;}
    public void register(Router router) {
        String base="/api/sessions/{id}/complexity";
        router.get(base,this::status);router.get(base+"/status",this::status);router.get(base+"/catalog",r->{sessions.require(r.pathParam("id"));return json(ComplexityIndex.catalog());});
        router.get(base+"/configs",r->query(r,index->ComplexityJson.object("schemaVersion",1,"configs",index.configs())));
        router.get(base+"/configs/{configId}",r->query(r,index->{int id=configId(r);var c=index.config(id,version(r));return index.configs().stream().filter(x->x.get("configId").equals(id)&&x.get("configVersion").equals(c.version)).findFirst().orElseThrow();}));
        router.post(base+"/configs",r->configure(r,0,false));router.post(base+"/configs/{configId}",r->configure(r,configId(r),false));router.delete(base+"/configs/{configId}",r->configure(r,configId(r),true));
        router.post(base+"/capacity",this::capacity);
        router.post(base+"/start",r->control(r,WireProtocol.CMD_START_COMPLEXITY,""));
        router.post(base+"/stop",r->control(r,WireProtocol.CMD_STOP_COMPLEXITY,""));
        router.post(base+"/clear",r->control(r,WireProtocol.CMD_CLEAR_COMPLEXITY,""));
        router.get(base+"/samples",this::samples);
        router.get(base+"/analysis",r->query(r,index->index.analysis(selected(r),version(r),nonnegative(r,"bucketWidth",1),bool(r),nonnegative(r,"minN",0),nonnegative(r,"maxN",Long.MAX_VALUE))));
        router.get(base+"/buckets",r->query(r,index->index.analysis(selected(r),version(r),nonnegative(r,"bucketWidth",1),bool(r),nonnegative(r,"minN",0),nonnegative(r,"maxN",Long.MAX_VALUE))));
        router.get(base+"/export",r->query(r,index->index.export(nonnegative(r,"bucketWidth",1),bool(r))).header("Content-Disposition","attachment; filename=complexity.json"));
    }
    private ComplexityPayload.Data data(Session session) {
        try {
            byte[] bytes;
            if(session instanceof LiveSession live)bytes=live.data().cpuRecording(VlxFormat.SECTION_COMPLEXITY);
            else synchronized(session.lock()){bytes=session.reader().cpuRecording(VlxFormat.SECTION_COMPLEXITY);}
            return bytes==null?null:ComplexityPayload.decode(bytes);
        }catch(IllegalArgumentException e){throw new HttpException(409,"Corrupted complexity data or unsupported layout version");}
    }
    private HttpResponse status(HttpRequest request) {
        Session session=sessions.require(request.pathParam("id"));var d=data(session);
        var result=d==null?ComplexityJson.object("schemaVersion",1,"available",false,"reason",session.isLive()?"NO_AGENT_CAPABILITY":"NO_COMPLEXITY_DATA","recording",false,"catalog",ComplexityIndex.catalog()):new ComplexityIndex(d).status();
        boolean connected=session instanceof LiveSession live&&live.isConnected();
        result.putAll(ComplexityJson.object("readOnly",!session.isLive(),"connected",connected,"controlAvailable",connected&&d!=null&&d.available,
                "stale",session.isLive()&&!connected,"capabilityReason",!session.isLive()?"READ_ONLY":!connected?"DISCONNECTED":d==null?"NO_AGENT_CAPABILITY":!d.available?"BRIDGE_UNAVAILABLE":null));
        return json(result);
    }
    private interface Query {Object run(ComplexityIndex index);}
    private HttpResponse query(HttpRequest request,Query query) {
        var d=data(sessions.require(request.pathParam("id")));if(d==null)throw new HttpException(409,"Session does not have complexity analysis capability or recorded data");
        if(request.query("generation")!=null&&nonnegative(request,"generation",0)!=d.generation)throw new HttpException(409,"Recording generation changed; refresh status and reset pagination cursor");
        if(request.query("windowSequence")!=null&&nonnegative(request,"windowSequence",0)!=d.sequence)throw new HttpException(409,"Recording window changed; reset sorted pagination cursor");
        try {return json(query.run(new ComplexityIndex(d)));}
        catch(NoSuchElementException e){throw HttpException.notFound("Complexity configuration or version not found");}
        catch(IllegalArgumentException|ArithmeticException e){throw HttpException.badRequest(e.getMessage());}
    }
    private HttpResponse samples(HttpRequest request) {
        long after=nonnegative(request,"after",0);String sort=request.query("sort","sequence"),order=request.query("order","asc");
        if(after>0&&!(sort.equals("sequence")&&order.equals("asc"))&&(request.query("generation")==null||request.query("windowSequence")==null))throw HttpException.badRequest("Subsequent sorted pages require generation and windowSequence");
        return query(request,index->index.samples(selected(request),version(request),after,request.queryInt("limit",ComplexityIndex.DEFAULT_LIMIT),bool(request),nonnegative(request,"minN",0),nonnegative(request,"maxN",Long.MAX_VALUE),sort,order));
    }
    private HttpResponse configure(HttpRequest request,int id,boolean delete) {
        Map<String,Object> body=body(request);
        Set<String> allowed=delete?Set.of("expectedVersion"):Set.of("className","methodName","descriptor","scaleExpression","expectedVersion");
        unknown(body,allowed);long expected=id==0?0:decimal(body,"expectedVersion",true);
        if(id==0&&body.containsKey("expectedVersion")&&decimal(body,"expectedVersion",true)!=0)throw HttpException.badRequest("expectedVersion must be 0 when creating a configuration");
        var command=new ComplexityPayload.Command(delete?2:1,id,expected,0,delete?null:string(body,"className"),delete?null:string(body,"methodName"),delete?null:string(body,"descriptor"),delete?null:string(body,"scaleExpression"));
        try{return control(request,WireProtocol.CMD_CONFIGURE_COMPLEXITY,ComplexityPayload.encodeCommand(command));}
        catch(IllegalArgumentException e){throw HttpException.badRequest("Invalid configuration field or length");}
    }
    private HttpResponse capacity(HttpRequest request) {
        var body=body(request);unknown(body,Set.of("capacity"));long value=decimal(body,"capacity",true);
        if(value<1||value>ComplexityPayload.MAX_CAPACITY)throw HttpException.badRequest("capacity must be between 1 and 65536");
        return control(request,WireProtocol.CMD_CONFIGURE_COMPLEXITY,ComplexityPayload.encodeCommand(new ComplexityPayload.Command(3,0,0,(int)value,null,null,null,null)));
    }
    private HttpResponse control(HttpRequest request,int command,String argument) {
        Session session=sessions.require(request.pathParam("id"));
        if(!(session instanceof LiveSession live)||!live.isConnected())throw new HttpException(409,"Cannot modify complexity recording on a read-only snapshot or disconnected session");
        var d=data(session);if(d==null||!d.available)throw new HttpException(409,"Agent does not support complexity recording or JAR/native version mismatch");
        String reply=live.sendCommandAwait(command,argument,5000);
        if(reply.startsWith("ERROR:")) {
            int status=reply.startsWith("ERROR:INVALID:")?400:409;
            throw new HttpException(status,reply.substring(6));
        }
        if(!reply.startsWith("OK:"))throw new HttpException(502,"Invalid complexity control reply format");
        String[] parts=reply.split(":",4);
        if(parts.length!=4)throw new HttpException(502,"Incomplete complexity control reply");
        try {return json(ComplexityJson.object("schemaVersion",1,"ok",true,"confirmed",true,"configId",Integer.parseInt(parts[1]),"configVersion",Long.parseLong(parts[2]),"result",parts[3],"refreshRequired",true));}
        catch(NumberFormatException e){throw new HttpException(502,"Invalid identifier in complexity control reply");}
    }
    private static HttpResponse json(Object value){return HttpResponse.json(200,ComplexityJson.encode(value).getBytes(StandardCharsets.UTF_8));}
    private static Map<String,Object> body(HttpRequest request){if(request.body().length>20000)throw new HttpException(413,"Complexity configuration request body too large");return JsonParser.parseObject(request.bodyText());}
    private static void unknown(Map<String,Object> body,Set<String> allowed){for(String key:body.keySet())if(!allowed.contains(key))throw HttpException.badRequest("Unknown complexity configuration field");}
    private static String string(Map<String,Object> body,String key){String value=JsonParser.string(body,key);if(value==null||value.isBlank())throw HttpException.badRequest("Missing configuration field: "+key);return value;}
    private static long decimal(Map<String,Object> body,String key,boolean required){Object value=body.get(key);if(value==null&&!required)return 0;if(!(value instanceof String s)||!s.matches("[0-9]+"))throw HttpException.badRequest(key+" must be a non-negative decimal integer string");try{return Long.parseLong(s);}catch(NumberFormatException e){throw HttpException.badRequest(key+" exceeds int64 range");}}
    private static long nonnegative(HttpRequest r,String key,long value){long result=r.queryLong(key,value);if(result<0)throw HttpException.badRequest(key+" must not be negative");return result;}
    private static Long version(HttpRequest r){if(r.query("version")==null)return null;long version=nonnegative(r,"version",0);if(version==0)throw HttpException.badRequest("version must be a positive integer");return version;}
    private static int selected(HttpRequest r){int id=r.queryInt("configId",0);if(id<1)throw HttpException.badRequest("configId must be a positive integer");return id;}
    private static int configId(HttpRequest r){int id=r.pathParamInt("configId");if(id<1)throw HttpException.badRequest("configId must be a positive integer");return id;}
    private static boolean bool(HttpRequest r){String value=r.query("includeExceptional","false");if(!value.equals("true")&&!value.equals("false"))throw HttpException.badRequest("includeExceptional must be true or false");return Boolean.parseBoolean(value);}
}
